package dev.beeings.engine;

import java.util.Arrays;

/**
 * Llama-architecture transformer forward pass in plain Java (no native code).
 * Weights are immutable {@link WeightMatrix} instances (F32/F16 or Q8_0) shared across threads;
 * per-generation state lives in {@link State}.
 */
public final class LlamaModel {
    private static final int INITIAL_ROPE_POS = 256;
    private static final int INITIAL_STATE_SEQ = 128;

    final int dim, nLayers, nHeads, nKvHeads, headDim, hiddenDim, vocabSize, ropeDim;
    final float eps, ropeBase;

    final WeightMatrix tokenEmbd, output;
    final float[] outputNorm;
    final float[][] attnNorm, ffnNorm;
    final WeightMatrix[] wq, wk, wv, wo, wGate, wUp, wDown;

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

        tokenEmbd = g.takeMatrix("token_embd.weight");
        vocabSize = tokenEmbd.rows();
        outputNorm = g.takeFloats("output_norm.weight");
        output = g.hasTensor("output.weight") ? g.takeMatrix("output.weight") : tokenEmbd;

        attnNorm = new float[nLayers][];
        wq = new WeightMatrix[nLayers];
        wk = new WeightMatrix[nLayers];
        wv = new WeightMatrix[nLayers];
        wo = new WeightMatrix[nLayers];
        ffnNorm = new float[nLayers][];
        wGate = new WeightMatrix[nLayers];
        wUp = new WeightMatrix[nLayers];
        wDown = new WeightMatrix[nLayers];
        for (int l = 0; l < nLayers; l++) {
            String p = "blk." + l + ".";
            attnNorm[l] = g.takeFloats(p + "attn_norm.weight");
            wq[l] = g.takeMatrix(p + "attn_q.weight");
            wk[l] = g.takeMatrix(p + "attn_k.weight");
            wv[l] = g.takeMatrix(p + "attn_v.weight");
            wo[l] = g.takeMatrix(p + "attn_output.weight");
            ffnNorm[l] = g.takeFloats(p + "ffn_norm.weight");
            wGate[l] = g.takeMatrix(p + "ffn_gate.weight");
            wUp[l] = g.takeMatrix(p + "ffn_up.weight");
            wDown[l] = g.takeMatrix(p + "ffn_down.weight");
        }

        buildRopeTables(INITIAL_ROPE_POS);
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

        // Reusable Q8_0 matmul block accumulator scratch (zero allocation per token)
        final float[] matmulScratch = new float[Math.max(vocabSize, Math.max(hiddenDim, Math.max(dim, nHeads * headDim)))];
        final float[][] batchAcc = new float[4][Math.max(hiddenDim, Math.max(dim, nHeads * headDim))];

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
        float[] scratch = s.matmulScratch;
        tokenEmbd.copyRow(token, x);
        int kvDim = kvDim();
        int groups = nHeads / nKvHeads;
        float scale = (float) (1.0 / Math.sqrt(headDim));
        float[] cos = ropeCos[pos];
        float[] sin = ropeSin[pos];

        for (int l = 0; l < nLayers; l++) {
            rmsnorm(s.xb, x, attnNorm[l], eps);
            wq[l].matmul(s.q, s.xb, scratch);
            wk[l].matmul(s.k, s.xb, scratch);
            wv[l].matmul(s.v, s.xb, scratch);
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
            wo[l].matmul(s.xb, s.attOut, scratch);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];

            rmsnorm(s.xb, x, ffnNorm[l], eps);
            wGate[l].matmul(s.hb, s.xb, scratch);
            wUp[l].matmul(s.hb2, s.xb, scratch);
            for (int i = 0; i < hiddenDim; i++) {
                float g = s.hb[i];
                s.hb[i] = g / (1f + (float) Math.exp(-g)) * s.hb2[i];
            }
            wDown[l].matmul(s.xb, s.hb, scratch);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];
        }
        if (computeLogits) {
            rmsnorm(x, x, outputNorm, eps);
            output.matmul(s.logits, x, scratch);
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
        float[][] batchAcc = s.batchAcc;
        float[][] cosTab = ropeCos;
        float[][] sinTab = ropeSin;

        for (int t = 0; t < count; t++) {
            tokenEmbd.copyRow(tokens[startPos + t], xBatch[t]);
        }

        for (int l = 0; l < nLayers; l++) {
            float[] an = attnNorm[l];
            for (int t = 0; t < count; t++) {
                rmsnorm(xbBatch[t], xBatch[t], an, eps);
            }

            wq[l].matmulBatch(qBatch, xbBatch, count, batchAcc);
            wk[l].matmulBatch(kBatch, xbBatch, count, batchAcc);
            wv[l].matmulBatch(vBatch, xbBatch, count, batchAcc);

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

            wo[l].matmulBatch(xbBatch, attOutBatch, count, batchAcc);
            for (int t = 0; t < count; t++) {
                float[] xt = xBatch[t], xbt = xbBatch[t];
                for (int i = 0; i < dim; i++) xt[i] += xbt[i];
            }

            float[] fn = ffnNorm[l];
            for (int t = 0; t < count; t++) {
                rmsnorm(xbBatch[t], xBatch[t], fn, eps);
            }
            wGate[l].matmulBatch(hbBatch, xbBatch, count, batchAcc);
            wUp[l].matmulBatch(hb2Batch, xbBatch, count, batchAcc);

            for (int t = 0; t < count; t++) {
                float[] hbt = hbBatch[t], hb2t = hb2Batch[t];
                for (int i = 0; i < hiddenDim; i++) {
                    float g = hbt[i];
                    hbt[i] = g / (1f + (float) Math.exp(-g)) * hb2t[i];
                }
            }

            wDown[l].matmulBatch(xbBatch, hbBatch, count, batchAcc);
            for (int t = 0; t < count; t++) {
                float[] xt = xBatch[t], xbt = xbBatch[t];
                for (int i = 0; i < dim; i++) xt[i] += xbt[i];
            }
        }

        if (computeLastLogits) {
            System.arraycopy(xBatch[count - 1], 0, s.x, 0, dim);
            rmsnorm(s.x, s.x, outputNorm, eps);
            output.matmul(s.logits, s.x, s.matmulScratch);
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
}
