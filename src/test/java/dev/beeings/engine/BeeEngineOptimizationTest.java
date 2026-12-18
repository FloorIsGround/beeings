package dev.beeings.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.beeings.brain.LlmBrain;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** Unit tests for hot-path optimizations, batched prefill, prefix cache, streaming GGUF, lifecycle, and correctness fixes. */
class BeeEngineOptimizationTest {
    private static final String MODEL_1M = "BeeLLM-2.0-1M-Mood";
    private static final String MODEL_12M = "BeeLLM-2.0-12M-Mood";

    private static BeeEngine engine(String model) throws IOException {
        return BeeEngineParityTest.engine(model);
    }

    // ---- 2.1: Skip LM-head matmuls & generation loop boundaries ----

    @Test
    void skipLogitsMatchesFullForwardAndSkipsOutputProjection() throws IOException {
        BeeEngine e = engine(MODEL_1M);
        LlamaModel m = e.model();
        List<Integer> toks = e.promptTokens("*gives you a flower*");

        LlamaModel.State ref = m.newState(BeeEngine.MAX_SEQ);
        for (int pos = 0; pos < toks.size(); pos++) {
            m.forward(ref, toks.get(pos), pos, true);
        }

        LlamaModel.State opt = m.newState(BeeEngine.MAX_SEQ);
        Arrays.fill(opt.logits, -999f);
        for (int pos = 0; pos < toks.size() - 1; pos++) {
            m.forward(opt, toks.get(pos), pos, false);
        }
        // Logits must remain untouched while computeLogits == false
        assertEquals(-999f, opt.logits[0]);
        m.forward(opt, toks.get(toks.size() - 1), toks.size() - 1, true);

        assertArrayEquals(ref.logits, opt.logits, 0f, "logits must be bit-exact");
        int kvLen = toks.size() * m.kvDim();
        for (int l = 0; l < m.nLayers; l++) {
            assertArrayEquals(
                    Arrays.copyOf(ref.keyCache[l], kvLen),
                    Arrays.copyOf(opt.keyCache[l], kvLen),
                    0f,
                    "keyCache layer " + l);
            assertArrayEquals(
                    Arrays.copyOf(ref.valueCache[l], kvLen),
                    Arrays.copyOf(opt.valueCache[l], kvLen),
                    0f,
                    "valueCache layer " + l);
        }
    }

    @Test
    void generationMaxTokensBoundariesPrefillAndComplete() throws IOException {
        BeeEngine e = engine(MODEL_1M);

        // maxTokens = 0 produces empty reply
        assertEquals("", e.reply("*gives you a flower*", new BeeEngine.Sampling(0f, 0, 1f, 0), new Random(0)));

        // maxTokens = 1 must produce exactly the first greedy token without wasted trailing forward
        List<Integer> prompt = e.promptTokens("*gives you a flower*");
        LlamaModel.State s = e.model().newState(BeeEngine.MAX_SEQ);
        for (int i = 0; i < prompt.size(); i++) e.model().forward(s, prompt.get(i), i, i == prompt.size() - 1);
        int firstTok = argmax(s.logits);
        String expectedOneTok = e.tokenizer().decode(List.of(firstTok)).strip();
        assertEquals(expectedOneTok, e.reply("*gives you a flower*", new BeeEngine.Sampling(0f, 0, 1f, 1), new Random(0)));

        // maxTokens = 32 on a long angry reply (hits maxTokens limit without EOS)
        String angry32 = e.reply("*smokes the hive with a campfire*", new BeeEngine.Sampling(0f, 0, 1f, 32), new Random(0));
        String angryRef = referenceGreedy(e, e.promptTokens("*smokes the hive with a campfire*"), 32).strip();
        assertEquals(angryRef, angry32);

        // reply with prefill
        String prefill = "[angry:high]";
        List<Integer> prefillToks = new ArrayList<>(e.promptTokens("*gives you a flower*"));
        prefillToks.addAll(e.tokenizer().encode(prefill));
        String expectedPrefill = (prefill + referenceGreedy(e, prefillToks, 24)).strip();
        assertEquals(expectedPrefill, e.reply("*gives you a flower*", prefill, new BeeEngine.Sampling(0f, 0, 1f, 24), new Random(0)));

        // raw complete()
        String rawPrompt = "bzz";
        List<Integer> rawToks = new ArrayList<>();
        rawToks.add(e.tokenizer().bos);
        rawToks.addAll(e.tokenizer().encode(rawPrompt));
        String expectedRaw = referenceGreedy(e, rawToks, 16);
        assertEquals(expectedRaw, e.complete(rawPrompt, new BeeEngine.Sampling(0f, 0, 1f, 16), new Random(0)));
    }

    private static String referenceGreedy(BeeEngine e, List<Integer> prompt, int maxTokens) {
        LlamaModel m = e.model();
        LlamaModel.State s = m.newState(BeeEngine.MAX_SEQ);
        int pos = 0;
        for (int t : prompt) m.forward(s, t, pos++);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < maxTokens && pos < BeeEngine.MAX_SEQ; i++) {
            int next = argmax(s.logits);
            if (next == e.tokenizer().eos) break;
            e.tokenizer().decodeInto(next, out);
            if (i + 1 < maxTokens && pos < BeeEngine.MAX_SEQ) {
                m.forward(s, next, pos++);
            }
        }
        String text = BeeEngine.decodeUtf8TrimIncomplete(out.toByteArray());
        return text.isBlank() ? "" : text.stripTrailing();
    }

    private static int argmax(float[] a) {
        int best = 0;
        for (int i = 1; i < a.length; i++) if (a[i] > a[best]) best = i;
        return best;
    }

    // ---- 2.3: Zero-allocation primitive top-K / top-P sampler ----

    @Test
    void primitiveSamplerMatchesReferenceAndHandlesTiesAndDeterminism() {
        int vocab = 512;
        float[] logits = new float[vocab];
        Random init = new Random(12345);
        for (int i = 0; i < vocab; i++) logits[i] = (init.nextFloat() - 0.5f) * 8f;
        // Inject explicit ties near the top
        logits[17] = 5.0f;
        logits[42] = 5.0f;
        logits[99] = 5.0f;
        logits[200] = 4.5f;
        logits[300] = 4.5f;

        int[] idx = new int[vocab];
        float[] val = new float[vocab];
        double[] prob = new double[vocab];

        // Greedy picks lowest index on tie
        assertEquals(17, BeeEngine.sample(logits, idx, val, prob, new BeeEngine.Sampling(0f, 40, 0.95f, 1), new Random(0)));
        assertEquals(17, BeeEngine.sample(logits, idx, val, prob, new BeeEngine.Sampling(-1f, 0, 1f, 1), new Random(0)));

        // Top-K + Top-P configs match reference boxed Arrays.sort bit-for-bit
        BeeEngine.Sampling[] configs = {
            new BeeEngine.Sampling(0.8f, 40, 0.95f, 1),
            new BeeEngine.Sampling(0.8f, 3, 1.0f, 1),
            new BeeEngine.Sampling(0.8f, 1, 0.95f, 1),
            new BeeEngine.Sampling(1.2f, 10, 0.5f, 1),
            new BeeEngine.Sampling(0.8f, 0, 0.9f, 1),   // full-vocab nucleus (topK <= 0)
            new BeeEngine.Sampling(0.8f, -5, 0.8f, 1),  // negative topK -> full-vocab nucleus
            new BeeEngine.Sampling(0.8f, 40, 0.0f, 1),  // topP = 0 -> always argmax
        };

        for (BeeEngine.Sampling sp : configs) {
            for (int seed = 0; seed < 50; seed++) {
                int expected = referenceBoxedSample(logits, sp, new Random(seed));
                int actual = BeeEngine.sample(logits, idx, val, prob, sp, new Random(seed));
                assertEquals(expected, actual, "mismatch for " + sp + " seed=" + seed);
            }
        }

        // Full-vocab topK <= 0, topP >= 1.0: valid indices + deterministic for fixed seed
        BeeEngine.Sampling fullSoft = new BeeEngine.Sampling(0.9f, 0, 1.0f, 1);
        int a1 = BeeEngine.sample(logits, idx, val, prob, fullSoft, new Random(777));
        int a2 = BeeEngine.sample(logits, idx, val, prob, fullSoft, new Random(777));
        assertEquals(a1, a2);
        assertTrue(a1 >= 0 && a1 < vocab);

        // Top-K = 3 never selects outside {17, 42, 99}
        Set<Integer> allowed = Set.of(17, 42, 99);
        BeeEngine.Sampling top3 = new BeeEngine.Sampling(1.0f, 3, 1.0f, 1);
        Set<Integer> seen = new HashSet<>();
        Random r = new Random(99);
        for (int i = 0; i < 200; i++) {
            int tok = BeeEngine.sample(logits, idx, val, prob, top3, r);
            assertTrue(allowed.contains(tok), "sampled outside top-3: " + tok);
            seen.add(tok);
        }
        assertEquals(allowed, seen, "all 3 tied top-K tokens should be sampled");
    }

    private static int referenceBoxedSample(float[] logits, BeeEngine.Sampling sp, Random rng) {
        int n = logits.length;
        if (sp.temperature() <= 0f) return argmax(logits);
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Float.compare(logits[b], logits[a]));
        int k = sp.topK() > 0 ? Math.min(sp.topK(), n) : n;
        double max = logits[idx[0]];
        double[] p = new double[k];
        double sum = 0;
        for (int i = 0; i < k; i++) {
            p[i] = Math.exp((logits[idx[i]] - max) / sp.temperature());
            sum += p[i];
        }
        double cum = 0;
        int cut = k;
        for (int i = 0; i < k; i++) {
            cum += p[i] / sum;
            if (cum >= sp.topP()) {
                cut = i + 1;
                break;
            }
        }
        double total = 0;
        for (int i = 0; i < cut; i++) total += p[i];
        double r = rng.nextDouble() * total;
        for (int i = 0; i < cut; i++) {
            r -= p[i];
            if (r <= 0) return idx[i];
        }
        return idx[cut - 1];
    }

    // ---- 2.4: Batched prompt prefill exact parity on 1M and 12M ----

    @Test
    void forwardBatchBitExactWithSequentialForwardOn1mAnd12m() throws IOException {
        String[] prompts = {
            "*buzzes around*",
            "*gives you a flower*",
            "The quick brown fox jumps over the lazy dog, 12345."
        };
        for (String modelName : new String[]{MODEL_1M, MODEL_12M}) {
            BeeEngine e = engine(modelName);
            LlamaModel m = e.model();
            for (String p : prompts) {
                int[] toks = e.promptTokens(p).stream().mapToInt(Integer::intValue).toArray();

                // Sequential reference
                LlamaModel.State seq = m.newState(BeeEngine.MAX_SEQ);
                for (int i = 0; i < toks.length; i++) {
                    m.forward(seq, toks[i], i, i == toks.length - 1);
                }

                // Full batched prefill
                LlamaModel.State batch = m.newState(BeeEngine.MAX_SEQ);
                m.forwardBatch(batch, toks, 0, toks.length, true);
                assertArrayEquals(seq.logits, batch.logits, 0f, modelName + " full batch logits: " + p);
                int kvLen = toks.length * m.kvDim();
                for (int l = 0; l < m.nLayers; l++) {
                    assertArrayEquals(
                            Arrays.copyOf(seq.keyCache[l], kvLen),
                            Arrays.copyOf(batch.keyCache[l], kvLen),
                            0f,
                            modelName + " full batch keyCache L" + l);
                    assertArrayEquals(
                            Arrays.copyOf(seq.valueCache[l], kvLen),
                            Arrays.copyOf(batch.valueCache[l], kvLen),
                            0f,
                            modelName + " full batch valueCache L" + l);
                }

                // Split prefix + remainder batched prefill (tests startPos > 0)
                LlamaModel.State split = m.newState(BeeEngine.MAX_SEQ);
                m.forwardBatch(split, toks, 0, 2, false);
                m.forwardBatch(split, toks, 2, toks.length - 2, true);
                assertArrayEquals(seq.logits, split.logits, 0f, modelName + " split batch logits: " + p);
            }
        }
    }

    // ---- 2.5: Bounded LRU KV-cache prefix/prompt cache ----

    @Test
    void prefixCacheEquivalenceFreshSamplingEvictionAndThreadSafety() throws Exception {
        BeeEngine e = engine(MODEL_1M);
        e.clearPrefixCache();

        String prompt = "*gives you a flower*";
        String coldGreedy = e.reply(prompt, BeeEngine.Sampling.GREEDY, new Random(0));
        assertEquals(1, e.prefixCacheSize());
        String hitGreedy = e.reply(prompt, BeeEngine.Sampling.GREEDY, new Random(0));
        assertEquals(coldGreedy, hitGreedy);

        // Seeded stochastic reply must be identical cold vs hit
        e.clearPrefixCache();
        String coldSample = e.reply(prompt, BeeEngine.Sampling.DEFAULT, new Random(42));
        String hitSample = e.reply(prompt, BeeEngine.Sampling.DEFAULT, new Random(42));
        assertEquals(coldSample, hitSample);

        // Cache hit must still perform fresh stochastic sampling (never canned reply strings)
        Set<String> distinct = new HashSet<>();
        for (int seed = 0; seed < 20; seed++) {
            distinct.add(e.reply(prompt, new BeeEngine.Sampling(1.0f, 40, 0.95f, 24), new Random(seed)));
        }
        assertTrue(distinct.size() > 1, "cache hit must sample freshly, got: " + distinct);
        assertEquals(1, e.prefixCacheSize(), "same prompt should stay a single cache entry");

        // Bounded LRU eviction (max 32 entries, <= 8 MB)
        e.clearPrefixCache();
        for (int i = 0; i < 45; i++) {
            e.reply("prompt number " + i, new BeeEngine.Sampling(0f, 0, 1f, 1), new Random(0));
        }
        assertTrue(e.prefixCacheSize() <= 32, "cache size exceeded 32: " + e.prefixCacheSize());
        assertTrue(e.prefixCacheBytes() <= 8L * 1024L * 1024L, "cache bytes exceeded 8 MB");

        // Concurrent calls across threads are safe and produce exact golden replies
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                tasks.add(() -> e.reply(prompt, BeeEngine.Sampling.GREEDY, new Random(0)));
            }
            for (Future<String> f : pool.invokeAll(tasks)) {
                assertEquals(coldGreedy, f.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- 3: Memory lifecycle (shared LlmBrain cache, streaming GGUF, lazy State capacity) ----

    @Test
    void llmBrainSharesCachedEngineAcrossInstances() throws Exception {
        LlmBrain b1 = new LlmBrain(MODEL_1M);
        LlmBrain b2 = new LlmBrain(MODEL_1M);
        assertSame(b1.engine(), b2.engine(), "two LlmBrain instances for the same model must share one BeeEngine");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<String>> futures = List.of(
                    pool.submit(() -> b1.respond("*gives you a flower*")),
                    pool.submit(() -> b2.respond("*pets you gently*")),
                    pool.submit(() -> b1.respond("*buzzes around*", "[happy:low]")));
            for (Future<String> f : futures) {
                assertFalse(f.get().isEmpty());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void streamingGgufMatchesByteArrayAndHandlesFragmentedStreamsAndF16() throws IOException {
        byte[] raw;
        try (InputStream in = BeeEngineOptimizationTest.class.getResourceAsStream("/beeings/models/" + MODEL_1M + ".gguf")) {
            assertNotNull(in);
            raw = in.readAllBytes();
        }

        Gguf fromBytes = Gguf.read(raw);
        // Simulate a hostile InputStream returning at most 7 bytes per read() and skipping at most 5 bytes per skip()
        InputStream choppy = new FilterInputStream(new ByteArrayInputStream(raw)) {
            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return super.read(b, off, Math.min(len, 7));
            }

            @Override
            public long skip(long n) throws IOException {
                return super.skip(Math.min(n, 5));
            }
        };
        Gguf fromStream = Gguf.read(choppy);

        assertEquals(fromBytes.metadata.keySet(), fromStream.metadata.keySet());
        assertArrayEquals(fromBytes.floats("token_embd.weight"), fromStream.floats("token_embd.weight"), 0f);
        assertArrayEquals(fromBytes.floats("output_norm.weight"), fromStream.floats("output_norm.weight"), 0f);
        assertArrayEquals(fromBytes.floats("blk.0.attn_q.weight"), fromStream.floats("blk.0.attn_q.weight"), 0f);

        // Synthetic GGUF with F32 + F16 tensors listed out of file-offset order
        byte[] synth = buildSyntheticGguf();
        Gguf gSynthStream = Gguf.read(new ByteArrayInputStream(synth));
        Gguf gSynthBytes = Gguf.read(synth);
        assertEquals("test", gSynthStream.getString("general.name"));
        assertArrayEquals(new float[]{1.5f, -2.25f, 3.0f, 0.5f}, gSynthStream.floats("t_f32"), 0f);
        assertArrayEquals(new float[]{1.0f, -0.5f, 2.5f}, gSynthStream.floats("t_f16"), 0f);
        assertArrayEquals(gSynthStream.floats("t_f32"), gSynthBytes.floats("t_f32"), 0f);
        assertArrayEquals(gSynthStream.floats("t_f16"), gSynthBytes.floats("t_f16"), 0f);
    }

    private static byte[] buildSyntheticGguf() throws IOException {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        writeIntLE(header, 0x46554747); // GGUF
        writeIntLE(header, 3);          // version 3
        writeLongLE(header, 2);         // 2 tensors
        writeLongLE(header, 1);         // 1 kv

        // KV: general.name = "test"
        writeGgufString(header, "general.name");
        writeIntLE(header, 8); // string
        writeGgufString(header, "test");

        // Tensor info listed OUT of offset order: t_f16 at offset 32, t_f32 at offset 0
        writeGgufString(header, "t_f16");
        writeIntLE(header, 1);
        writeLongLE(header, 3);
        writeIntLE(header, 1);  // TYPE_F16
        writeLongLE(header, 32);

        writeGgufString(header, "t_f32");
        writeIntLE(header, 1);
        writeLongLE(header, 4);
        writeIntLE(header, 0);  // TYPE_F32
        writeLongLE(header, 0);

        // Pad to 32-byte alignment
        while (header.size() % 32 != 0) header.write(0);

        // Offset 0: 4 F32s (16 bytes) + 16 bytes padding to offset 32
        float[] f32 = {1.5f, -2.25f, 3.0f, 0.5f};
        for (float v : f32) writeIntLE(header, Float.floatToRawIntBits(v));
        for (int i = 0; i < 16; i++) header.write(0);

        // Offset 32: 3 F16s (6 bytes)
        float[] f16 = {1.0f, -0.5f, 2.5f};
        for (float v : f16) writeShortLE(header, Float.floatToFloat16(v));

        return header.toByteArray();
    }

    private static void writeGgufString(ByteArrayOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeLongLE(out, b.length);
        out.write(b);
    }

    private static void writeShortLE(ByteArrayOutputStream out, short v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
    }

    private static void writeIntLE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeLongLE(ByteArrayOutputStream out, long v) {
        ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v);
        out.writeBytes(bb.array());
    }

    @Test
    void stateStartsCompactAt128AndLazilyGrowsTo256() throws IOException {
        BeeEngine e = engine(MODEL_1M);
        LlamaModel m = e.model();
        LlamaModel.State s = m.newState(BeeEngine.MAX_SEQ);

        assertEquals(128, s.capacity, "default State capacity should start at 128 to halve KV RAM");
        m.forward(s, e.tokenizer().bos, 0, false);
        assertEquals(128, s.capacity);

        // Grow past 128 seamlessly
        for (int pos = 1; pos <= 135; pos++) {
            m.forward(s, e.tokenizer().bos, pos, pos == 135);
        }
        assertEquals(256, s.capacity);

        // Exceeding maxSeq still throws
        assertThrows(IllegalStateException.class, () -> m.forward(s, e.tokenizer().bos, 256, true));
    }

    // ---- 4: Correctness fixes (UTF-8 truncation & long prompt truncation) ----

    @Test
    void utf8MultiByteTruncationNeverProducesReplacementChar() throws IOException {
        // ASCII & complete multi-byte sequences stay intact
        assertEquals("", BeeEngine.decodeUtf8TrimIncomplete(new byte[0]));
        assertEquals("hello", BeeEngine.decodeUtf8TrimIncomplete("hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals("café", BeeEngine.decodeUtf8TrimIncomplete("café".getBytes(StandardCharsets.UTF_8)));
        assertEquals("€10", BeeEngine.decodeUtf8TrimIncomplete("€10".getBytes(StandardCharsets.UTF_8)));
        assertEquals("hi 🐝", BeeEngine.decodeUtf8TrimIncomplete("hi 🐝".getBytes(StandardCharsets.UTF_8)));

        // Truncated 2-byte UTF-8 ("café" -> 0xC3 without 0xA9)
        byte[] cafe = "café".getBytes(StandardCharsets.UTF_8);
        assertEquals("caf", BeeEngine.decodeUtf8TrimIncomplete(Arrays.copyOf(cafe, cafe.length - 1)));

        // Truncated 3-byte UTF-8 ("a€" -> missing 1 or 2 continuation bytes)
        byte[] euro = "a€".getBytes(StandardCharsets.UTF_8);
        assertEquals("a", BeeEngine.decodeUtf8TrimIncomplete(Arrays.copyOf(euro, euro.length - 1)));
        assertEquals("a", BeeEngine.decodeUtf8TrimIncomplete(Arrays.copyOf(euro, euro.length - 2)));

        // Truncated 4-byte UTF-8 ("hi 🐝" -> missing 1, 2, or 3 continuation bytes)
        byte[] bee = "hi 🐝".getBytes(StandardCharsets.UTF_8);
        for (int drop = 1; drop <= 3; drop++) {
            String trimmed = BeeEngine.decodeUtf8TrimIncomplete(Arrays.copyOf(bee, bee.length - drop));
            assertEquals("hi ", trimmed, "drop=" + drop);
            assertFalse(trimmed.contains("\uFFFD"));
        }

        // Complete emoji followed by truncated emoji
        byte[] twoBees = "🐝🍯".getBytes(StandardCharsets.UTF_8);
        assertEquals("🐝", BeeEngine.decodeUtf8TrimIncomplete(Arrays.copyOf(twoBees, twoBees.length - 2)));

        // Only incomplete bytes -> empty string
        assertEquals("", BeeEngine.decodeUtf8TrimIncomplete(new byte[]{(byte) 0xF0, (byte) 0x9F}));
        assertEquals("", BeeEngine.decodeUtf8TrimIncomplete(new byte[]{(byte) 0x80, (byte) 0x9F}));

        // Verify via BeeTokenizer byte fallback tokens (<0x..>)
        BeeEngine e = engine(MODEL_1M);
        List<Integer> emojiToks = e.tokenizer().encode("honey 🐝");
        // Drop the last byte token of the 4-byte emoji
        ByteArrayOutputStream truncated = new ByteArrayOutputStream();
        for (int i = 0; i < emojiToks.size() - 1; i++) {
            e.tokenizer().decodeInto(emojiToks.get(i), truncated);
        }
        String decoded = BeeEngine.decodeUtf8TrimIncomplete(truncated.toByteArray());
        assertFalse(decoded.contains("\uFFFD"), "truncated byte-fallback emoji must not contain U+FFFD: " + decoded);
        assertTrue(decoded.strip().equals("honey"), "expected 'honey' prefix intact, got: '" + decoded + "'");
    }

    @Test
    void longPromptTruncationPreservesUserAndBeeTokensForChatModels() throws IOException {
        BeeEngine e = engine(MODEL_1M);
        BeeTokenizer tok = e.tokenizer();
        int userId = tok.tokenId("<|user|>");
        int beeId = tok.tokenId("<|bee|>");
        assertTrue(userId >= 0 && beeId >= 0);

        // Build a very long prompt (> 300 tokens, exceeding MAX_SEQ = 256)
        String longText = "buzz flower honey pollen hive ".repeat(80);
        List<Integer> fullPrompt = e.promptTokens(longText);
        assertTrue(fullPrompt.size() > BeeEngine.MAX_SEQ, "prompt should exceed MAX_SEQ, got " + fullPrompt.size());

        int maxTokens = 32;
        int expectedKeep = BeeEngine.MAX_SEQ - maxTokens - 1;
        int[] truncated = e.truncatePrompt(fullPrompt, maxTokens);

        assertEquals(expectedKeep, truncated.length);
        assertEquals(tok.bos, truncated[0], "<s> must stay at index 0");
        assertEquals(userId, truncated[1], "<|user|> must be preserved right after <s>");
        assertEquals(beeId, truncated[truncated.length - 1], "<|bee|> must stay last");
        // Middle tokens must be the tail of the prompt immediately preceding <|bee|>
        for (int i = 2; i < truncated.length; i++) {
            int expectedTok = fullPrompt.get(fullPrompt.size() - (truncated.length - i));
            assertEquals(expectedTok, truncated[i], "tail mismatch at " + i);
        }

        // Prefilled chat prompt preserves <s>, <|user|>, and the prefill tail
        List<Integer> prefilled = new ArrayList<>(fullPrompt);
        List<Integer> prefillIds = tok.encode("[happy:low]");
        prefilled.addAll(prefillIds);
        int[] truncPrefill = e.truncatePrompt(prefilled, maxTokens);
        assertEquals(tok.bos, truncPrefill[0]);
        assertEquals(userId, truncPrefill[1]);
        assertEquals(prefillIds.get(prefillIds.size() - 1), truncPrefill[truncPrefill.length - 1]);
        assertEquals(beeId, truncPrefill[truncPrefill.length - 1 - prefillIds.size()]);

        // Raw complete() prompt does NOT start with <|user|> and keeps <s> + tail
        List<Integer> rawPrompt = new ArrayList<>();
        rawPrompt.add(tok.bos);
        rawPrompt.addAll(tok.encode(longText));
        int[] truncRaw = e.truncatePrompt(rawPrompt, maxTokens);
        assertEquals(expectedKeep, truncRaw.length);
        assertEquals(tok.bos, truncRaw[0]);
        assertEquals(rawPrompt.get(rawPrompt.size() - (expectedKeep - 1)), truncRaw[1]);

        // End-to-end reply on the long prompt runs cleanly
        String reply = e.reply(longText, new BeeEngine.Sampling(0f, 0, 1f, 16), new Random(0));
        assertFalse(reply.isEmpty());
    }
}
