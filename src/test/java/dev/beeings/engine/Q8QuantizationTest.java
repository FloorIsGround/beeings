package dev.beeings.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.beeings.brain.BeeReply;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Unit tests for Q8_0 quantization math, {@link WeightMatrix} kernels, and {@link Gguf} F32/F16/Q8_0
 * loading backwards compatibility.
 */
class Q8QuantizationTest {

    @Test
    void q8MatmulMatchesDequantizedF32AcrossShapes() {
        Random rng = new Random(12345);
        int[][] shapes = {{1, 32}, {3, 32}, {4, 64}, {7, 96}, {13, 128}, {65, 320}, {128, 384}};
        for (int[] shape : shapes) {
            int rows = shape[0], cols = shape[1];
            int blocksPerRow = cols / WeightMatrix.Q8_0_BLOCK_SIZE;
            byte[] qs = new byte[rows * cols];
            float[] scales = new float[rows * blocksPerRow];
            for (int r = 0; r < rows; r++) {
                for (int b = 0; b < blocksPerRow; b++) {
                    // Use exact FP16-representable scales
                    short h = Float.floatToFloat16((rng.nextFloat() * 0.05f) + 1e-4f);
                    scales[r * blocksPerRow + b] = Float.float16ToFloat(h);
                    int base = r * cols + b * WeightMatrix.Q8_0_BLOCK_SIZE;
                    for (int j = 0; j < WeightMatrix.Q8_0_BLOCK_SIZE; j++) {
                        qs[base + j] = (byte) (rng.nextInt(255) - 127);
                    }
                }
            }
            WeightMatrix q8 = WeightMatrix.ofQ8_0(qs, scales, rows, cols);
            WeightMatrix f32 = WeightMatrix.ofF32(q8.toFloats(), rows, cols);
            assertTrue(q8.isQuantized());
            assertFalse(f32.isQuantized());

            float[] x = new float[cols];
            for (int i = 0; i < cols; i++) x[i] = (float) rng.nextGaussian();

            float[] outQ8 = new float[rows];
            float[] outF32 = new float[rows];
            q8.matmul(outQ8, x);
            f32.matmul(outF32, x);
            for (int r = 0; r < rows; r++) {
                assertEquals(outF32[r], outQ8[r], 1e-4f,
                        "matmul mismatch at shape " + rows + "x" + cols + " row " + r);
            }

            // copyRow must match toFloats() row slice exactly
            float[] all = q8.toFloats();
            float[] rowBuf = new float[cols];
            for (int r : new int[] {0, rows / 2, rows - 1}) {
                q8.copyRow(r, rowBuf);
                float[] expected = new float[cols];
                System.arraycopy(all, r * cols, expected, 0, cols);
                assertArrayEquals(expected, rowBuf, 0f, "copyRow mismatch at row " + r);
            }

            // matmulBatch must match single-token matmul bit-for-bit across odd & even counts
            float[] batchScratch = new float[rows];
            for (int count : new int[] {1, 2, 3, 4, 5, 7}) {
                float[][] xs = new float[count][cols];
                float[][] batchQ8 = new float[count][rows];
                float[][] batchF32 = new float[count][rows];
                for (int t = 0; t < count; t++) {
                    for (int c = 0; c < cols; c++) xs[t][c] = (float) rng.nextGaussian();
                }
                q8.matmulBatch(batchQ8, xs, count, batchScratch);
                f32.matmulBatch(batchF32, xs, count, batchScratch);
                for (int t = 0; t < count; t++) {
                    float[] refQ8 = new float[rows];
                    float[] refF32 = new float[rows];
                    q8.matmul(refQ8, xs[t]);
                    f32.matmul(refF32, xs[t]);
                    assertArrayEquals(refQ8, batchQ8[t], 0f, "Q8 batch mismatch count=" + count + " t=" + t);
                    assertArrayEquals(refF32, batchF32[t], 0f, "F32 batch mismatch count=" + count + " t=" + t);
                }
            }
        }
    }

    @Test
    void f32MatmulMatchesNaiveScalarForOddAndEvenRows() {
        Random rng = new Random(7);
        for (int rows : new int[] {1, 2, 3, 4, 5, 17, 64}) {
            int cols = 37;
            float[] w = new float[rows * cols];
            float[] x = new float[cols];
            for (int i = 0; i < w.length; i++) w[i] = (float) rng.nextGaussian();
            for (int i = 0; i < x.length; i++) x[i] = (float) rng.nextGaussian();

            WeightMatrix mat = WeightMatrix.ofF32(w, rows, cols);
            float[] got = new float[rows];
            mat.matmul(got, x);

            for (int r = 0; r < rows; r++) {
                float expected = 0f;
                for (int c = 0; c < cols; c++) expected += w[r * cols + c] * x[c];
                assertEquals(expected, got[r], 1e-4f, "F32 matmul mismatch at rows=" + rows + " r=" + r);
            }
        }
    }

    @Test
    void q8ValidationRejectsInvalidShapes() {
        assertThrows(IllegalArgumentException.class,
                () -> WeightMatrix.ofQ8_0(new byte[30], new float[1], 1, 30));
        assertThrows(IllegalArgumentException.class,
                () -> WeightMatrix.ofQ8_0(new byte[32], new float[2], 1, 32));
        assertThrows(IllegalArgumentException.class,
                () -> WeightMatrix.ofF32(new float[5], 2, 3));
    }

    @Test
    void ggufLoadsF32F16AndQ8_0TensorsAndPreservesRoundtripMath() {
        int rows = 3, cols = 64;
        float[] src = new float[rows * cols];
        Random rng = new Random(99);
        for (int i = 0; i < src.length; i++) {
            // Keep middle block all zeros to test zero-scale Q8_0 handling
            src[i] = (i >= 32 && i < 64) ? 0f : (float) (rng.nextGaussian() * 2.0);
        }

        byte[] f32Bytes = encodeF32(src);
        byte[] f16Bytes = encodeF16(src);
        byte[] q8Bytes = encodeQ8_0(src);

        byte[] ggufBytes = buildSyntheticGguf(
                List.of(
                        new Kv("general.architecture", 8, "llama"),
                        new Kv("general.alignment", 4, 32)),
                List.of(
                        new TensorSpec("w_f32", new long[] {cols, rows}, Gguf.TYPE_F32, f32Bytes),
                        new TensorSpec("w_f16", new long[] {cols, rows}, Gguf.TYPE_F16, f16Bytes),
                        new TensorSpec("w_q8", new long[] {cols, rows}, Gguf.TYPE_Q8_0, q8Bytes)));

        Gguf g = Gguf.read(ggufBytes);

        // F32 exact roundtrip
        WeightMatrix mF32 = g.matrix("w_f32");
        assertFalse(mF32.isQuantized());
        assertArrayEquals(src, g.floats("w_f32"), 0f);
        assertArrayEquals(src, mF32.toFloats(), 0f);

        // F16 roundtrip
        WeightMatrix mF16 = g.matrix("w_f16");
        assertFalse(mF16.isQuantized());
        float[] gotF16 = mF16.toFloats();
        for (int i = 0; i < src.length; i++) {
            assertEquals(src[i], gotF16[i], 5e-3f, "F16 mismatch at " + i);
        }

        // Q8_0 roundtrip: both floats() and matrix() must agree exactly and stay within Q8_0 step error
        WeightMatrix mQ8 = g.matrix("w_q8");
        assertTrue(mQ8.isQuantized());
        float[] gotQ8Floats = g.floats("w_q8");
        float[] gotQ8Matrix = mQ8.toFloats();
        assertArrayEquals(gotQ8Floats, gotQ8Matrix, 0f);

        // Zero block must decode to exact 0.0
        for (int i = 32; i < 64; i++) assertEquals(0f, gotQ8Matrix[i], 0f);

        // Max quantization error per block is <= amax / 127 * 0.55 (plus tiny fp16 scale rounding)
        for (int b = 0; b < src.length / 32; b++) {
            float amax = 0f;
            for (int j = 0; j < 32; j++) amax = Math.max(amax, Math.abs(src[b * 32 + j]));
            float tol = amax == 0f ? 0f : (amax / 127f) * 0.6f + 1e-4f;
            for (int j = 0; j < 32; j++) {
                assertEquals(src[b * 32 + j], gotQ8Matrix[b * 32 + j], tol, "Q8_0 error too large at block " + b);
            }
        }
    }

    @Test
    void llamaModelRunsBackwardsCompatibleF32F16AndQuantizedQ8_0WithTiedEmbeddings() {
        int dim = 32, hidden = 64, vocab = 8;
        Random rng = new Random(2025);
        float[] embd = randFloats(rng, vocab * dim, 0.3f);
        float[] norm = new float[dim];
        java.util.Arrays.fill(norm, 1.0f);
        float[] wq = randFloats(rng, dim * dim, 0.2f);
        float[] wk = randFloats(rng, dim * dim, 0.2f);
        float[] wv = randFloats(rng, dim * dim, 0.2f);
        float[] wo = randFloats(rng, dim * dim, 0.2f);
        float[] wGate = randFloats(rng, hidden * dim, 0.2f);
        float[] wUp = randFloats(rng, hidden * dim, 0.2f);
        float[] wDown = randFloats(rng, dim * hidden, 0.2f);

        LlamaModel mF32 = new LlamaModel(Gguf.read(buildTinyLlama(dim, hidden, vocab, Gguf.TYPE_F32,
                embd, norm, wq, wk, wv, wo, wGate, wUp, wDown)));
        LlamaModel mF16 = new LlamaModel(Gguf.read(buildTinyLlama(dim, hidden, vocab, Gguf.TYPE_F16,
                embd, norm, wq, wk, wv, wo, wGate, wUp, wDown)));
        LlamaModel mQ8 = new LlamaModel(Gguf.read(buildTinyLlama(dim, hidden, vocab, Gguf.TYPE_Q8_0,
                embd, norm, wq, wk, wv, wo, wGate, wUp, wDown)));

        LlamaModel.State sF32 = mF32.newState(8);
        LlamaModel.State sF16 = mF16.newState(8);
        LlamaModel.State sQ8 = mQ8.newState(8);

        int[] seq = {1, 3, 5};
        for (int pos = 0; pos < seq.length; pos++) {
            mF32.forward(sF32, seq[pos], pos);
            mF16.forward(sF16, seq[pos], pos);
            mQ8.forward(sQ8, seq[pos], pos);
        }

        for (int i = 0; i < vocab; i++) {
            assertEquals(sF32.logits[i], sF16.logits[i], 0.05f, "F16 logit mismatch at " + i);
            assertEquals(sF32.logits[i], sQ8.logits[i], 0.15f, "Q8_0 logit mismatch at " + i);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BeeLLM-2.0-1M-Mood", "BeeLLM-2.0-12M-Mood"})
    void bundledModelsAreQ8_0WithF32NormsAndValidReplies(String model) throws IOException {
        try (InputStream in = getClass().getResourceAsStream("/beeings/models/" + model + ".gguf")) {
            assertNotNull(in, "missing bundled model " + model);
            Gguf g = Gguf.read(in);
            assertEquals(7, g.getInt("general.file_type", -1), "expected MOSTLY_Q8_0 file_type=7");
            assertEquals(Gguf.TYPE_F32, g.tensorInfo("output_norm.weight").type());
            assertEquals(Gguf.TYPE_F32, g.tensorInfo("blk.0.attn_norm.weight").type());
            assertEquals(Gguf.TYPE_F32, g.tensorInfo("blk.0.ffn_norm.weight").type());
            assertEquals(Gguf.TYPE_Q8_0, g.tensorInfo("token_embd.weight").type());
            assertEquals(Gguf.TYPE_Q8_0, g.tensorInfo("output.weight").type());
            assertEquals(Gguf.TYPE_Q8_0, g.tensorInfo("blk.0.attn_q.weight").type());
            assertEquals(Gguf.TYPE_Q8_0, g.tensorInfo("blk.0.ffn_down.weight").type());
        }

        BeeEngine engine = BeeEngineParityTest.engine(model);
        String reply = engine.reply("*swats at you*", "[angry:", BeeEngine.Sampling.GREEDY, new Random(0));
        BeeReply parsed = BeeReply.parse(reply);
        assertEquals("angry", parsed.mood());
        assertFalse(parsed.text().isEmpty());
    }

    // ---- Synthetic GGUF helpers ----

    private record Kv(String key, int type, Object value) {}
    private record TensorSpec(String name, long[] shape, int type, byte[] data) {}

    private static float[] randFloats(Random rng, int n, float scale) {
        float[] a = new float[n];
        for (int i = 0; i < n; i++) a[i] = (float) (rng.nextGaussian() * scale);
        return a;
    }

    private static byte[] encodeByType(float[] vals, int type) {
        return switch (type) {
            case Gguf.TYPE_F32 -> encodeF32(vals);
            case Gguf.TYPE_F16 -> encodeF16(vals);
            case Gguf.TYPE_Q8_0 -> encodeQ8_0(vals);
            default -> throw new IllegalArgumentException("unsupported type " + type);
        };
    }

    private static byte[] encodeF32(float[] vals) {
        ByteBuffer b = ByteBuffer.allocate(vals.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vals) b.putFloat(v);
        return b.array();
    }

    private static byte[] encodeF16(float[] vals) {
        ByteBuffer b = ByteBuffer.allocate(vals.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vals) b.putShort(Float.floatToFloat16(v));
        return b.array();
    }

    private static byte[] encodeQ8_0(float[] vals) {
        int blocks = vals.length / 32;
        ByteBuffer b = ByteBuffer.allocate(blocks * 34).order(ByteOrder.LITTLE_ENDIAN);
        for (int blk = 0; blk < blocks; blk++) {
            int off = blk * 32;
            float amax = 0f;
            for (int j = 0; j < 32; j++) amax = Math.max(amax, Math.abs(vals[off + j]));
            float d = amax / 127f;
            float id = d != 0f ? 1f / d : 0f;
            b.putShort(Float.floatToFloat16(d));
            for (int j = 0; j < 32; j++) {
                float s = vals[off + j] * id;
                int q = s >= 0f ? (int) (s + 0.5f) : (int) (s - 0.5f);
                q = Math.max(-127, Math.min(127, q));
                b.put((byte) q);
            }
        }
        return b.array();
    }

    private static byte[] buildTinyLlama(
            int dim, int hidden, int vocab, int weightType,
            float[] embd, float[] norm, float[] wq, float[] wk, float[] wv, float[] wo,
            float[] wGate, float[] wUp, float[] wDown) {
        List<Kv> kvs = List.of(
                new Kv("general.architecture", 8, "llama"),
                new Kv("llama.embedding_length", 4, dim),
                new Kv("llama.block_count", 4, 1),
                new Kv("llama.attention.head_count", 4, 2),
                new Kv("llama.attention.head_count_kv", 4, 2),
                new Kv("llama.feed_forward_length", 4, hidden),
                new Kv("llama.attention.layer_norm_rms_epsilon", 6, 1e-5f),
                new Kv("llama.rope.freq_base", 6, 10000f));
        List<TensorSpec> tensors = List.of(
                new TensorSpec("token_embd.weight", new long[] {dim, vocab}, weightType, encodeByType(embd, weightType)),
                new TensorSpec("output_norm.weight", new long[] {dim}, Gguf.TYPE_F32, encodeF32(norm)),
                new TensorSpec("blk.0.attn_norm.weight", new long[] {dim}, Gguf.TYPE_F32, encodeF32(norm)),
                new TensorSpec("blk.0.attn_q.weight", new long[] {dim, dim}, weightType, encodeByType(wq, weightType)),
                new TensorSpec("blk.0.attn_k.weight", new long[] {dim, dim}, weightType, encodeByType(wk, weightType)),
                new TensorSpec("blk.0.attn_v.weight", new long[] {dim, dim}, weightType, encodeByType(wv, weightType)),
                new TensorSpec("blk.0.attn_output.weight", new long[] {dim, dim}, weightType, encodeByType(wo, weightType)),
                new TensorSpec("blk.0.ffn_norm.weight", new long[] {dim}, Gguf.TYPE_F32, encodeF32(norm)),
                new TensorSpec("blk.0.ffn_gate.weight", new long[] {dim, hidden}, weightType, encodeByType(wGate, weightType)),
                new TensorSpec("blk.0.ffn_up.weight", new long[] {dim, hidden}, weightType, encodeByType(wUp, weightType)),
                new TensorSpec("blk.0.ffn_down.weight", new long[] {hidden, dim}, weightType, encodeByType(wDown, weightType)));
        return buildSyntheticGguf(kvs, tensors);
    }

    private static byte[] buildSyntheticGguf(List<Kv> kvs, List<TensorSpec> tensors) {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        putInt(hdr, 0x46554747); // "GGUF"
        putInt(hdr, 3);
        putLong(hdr, tensors.size());
        putLong(hdr, kvs.size());
        for (Kv kv : kvs) {
            putString(hdr, kv.key);
            putInt(hdr, kv.type);
            switch (kv.type) {
                case 4 -> putInt(hdr, ((Number) kv.value).intValue());
                case 6 -> putInt(hdr, Float.floatToRawIntBits(((Number) kv.value).floatValue()));
                case 8 -> putString(hdr, (String) kv.value);
                default -> throw new IllegalArgumentException("unsupported kv type " + kv.type);
            }
        }
        long relOff = 0;
        List<Long> offsets = new ArrayList<>();
        for (TensorSpec t : tensors) {
            relOff = align32(relOff);
            offsets.add(relOff);
            putString(hdr, t.name);
            putInt(hdr, t.shape.length);
            for (long d : t.shape) putLong(hdr, d);
            putInt(hdr, t.type);
            putLong(hdr, relOff);
            relOff += t.data.length;
        }
        pad32(hdr);
        long written = 0;
        for (int i = 0; i < tensors.size(); i++) {
            long target = offsets.get(i);
            while (written < target) {
                hdr.write(0);
                written++;
            }
            hdr.writeBytes(tensors.get(i).data);
            written += tensors.get(i).data.length;
        }
        return hdr.toByteArray();
    }

    private static long align32(long n) {
        return (n + 31L) & ~31L;
    }

    private static void pad32(ByteArrayOutputStream out) {
        while ((out.size() & 31) != 0) out.write(0);
    }

    private static void putInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void putLong(ByteArrayOutputStream out, long v) {
        putInt(out, (int) v);
        putInt(out, (int) (v >>> 32));
    }

    private static void putString(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        putLong(out, b.length);
        out.writeBytes(b);
    }
}
