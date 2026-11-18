package dev.beechat.engine;

/**
 * Llama-architecture transformer forward pass in plain Java (no native code).
 * Weights are immutable and shared; per-generation state lives in {@link State}.
 */
public final class LlamaModel {
    final int dim, nLayers, nHeads, nKvHeads, headDim, hiddenDim, vocabSize, ropeDim;
    final float eps, ropeBase;

    final float[] tokenEmbd, outputNorm, output;
    final float[][] attnNorm, wq, wk, wv, wo, ffnNorm, wGate, wUp, wDown;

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

        tokenEmbd = g.floats("token_embd.weight");
        vocabSize = tokenEmbd.length / dim;
        outputNorm = g.floats("output_norm.weight");
        output = g.hasTensor("output.weight") ? g.floats("output.weight") : tokenEmbd; // tied embeddings

        attnNorm = new float[nLayers][];
        wq = new float[nLayers][];
        wk = new float[nLayers][];
        wv = new float[nLayers][];
        wo = new float[nLayers][];
        ffnNorm = new float[nLayers][];
        wGate = new float[nLayers][];
        wUp = new float[nLayers][];
        wDown = new float[nLayers][];
        for (int l = 0; l < nLayers; l++) {
            String p = "blk." + l + ".";
            attnNorm[l] = g.floats(p + "attn_norm.weight");
            wq[l] = g.floats(p + "attn_q.weight");
            wk[l] = g.floats(p + "attn_k.weight");
            wv[l] = g.floats(p + "attn_v.weight");
            wo[l] = g.floats(p + "attn_output.weight");
            ffnNorm[l] = g.floats(p + "ffn_norm.weight");
            wGate[l] = g.floats(p + "ffn_gate.weight");
            wUp[l] = g.floats(p + "ffn_up.weight");
            wDown[l] = g.floats(p + "ffn_down.weight");
        }
    }

    int kvDim() {
        return nKvHeads * headDim;
    }

    /** Scratch buffers + KV cache for one sequence. Not thread-safe; reuse per thread. */
    final class State {
        final int maxSeq;
        final float[] x = new float[dim], xb = new float[dim];
        final float[] q = new float[nHeads * headDim], k = new float[kvDim()], v = new float[kvDim()];
        final float[] att, attOut = new float[nHeads * headDim];
        final float[] hb = new float[hiddenDim], hb2 = new float[hiddenDim];
        final float[] logits = new float[vocabSize];
        final float[][] keyCache, valueCache;

        State(int maxSeq) {
            this.maxSeq = maxSeq;
            att = new float[maxSeq];
            keyCache = new float[nLayers][maxSeq * kvDim()];
            valueCache = new float[nLayers][maxSeq * kvDim()];
        }
    }

    State newState(int maxSeq) {
        return new State(maxSeq);
    }

    /** Runs one token at position {@code pos}; fills {@code s.logits}. */
    void forward(State s, int token, int pos) {
        if (pos >= s.maxSeq) throw new IllegalStateException("sequence too long");
        float[] x = s.x;
        System.arraycopy(tokenEmbd, token * dim, x, 0, dim);
        int kvDim = kvDim();
        int groups = nHeads / nKvHeads;
        float scale = (float) (1.0 / Math.sqrt(headDim));

        for (int l = 0; l < nLayers; l++) {
            rmsnorm(s.xb, x, attnNorm[l], eps);
            matmul(s.q, s.xb, wq[l], dim, nHeads * headDim);
            matmul(s.k, s.xb, wk[l], dim, kvDim);
            matmul(s.v, s.xb, wv[l], dim, kvDim);
            rope(s.q, nHeads, pos);
            rope(s.k, nKvHeads, pos);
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
            matmul(s.xb, s.attOut, wo[l], nHeads * headDim, dim);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];

            rmsnorm(s.xb, x, ffnNorm[l], eps);
            matmul(s.hb, s.xb, wGate[l], dim, hiddenDim);
            matmul(s.hb2, s.xb, wUp[l], dim, hiddenDim);
            for (int i = 0; i < hiddenDim; i++) {
                float g = s.hb[i];
                s.hb[i] = g / (1f + (float) Math.exp(-g)) * s.hb2[i];
            }
            matmul(s.xb, s.hb, wDown[l], hiddenDim, dim);
            for (int i = 0; i < dim; i++) x[i] += s.xb[i];
        }
        rmsnorm(x, x, outputNorm, eps);
        matmul(s.logits, x, output, dim, vocabSize);
    }

    /** llama.cpp "normal" RoPE: rotates adjacent pairs within each head. */
    private void rope(float[] vec, int heads, int pos) {
        for (int h = 0; h < heads; h++) {
            int off = h * headDim;
            for (int i = 0; i < ropeDim; i += 2) {
                double theta = pos * Math.pow(ropeBase, -(double) i / ropeDim);
                float c = (float) Math.cos(theta), sn = (float) Math.sin(theta);
                float a = vec[off + i], b = vec[off + i + 1];
                vec[off + i] = a * c - b * sn;
                vec[off + i + 1] = a * sn + b * c;
            }
        }
    }

    private static void rmsnorm(float[] out, float[] x, float[] w, float eps) {
        double ss = 0;
        for (float v : x) ss += v * v;
        float inv = (float) (1.0 / Math.sqrt(ss / x.length + eps));
        for (int i = 0; i < x.length; i++) out[i] = x[i] * inv * w[i];
    }

    /** out[o] = sum_i W[o*in + i] * x[i]; W in ggml layout (ne0 = in, ne1 = out). */
    private static void matmul(float[] out, float[] x, float[] w, int in, int outDim) {
        for (int o = 0; o < outDim; o++) {
            int base = o * in;
            float sum = 0;
            for (int i = 0; i < in; i++) sum += w[base + i] * x[i];
            out[o] = sum;
        }
    }
}
