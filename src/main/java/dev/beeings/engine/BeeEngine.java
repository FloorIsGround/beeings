package dev.beeings.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * In-process BeeLLM runner: load a GGUF once, then call {@link #reply} from any thread.
 * Uses the model's chat format {@code <s><|user|>prompt<|bee|>} and stops at {@code </s>}.
 */
public final class BeeEngine {
    public record Sampling(float temperature, int topK, float topP, int maxTokens) {
        public static final Sampling GREEDY = new Sampling(0f, 0, 1f, 48);
        public static final Sampling DEFAULT = new Sampling(0.8f, 40, 0.95f, 48);
    }

    static final int MAX_SEQ = 256;
    private static final int CACHE_MAX_PROMPT_TOKENS = 64;
    private static final int CACHE_MAX_ENTRIES = 32;
    private static final long CACHE_MAX_BYTES = 8L * 1024L * 1024L;

    private final LlamaModel model;
    private final BeeTokenizer tokenizer;
    private final int userToken, beeToken;
    private final String name;
    private final ThreadLocal<LlamaModel.State> states;

    // Bounded LRU cache of immutable (K/V + final logits) snapshots for repeated prompts.
    private final LinkedHashMap<IntArrayKey, KvSnapshot> prefixCache = new LinkedHashMap<>(64, 0.75f, true);
    private long prefixCacheBytes;
    // Shared immutable 2-token K/V snapshot for <s><|user|> on chat models (speeds up even cold prompts).
    private volatile KvSnapshot chatPrefix;

    private BeeEngine(Gguf g) {
        model = new LlamaModel(g);
        tokenizer = new BeeTokenizer(g);
        userToken = tokenizer.tokenId("<|user|>");
        beeToken = tokenizer.tokenId("<|bee|>");
        String n = g.getString("general.name");
        name = n != null ? n : "BeeLLM";
        states = ThreadLocal.withInitial(() -> model.newState(MAX_SEQ));
    }

    public static BeeEngine load(InputStream in) throws IOException {
        return new BeeEngine(Gguf.read(in));
    }

    public static BeeEngine load(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return load(in);
        }
    }

    public String name() {
        return name;
    }

    /** True when the model uses the {@code <|user|>…<|bee|>} chat format (mood bees). */
    public boolean isChatModel() {
        return userToken >= 0 && beeToken >= 0;
    }

    /** Builds the prompt token ids; {@code userText} is tokenized as plain text (no special tokens). */
    public List<Integer> promptTokens(String userText) {
        List<Integer> toks = new ArrayList<>();
        toks.add(tokenizer.bos);
        if (isChatModel()) toks.add(userToken);
        toks.addAll(tokenizer.encode(userText));
        if (isChatModel()) toks.add(beeToken);
        return toks;
    }

    /** Generates the bee's reply to {@code userText}, e.g. "[happy:low] bzz~". */
    public String reply(String userText, Sampling sampling, Random rng) {
        return generate(promptTokens(userText), sampling, rng).strip();
    }

    /**
     * Like {@link #reply} but the bee's answer is forced to start with {@code prefill}
     * (e.g. "[angry:high]"); returns prefill + the model's continuation.
     */
    public String reply(String userText, String prefill, Sampling sampling, Random rng) {
        List<Integer> toks = promptTokens(userText);
        toks.addAll(tokenizer.encode(prefill));
        return (prefill + generate(toks, sampling, rng)).strip();
    }

    /** Raw continuation: {@code <s>text} with no chat tokens; returns only the newly generated text. */
    public String complete(String text, Sampling sampling, Random rng) {
        List<Integer> toks = new ArrayList<>();
        toks.add(tokenizer.bos);
        toks.addAll(tokenizer.encode(text));
        return generate(toks, sampling, rng);
    }

    int[] truncatePrompt(List<Integer> prompt, int maxTokens) {
        int keep = Math.max(1, MAX_SEQ - maxTokens - 1);
        int size = prompt.size();
        if (size <= keep) {
            int[] arr = new int[size];
            for (int i = 0; i < size; i++) arr[i] = prompt.get(i);
            return arr;
        }
        // Preserve <s> (and <|user|> right after <s> for chat prompts) while keeping the tail so <|bee|> stays last.
        boolean preserveChatHeader = isChatModel()
                && size >= 2
                && prompt.get(0) == tokenizer.bos
                && prompt.get(1) == userToken
                && keep >= 3;
        int prefixLen = preserveChatHeader ? 2 : 1;
        int[] arr = new int[keep];
        arr[0] = tokenizer.bos;
        if (preserveChatHeader) {
            arr[1] = userToken;
        }
        int tailLen = keep - prefixLen;
        int tailStart = size - tailLen;
        for (int i = 0; i < tailLen; i++) {
            arr[prefixLen + i] = prompt.get(tailStart + i);
        }
        return arr;
    }

    private String generate(List<Integer> prompt, Sampling sampling, Random rng) {
        int maxTokens = sampling.maxTokens();
        if (maxTokens <= 0 || prompt.isEmpty()) return "";
        int[] promptArr = truncatePrompt(prompt, maxTokens);
        LlamaModel.State s = states.get();
        int pos = prefill(s, promptArr);
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        for (int i = 0; i < maxTokens; i++) {
            int next = sample(s.logits, s.sampleIdx, s.sampleVal, s.sampleProb, sampling, rng);
            if (next == tokenizer.eos) break;
            tokenizer.decodeInto(next, out);
            if (i + 1 >= maxTokens || pos >= s.maxSeq) break;
            model.forward(s, next, pos++, true);
        }
        String text = decodeUtf8TrimIncomplete(out.toByteArray());
        return text.isBlank() ? "" : text.stripTrailing();
    }

    /** Prefills {@code promptArr} into {@code s}, using the prefix/prompt KV cache when available. */
    private int prefill(LlamaModel.State s, int[] promptArr) {
        int len = promptArr.length;
        int kvDim = model.kvDim();
        IntArrayKey key = len <= CACHE_MAX_PROMPT_TOKENS ? new IntArrayKey(promptArr) : null;
        if (key != null) {
            KvSnapshot hit;
            synchronized (prefixCache) {
                hit = prefixCache.get(key);
            }
            if (hit != null) {
                hit.restoreTo(s, kvDim);
                return len;
            }
        }

        boolean hasChatPrefix = isChatModel()
                && len > 2
                && promptArr[0] == tokenizer.bos
                && promptArr[1] == userToken;
        KvSnapshot shared = hasChatPrefix ? chatPrefix : null;
        if (shared != null) {
            shared.restoreTo(s, kvDim);
            model.forwardBatch(s, promptArr, 2, len - 2, true);
        } else {
            model.forwardBatch(s, promptArr, 0, len, true);
            if (hasChatPrefix && chatPrefix == null) {
                chatPrefix = KvSnapshot.capture(s, 2, kvDim, false);
            }
        }

        if (key != null) {
            KvSnapshot snap = KvSnapshot.capture(s, len, kvDim, true);
            if (snap.bytes <= CACHE_MAX_BYTES) {
                synchronized (prefixCache) {
                    KvSnapshot prev = prefixCache.put(key, snap);
                    if (prev != null) prefixCacheBytes -= prev.bytes;
                    prefixCacheBytes += snap.bytes;
                    Iterator<Map.Entry<IntArrayKey, KvSnapshot>> it = prefixCache.entrySet().iterator();
                    while ((prefixCache.size() > CACHE_MAX_ENTRIES || prefixCacheBytes > CACHE_MAX_BYTES) && it.hasNext()) {
                        KvSnapshot evicted = it.next().getValue();
                        it.remove();
                        prefixCacheBytes -= evicted.bytes;
                    }
                }
            }
        }
        return len;
    }

    /** Zero-allocation primitive top-K / top-P sampler. */
    static int sample(float[] logits, int[] idx, float[] val, double[] prob, Sampling sp, Random rng) {
        int n = logits.length;
        if (sp.temperature() <= 0f) {
            int best = 0;
            for (int i = 1; i < n; i++) {
                if (logits[i] > logits[best]) best = i;
            }
            return best;
        }
        int k = sp.topK() > 0 ? Math.min(sp.topK(), n) : n;
        float temp = sp.temperature();
        if (k == n && sp.topP() >= 1.0f) {
            float max = logits[0];
            for (int i = 1; i < n; i++) {
                if (logits[i] > max) max = logits[i];
            }
            double sum = 0.0;
            for (int i = 0; i < n; i++) {
                double p = Math.exp((logits[i] - max) / temp);
                prob[i] = p;
                sum += p;
            }
            double r = rng.nextDouble() * sum;
            for (int i = 0; i < n; i++) {
                r -= prob[i];
                if (r <= 0.0) return i;
            }
            return n - 1;
        }

        // Maintain a min-heap of size k where root 0 is the worst candidate (smallest logit, largest index on ties).
        for (int i = 0; i < k; i++) {
            idx[i] = i;
            val[i] = logits[i];
        }
        for (int i = (k >>> 1) - 1; i >= 0; i--) {
            siftDown(idx, val, i, k);
        }
        for (int i = k; i < n; i++) {
            float v = logits[i];
            if (v > val[0]) {
                idx[0] = i;
                val[0] = v;
                siftDown(idx, val, 0, k);
            }
        }
        // Heapsort extraction places top-k in descending order (highest logit first, lowest index on ties).
        for (int end = k - 1; end > 0; end--) {
            int ti = idx[0];
            idx[0] = idx[end];
            idx[end] = ti;
            float tv = val[0];
            val[0] = val[end];
            val[end] = tv;
            siftDown(idx, val, 0, end);
        }

        double max = val[0];
        double sum = 0.0;
        for (int i = 0; i < k; i++) {
            double p = Math.exp((val[i] - max) / temp);
            prob[i] = p;
            sum += p;
        }
        double cum = 0.0;
        int cut = k;
        float topP = sp.topP();
        for (int i = 0; i < k; i++) {
            cum += prob[i] / sum;
            if (cum >= topP) {
                cut = i + 1;
                break;
            }
        }
        double total = 0.0;
        for (int i = 0; i < cut; i++) total += prob[i];
        double r = rng.nextDouble() * total;
        for (int i = 0; i < cut; i++) {
            r -= prob[i];
            if (r <= 0.0) return idx[i];
        }
        return idx[cut - 1];
    }

    private static boolean isWorse(float vA, int iA, float vB, int iB) {
        int cmp = Float.compare(vA, vB);
        return cmp < 0 || (cmp == 0 && iA > iB);
    }

    private static void siftDown(int[] idx, float[] val, int pos, int size) {
        int curIdx = idx[pos];
        float curVal = val[pos];
        int half = size >>> 1;
        while (pos < half) {
            int child = (pos << 1) + 1;
            int right = child + 1;
            if (right < size && isWorse(val[right], idx[right], val[child], idx[child])) {
                child = right;
            }
            if (!isWorse(val[child], idx[child], curVal, curIdx)) break;
            idx[pos] = idx[child];
            val[pos] = val[child];
            pos = child;
        }
        idx[pos] = curIdx;
        val[pos] = curVal;
    }

    /** Decodes UTF-8 bytes after trimming any incomplete trailing multi-byte UTF-8 sequence. */
    static String decodeUtf8TrimIncomplete(byte[] bytes) {
        int validLen = trimIncompleteUtf8Length(bytes, bytes.length);
        return validLen == 0 ? "" : new String(bytes, 0, validLen, StandardCharsets.UTF_8);
    }

    static int trimIncompleteUtf8Length(byte[] bytes, int len) {
        if (len <= 0) return 0;
        int i = len - 1;
        while (i >= 0 && (bytes[i] & 0xC0) == 0x80) {
            i--;
        }
        int contCount = (len - 1) - i;
        if (i < 0) return 0;
        int lead = bytes[i] & 0xFF;
        if (contCount == 0) {
            return (lead & 0x80) == 0 ? len : len - 1;
        }
        int expected;
        if ((lead & 0xE0) == 0xC0) {
            expected = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            expected = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            expected = 4;
        } else if ((lead & 0x80) == 0) {
            return i + 1;
        } else {
            return i;
        }
        int actual = len - i;
        if (actual == expected) return len;
        if (actual < expected) return i;
        return i + expected;
    }

    private static final class IntArrayKey {
        final int[] tokens;
        final int hash;

        IntArrayKey(int[] tokens) {
            this.tokens = tokens;
            this.hash = Arrays.hashCode(tokens);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof IntArrayKey other && hash == other.hash && Arrays.equals(tokens, other.tokens));
        }
    }

    private static final class KvSnapshot {
        final int len;
        final float[][] k;
        final float[][] v;
        final float[] logits;
        final long bytes;

        KvSnapshot(int len, float[][] k, float[][] v, float[] logits, long bytes) {
            this.len = len;
            this.k = k;
            this.v = v;
            this.logits = logits;
            this.bytes = bytes;
        }

        static KvSnapshot capture(LlamaModel.State s, int len, int kvDim, boolean includeLogits) {
            int nLayers = s.keyCache.length;
            int copyLen = len * kvDim;
            float[][] k = new float[nLayers][copyLen];
            float[][] v = new float[nLayers][copyLen];
            for (int l = 0; l < nLayers; l++) {
                System.arraycopy(s.keyCache[l], 0, k[l], 0, copyLen);
                System.arraycopy(s.valueCache[l], 0, v[l], 0, copyLen);
            }
            float[] logits = includeLogits ? Arrays.copyOf(s.logits, s.logits.length) : null;
            long bytes = ((long) nLayers * 2L * copyLen + (logits != null ? logits.length : 0L)) * Float.BYTES;
            return new KvSnapshot(len, k, v, logits, bytes);
        }

        void restoreTo(LlamaModel.State s, int kvDim) {
            s.ensureCapacity(len);
            int copyLen = len * kvDim;
            for (int l = 0; l < k.length; l++) {
                System.arraycopy(k[l], 0, s.keyCache[l], 0, copyLen);
                System.arraycopy(v[l], 0, s.valueCache[l], 0, copyLen);
            }
            if (logits != null) {
                System.arraycopy(logits, 0, s.logits, 0, logits.length);
            }
        }
    }

    void clearPrefixCache() {
        synchronized (prefixCache) {
            prefixCache.clear();
            prefixCacheBytes = 0;
        }
        chatPrefix = null;
    }

    int prefixCacheSize() {
        synchronized (prefixCache) {
            return prefixCache.size();
        }
    }

    long prefixCacheBytes() {
        synchronized (prefixCache) {
            return prefixCacheBytes;
        }
    }

    LlamaModel model() {
        return model;
    }

    BeeTokenizer tokenizer() {
        return tokenizer;
    }

    /** CLI for testing: {@code java dev.beeings.engine.BeeEngine model.gguf "prompt" [--tokens] [--sample]}. */
    public static void main(String[] args) throws IOException {
        long t0 = System.nanoTime();
        BeeEngine e = load(Path.of(args[0]));
        long t1 = System.nanoTime();
        String prompt = args[1];
        List<String> flags = Arrays.asList(args).subList(2, args.length);
        if (flags.contains("--tokens")) {
            for (int t : e.promptTokens(prompt)) System.out.println(t + " -> '" + e.tokenizer.piece(t) + "'");
            return;
        }
        Sampling sp = flags.contains("--sample") ? Sampling.DEFAULT : Sampling.GREEDY;
        int pi = flags.indexOf("--prefill");
        String r = flags.contains("--raw") ? e.complete(prompt, sp, new Random())
                : pi >= 0 ? e.reply(prompt, flags.get(pi + 1), sp, new Random())
                : e.reply(prompt, sp, new Random());
        long t2 = System.nanoTime();
        System.out.println(r);
        System.err.printf("load %.0f ms, reply %.1f ms%n", (t1 - t0) / 1e6, (t2 - t1) / 1e6);
    }
}
