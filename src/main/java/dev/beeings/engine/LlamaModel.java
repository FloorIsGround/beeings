package dev.beeings.engine;

import java.util.Arrays;

/**
 * Llama-architecture transformer forward pass in plain Java (no native code).
 * Weights are immutable and shared; per-generation state lives in {@link State}.
 */
public final class LlamaModel {
    private static final int INITIAL_ROPE_POS = 256;
    private static final int INITIAL_STATE_SEQ = 128;

    final int dim, nLayers, nHeads, nKvHeads, headDim, hiddenDim, vocabSize, ropeDim;
    final float eps, ropeBase;

    final float[] tokenEmbd, outputNorm;
    final float[][] outputT; // [dim][vocabSize]
    final float[][] attnNorm, ffnNorm;
    // Transposed per-layer weights [layer][in][out] so inner loops over contiguous out[] auto-vectorize in HotSpot C2.
    final float[][][] wqT, wkT, wvT, woT, wGateT, wUpT, wDownT;

    private volatile float[][] ropeCos;
    private volatile float[][] ropeSin;

    LlamaModel(Gguf g) {
        String arch = g.getString("general.architecture");
        if (!"llama".equals(arch)) throw new IllegalArgumentException("unsupported architecture: " + arch);
        dim = g.getInt("llama.embedding_length", -1);
        nLayers = g.getInt("llama.block_count", -1);
        nHeads = g.getInt("llama.attention.head_count", -1);
        nKvHeads = g.getInt("llama.attention.head_count_kv", nHeads);
        headDim = g.getInt("llama.attention.key_length", dim / nHeads);
        hiddenDim = g.getInt("llama.feed_forward_length", -1);
        ropeDim = g.getInt("llama.rope.dimension_count", headDim);
        eps = g.getFloat("llama.attention.layer_norm_rms_epsilon", 1e-5f);
        ropeBase = g.getFloat("llama.rope.freq_base", 10000f);

        tokenEmbd = g.takeFloats("token_embd.weight");
        vocabSize = tokenEmbd.length / dim;
        outputNorm = g.takeFloats("output_norm.weight");
        float[] outputRaw = g.hasTensor("output.weight") ? g.takeFloats("output.weight") : tokenEmbd;
        outputT = transposeToRows(outputRaw, dim, vocabSize);

        int qDim = nHeads * headDim;
        int kvDim = kvDim();

        attnNorm = new float[nLayers][];
        wqT = new float[nLayers][][];
        wkT = new float[nLayers][][];
        wvT = new float[nLayers][][];
        woT = new float[nLayers][][];
        ffnNorm = new float[nLayers][];
        wGateT = new float[nLayers][][];
        wUpT = new float[nLayers][][];
        wDownT = new float[nLayers][][];
        for (int l = 0; l < nLayers; l++) {
            String p = "blk." + l + ".";
            attnNorm[l] = g.takeFloats(p + "attn_norm.weight");
            wqT[l] = transposeToRows(g.takeFloats(p + "attn_q.weight"), dim, qDim);
            wkT[l] = transposeToRows(g.takeFloats(p + "attn_k.weight"), dim, kvDim);
            wvT[l] = transposeToRows(g.takeFloats(p + "attn_v.weight"), dim, kvDim);
            woT[l] = transposeToRows(g.takeFloats(p + "attn_output.weight"), qDim, dim);
            ffnNorm[l] = g.takeFloats(p + "ffn_norm.weight");
            wGateT[l] = transposeToRows(g.takeFloats(p + "ffn_gate.weight"), dim, hiddenDim);
            wUpT[l] = transposeToRows(g.takeFloats(p + "ffn_up.weight"), dim, hiddenDim);
            wDownT[l] = transposeToRows(g.takeFloats(p + "ffn_down.weight"), hiddenDim, dim);
        }

        buildRopeTables(INITIAL_ROPE_POS);
    }

    /** Converts ggml row-major {@code W[outDim][in]} into {@code W_T[in][outDim]} for SIMD-friendly matmul. */
    private static float[][] transposeToRows(float[] w, int in, int outDim) {
        float[][] t = new float[in][outDim];
        final int tile = 32;
        for (int o0 = 0; o0 < outDim; o0 += tile) {
            int oEnd = Math.min(o0 + tile, outDim);
            for (int i0 = 0; i0 < in; i0 += tile) {
                int iEnd = Math.min(i0 + tile, in);
                for (int o = o0; o < oEnd; o++) {
                    int base = o * in;
                    for (int i = i0; i < iEnd; i++) {
                        t[i][o] = w[base + i];
                    }
                }
            }
        }
        return t;
    }

    private synchronized void buildRopeTables(int length) {
        if (ropeCos != null && ropeCos.length >= length) return;
        int half = ropeDim >>> 1;
        double[] invFreq = new double[half];
        for (int p = 0; p < half; p++) {
            invFreq[p] = Math.pow(ropeBase, -(double) (p << 1) / ropeDim);
        }
        float[][] cos = new float[length][half];
        float[][] sin = new float[length][half];
        for (int pos = 0; pos < length; pos++) {
            float[] c = cos[pos];
            float[] s = sin[pos];
            for (int p = 0; p < half; p++) {
                double theta = pos * invFreq[p];
                c[p] = (float) Math.cos(theta);
                s[p] = (float) Math.sin(theta);
            }
        }
        ropeCos = cos;
        ropeSin = sin;
    }

    private void ensureRopeCapacity(int minLen) {
        if (ropeCos.length < minLen) {
            int next = Math.max(minLen, ropeCos.length * 2);
            buildRopeTables(next);
        }
    }

    int kvDim() {
        return nKvHeads * headDim;
    }

    /** Scratch buffers + KV cache for one sequence. Not thread-safe; reuse per thread. */
    final class State {
        final int maxSeq;
        int capacity;
        final float[] x = new float[dim], xb = new float[dim];
        final float[] q = new float[nHeads * headDim], k = new float[kvDim()], v = new float[kvDim()];
        float[] att;
        final float[] attOut = new float[nHeads * headDim];
        final float[] hb = new float[hiddenDim], hb2 = new float[hiddenDim];
        final float[] logits = new float[vocabSize];
        final float[][] keyCache, valueCache;

        // Reusable primitive sampler scratch (zero allocation per token)
        final int[] sampleIdx = new int[vocabSize];
        final float[] sampleVal = new float[vocabSize];
        final double[] sampleProb = new double[vocabSize];

        // Lazily grown batched-prefill scratch buffers (separate float[] per token for C2 SIMD auto-vectorization)
        int batchCap;
        float[][] xBatch;
        float[][] xbBatch;
        float[][] qBatch;
        float[][] kBatch;
        float[][] vBatch;
        float[][] attOutBatch;
        float[][] hbBatch;
        float[][] hb2Batch;

        State(int maxSeq) {
            this.maxSeq = maxSeq;
            this.capacity = Math.min(INITIAL_STATE_SEQ, maxSeq);
            int kvDim = kvDim();
            att = new float[capacity];
            keyCache = new float[nLayers][capacity * kvDim];
            valueCache = new float[nLayers][capacity * kvDim];
        }

        void ensureCapacity(int needed) {
            if (needed > maxSeq) throw new IllegalStateException("sequence too long");
            if (needed <= capacity) return;
            int next = Math.min(maxSeq, Math.max(needed, capacity * 2));
            int kvDim = kvDim();
            att = Arrays.copyOf(att, next);
            for (int l = 0; l < nLayers; l++) {
                keyCache[l] = Arrays.copyOf(keyCache[l], next * kvDim);
                valueCache[l] = Arrays.copyOf(valueCache[l], next * kvDim);
            }
            capacity = next;
        }

        void ensureBatchCapacity(int count) {
            if (count <= batchCap) return;
            int next = Math.max(count, Math.max(16, batchCap * 2));
            int qDim = nHeads * headDim;
            int kvDim = kvDim();
            xBatch = new float[next][dim];
            xbBatch = new float[next][dim];
            qBatch = new float[next][qDim];
            kBatch = new float[next][kvDim];
            vBatch = new float[next][kvDim];
            attOutBatch = new float[next][qDim];
            hbBatch = new float[next][hiddenDim];
            hb2Batch = new float[next][hiddenDim];
            batchCap = next;
        }
    }

    State newState(int maxSeq) {
        return new State(maxSeq);
    }

    /** Runs one token at position {@code pos}; fills {@code s.logits}. */
    void forward(State s, int token, int pos) {
        forward(s, token, pos, true);
    }

    /**
     * Runs one token at position {@code pos}, updating the KV cache.
     * When {@code computeLogits} is false, skips final RMSNorm and LM-head projection.
     */
    void forward(State s, int token, int pos, boolean computeLogits) {
        s.ensureCapacity(pos + 1);
        ensureRopeCapacity(pos + 1);
        float[] x = s.x;
        System.arraycopy(tokenEmbd, token * dim, x, 0, dim);
        int qDim = nHeads * headDim;
        int kvDim = kvDim();
        int groups = nHeads / nKvHeads;
        float scale = (float) (1.0 / Math.sqrt(headDim));
        float[] cos = ropeCos[pos];
        float[] sin = ropeSin[pos];

        for (int l = 0; l < nLayers; l++) {
            rmsnorm(s.xb, x, attnNorm[l], eps);
            matmulT(s.q, s.xb, wqT[l], dim, qDim);
            matmulT(s.k, s.xb, wkT[l], dim, kvDim);
            matmulT(s.v, s.xb, wvT[l], dim, kvDim);
            rope(s.q, nHeads, cos, sin);
            rope(s.k, nKvHeads, cos, sin);
            System.arraycopy(s.k, 0, s.keyCache[l], pos * kvDim, kvDim);
            System.arraycopy(s.v, 0, s.valueCache[l], pos * kvDim, kvDim);

            float[] kc = s.keyCache[l], vc = s.valueCache[l];
            for (int h = 0; h < nHeads; h++) {
                int qOff = h * headDim;
                int kvOff = (h / groups) * headDim;
                float max = Float.NEGATIVE_INFINITY;
                for (int t = 0; t <= pos; t++) {
                    int kOff = t * kvDim + kvOff;
                    float dot = 0;
                    for (int i = 0; i < headDim; i++) dot += s.q[qOff + i] * kc[kOff + i];
                    dot *= scale;
                    s.att[t] = dot;
                    if (dot > max) max = dot;
                }
                float sum = 0;
                for (int t = 0; t <= pos; t++) {
                    float e = (float) Math.exp(s.att[t] - max);
                    s.att[t] = e;
                    sum += e;
                }
                for (int i = 0; i < headDim; i++) s.attOut[qOff + i] = 0;
                for (int t = 0; t <= pos; t++) {
                    float a = s.att[t] / sum;
                    int vOff = t * kvDim + kvOff;
                    for (int i = 0; i < headDim; i++) s.attOut[qOff + i] += a * vc[vOff + i];
                }
            }
            matmulT(s.xb, s.attOut, woT[l], qDim, dim);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];

            rmsnorm(s.xb, x, ffnNorm[l], eps);
            matmulT(s.hb, s.xb, wGateT[l], dim, hiddenDim);
            matmulT(s.hb2, s.xb, wUpT[l], dim, hiddenDim);
            for (int i = 0; i < hiddenDim; i++) {
                float g = s.hb[i];
                s.hb[i] = g / (1f + (float) Math.exp(-g)) * s.hb2[i];
            }
            matmulT(s.xb, s.hb, wDownT[l], hiddenDim, dim);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];
        }
        if (computeLogits) {
            rmsnorm(x, x, outputNorm, eps);
            matmulT(s.logits, x, outputT, dim, vocabSize);
        }
    }

    /**
     * Batched prompt prefill: processes {@code count} tokens from {@code tokens[startPos .. startPos + count - 1]}
     * at positions {@code startPos .. startPos + count - 1}, streaming layer weights across token groups.
     * When {@code computeLastLogits} is true, fills {@code s.logits} for the last token in the batch.
     */
    void forwardBatch(State s, int[] tokens, int startPos, int count, boolean computeLastLogits) {
        if (count <= 0) return;
        if (count == 1) {
            forward(s, tokens[startPos], startPos, computeLastLogits);
            return;
        }
        int endPos = startPos + count;
        s.ensureCapacity(endPos);
        ensureRopeCapacity(endPos);
        s.ensureBatchCapacity(count);

        int qDim = nHeads * headDim;
        int kvDim = kvDim();
        int groups = nHeads / nKvHeads;
        float scale = (float) (1.0 / Math.sqrt(headDim));

        float[][] xBatch = s.xBatch;
        float[][] xbBatch = s.xbBatch;
        float[][] qBatch = s.qBatch;
        float[][] kBatch = s.kBatch;
        float[][] vBatch = s.vBatch;
        float[][] attOutBatch = s.attOutBatch;
        float[][] hbBatch = s.hbBatch;
        float[][] hb2Batch = s.hb2Batch;
        float[][] cosTab = ropeCos;
        float[][] sinTab = ropeSin;

        for (int t = 0; t < count; t++) {
            System.arraycopy(tokenEmbd, tokens[startPos + t] * dim, xBatch[t], 0, dim);
        }

        for (int l = 0; l < nLayers; l++) {
            float[] an = attnNorm[l];
            for (int t = 0; t < count; t++) {
                rmsnorm(xbBatch[t], xBatch[t], an, eps);
            }

            matmulBatchT(qBatch, xbBatch, wqT[l], dim, qDim, count);
            matmulBatchT(kBatch, xbBatch, wkT[l], dim, kvDim, count);
            matmulBatchT(vBatch, xbBatch, wvT[l], dim, kvDim, count);

            float[] kc = s.keyCache[l];
            float[] vc = s.valueCache[l];
            for (int t = 0; t < count; t++) {
                int pos = startPos + t;
                rope(qBatch[t], nHeads, cosTab[pos], sinTab[pos]);
                rope(kBatch[t], nKvHeads, cosTab[pos], sinTab[pos]);
                System.arraycopy(kBatch[t], 0, kc, pos * kvDim, kvDim);
                System.arraycopy(vBatch[t], 0, vc, pos * kvDim, kvDim);
            }

            // Causal attention
            for (int t = 0; t < count; t++) {
                int pos = startPos + t;
                float[] qt = qBatch[t];
                float[] outT = attOutBatch[t];
                for (int h = 0; h < nHeads; h++) {
                    int qOff = h * headDim;
                    int kvOff = (h / groups) * headDim;
                    float max = Float.NEGATIVE_INFINITY;
                    for (int p = 0; p <= pos; p++) {
                        int kOff = p * kvDim + kvOff;
                        float dot = 0;
                        for (int i = 0; i < headDim; i++) dot += qt[qOff + i] * kc[kOff + i];
                        dot *= scale;
                        s.att[p] = dot;
                        if (dot > max) max = dot;
                    }
                    float sum = 0;
                    for (int p = 0; p <= pos; p++) {
                        float e = (float) Math.exp(s.att[p] - max);
                        s.att[p] = e;
                        sum += e;
                    }
                    for (int i = 0; i < headDim; i++) outT[qOff + i] = 0;
                    for (int p = 0; p <= pos; p++) {
                        float a = s.att[p] / sum;
                        int vOff = p * kvDim + kvOff;
                        for (int i = 0; i < headDim; i++) outT[qOff + i] += a * vc[vOff + i];
                    }
                }
            }

            matmulBatchT(xbBatch, attOutBatch, woT[l], qDim, dim, count);
            for (int t = 0; t < count; t++) {
                float[] xt = xBatch[t], xbt = xbBatch[t];
                for (int i = 0; i < dim; i++) xt[i] += xbt[i];
            }

            float[] fn = ffnNorm[l];
            for (int t = 0; t < count; t++) {
                rmsnorm(xbBatch[t], xBatch[t], fn, eps);
            }
            matmulBatchT(hbBatch, xbBatch, wGateT[l], dim, hiddenDim, count);
            matmulBatchT(hb2Batch, xbBatch, wUpT[l], dim, hiddenDim, count);

            for (int t = 0; t < count; t++) {
                float[] hbt = hbBatch[t], hb2t = hb2Batch[t];
                for (int i = 0; i < hiddenDim; i++) {
                    float g = hbt[i];
                    hbt[i] = g / (1f + (float) Math.exp(-g)) * hb2t[i];
                }
            }

            matmulBatchT(xbBatch, hbBatch, wDownT[l], hiddenDim, dim, count);
            for (int t = 0; t < count; t++) {
                float[] xt = xBatch[t], xbt = xbBatch[t];
                for (int i = 0; i < dim; i++) xt[i] += xbt[i];
            }
        }

        if (computeLastLogits) {
            System.arraycopy(xBatch[count - 1], 0, s.x, 0, dim);
            rmsnorm(s.x, s.x, outputNorm, eps);
            matmulT(s.logits, s.x, outputT, dim, vocabSize);
        }
    }

    /** llama.cpp "normal" RoPE: rotates adjacent pairs within each head using precomputed cos/sin. */
    private void rope(float[] vec, int heads, float[] cos, float[] sin) {
        int half = ropeDim >>> 1;
        for (int h = 0; h < heads; h++) {
            int off = h * headDim;
            for (int p = 0; p < half; p++) {
                int i = off + (p << 1);
                float c = cos[p], sn = sin[p];
                float a = vec[i], b = vec[i + 1];
                vec[i] = a * c - b * sn;
                vec[i + 1] = a * sn + b * c;
            }
        }
    }

    private static void rmsnorm(float[] out, float[] x, float[] w, float eps) {
        double ss = 0;
        for (float v : x) ss += v * v;
        float inv = (float) (1.0 / Math.sqrt(ss / x.length + eps));
        for (int i = 0; i < x.length; i++) out[i] = x[i] * inv * w[i];
    }

    /**
     * Single-token matrix-vector multiply using transposed {@code wT[in][outDim]} with 4-way {@code i}
     * unrolling. Contiguous inner loops over {@code out[]} auto-vectorize via HotSpot C2 SuperWord
     * while preserving exact left-to-right FP summation order.
     */
    private static void matmulT(float[] out, float[] x, float[][] wT, int in, int outDim) {
        Arrays.fill(out, 0, outDim, 0f);
        int i = 0;
        for (; i + 3 < in; i += 4) {
            float x0 = x[i], x1 = x[i + 1], x2 = x[i + 2], x3 = x[i + 3];
            float[] r0 = wT[i], r1 = wT[i + 1], r2 = wT[i + 2], r3 = wT[i + 3];
            for (int o = 0; o < outDim; o++) {
                out[o] = (((out[o] + x0 * r0[o]) + x1 * r1[o]) + x2 * r2[o]) + x3 * r3[o];
            }
        }
        for (; i < in; i++) {
            float xi = x[i];
            float[] r = wT[i];
            for (int o = 0; o < outDim; o++) {
                out[o] += xi * r[o];
            }
        }
    }

    /**
     * Batched GEMM using transposed {@code wT[in][outDim]}: processes 4 tokens at once per weight row
     * so each weight vector is loaded once and reused across 4 SIMD output streams with exact FP order.
     */
    private static void matmulBatchT(float[][] outRows, float[][] xRows, float[][] wT, int in, int outDim, int count) {
        int t = 0;
        for (; t + 3 < count; t += 4) {
            float[] x0 = xRows[t], x1 = xRows[t + 1], x2 = xRows[t + 2], x3 = xRows[t + 3];
            float[] o0 = outRows[t], o1 = outRows[t + 1], o2 = outRows[t + 2], o3 = outRows[t + 3];
            Arrays.fill(o0, 0, outDim, 0f);
            Arrays.fill(o1, 0, outDim, 0f);
            Arrays.fill(o2, 0, outDim, 0f);
            Arrays.fill(o3, 0, outDim, 0f);
            for (int i = 0; i < in; i++) {
                float xv0 = x0[i], xv1 = x1[i], xv2 = x2[i], xv3 = x3[i];
                float[] wRow = wT[i];
                for (int o = 0; o < outDim; o++) {
                    float wv = wRow[o];
                    o0[o] += xv0 * wv;
                    o1[o] += xv1 * wv;
                    o2[o] += xv2 * wv;
                    o3[o] += xv3 * wv;
                }
            }
        }
        for (; t + 1 < count; t += 2) {
            float[] x0 = xRows[t], x1 = xRows[t + 1];
            float[] o0 = outRows[t], o1 = outRows[t + 1];
            Arrays.fill(o0, 0, outDim, 0f);
            Arrays.fill(o1, 0, outDim, 0f);
            for (int i = 0; i < in; i++) {
                float xv0 = x0[i], xv1 = x1[i];
                float[] wRow = wT[i];
                for (int o = 0; o < outDim; o++) {
                    float wv = wRow[o];
                    o0[o] += xv0 * wv;
                    o1[o] += xv1 * wv;
                }
            }
        }
        if (t < count) {
            matmulT(outRows[t], xRows[t], wT, in, outDim);
        }
    }
}
