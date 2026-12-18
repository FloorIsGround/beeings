package dev.beeings.engine;

import java.util.Arrays;

/**
 * Immutable 2D weight matrix stored in ggml logical order ({@code rows = ne1}, {@code cols = ne0}),
 * supporting both F32 (also used for dequantized F16) and symmetric block-32 Q8_0 quantization.
 *
 * <p>Both F32 and Q8_0 weights are stored transposed by input column so inner loops run contiguously
 * over {@code out[0..rows-1]} for HotSpot C2 SuperWord AVX2/AVX-512 auto-vectorization without
 * horizontal float reductions:
 * <ul>
 *   <li>F32: {@code f32T[col][row]} ({@code 4 bytes/weight})</li>
 *   <li>Q8_0: {@code q8T[(b * 32 + j) * rows + r]} and {@code scalesT[b * rows + r]}
 *       ({@code 1.125 bytes/weight})</li>
 * </ul>
 * Both single-token {@link #matmul} and 4-token batched {@link #matmulBatch} preserve exact
 * left-to-right floating-point summation order for bit-exact equivalence.
 */
public final class WeightMatrix {
    public static final int Q8_0_BLOCK_SIZE = 32;

    private static final ThreadLocal<float[]> MATMUL_SCRATCH = ThreadLocal.withInitial(() -> new float[0]);

    private final int rows;
    private final int cols;
    private final float[][] f32T;
    private final byte[] q8T;
    private final float[] scalesT;

    private WeightMatrix(int rows, int cols, float[][] f32T, byte[] q8T, float[] scalesT) {
        this.rows = rows;
        this.cols = cols;
        this.f32T = f32T;
        this.q8T = q8T;
        this.scalesT = scalesT;
    }

    /** Wraps a row-major F32 weight matrix ({@code rows * cols}) into SIMD-friendly transposed layout. */
    public static WeightMatrix ofF32(float[] data, int rows, int cols) {
        if (rows <= 0 || cols <= 0 || data.length != rows * cols) {
            throw new IllegalArgumentException(
                    "invalid F32 shape " + rows + "x" + cols + " for length " + data.length);
        }
        return new WeightMatrix(rows, cols, transposeToRows(data, cols, rows), null, null);
    }

    /**
     * Wraps row-major Q8_0 weights ({@code qs.length == rows * cols},
     * {@code scales.length == rows * (cols / 32)}) and unpacks them into column-contiguous layout.
     */
    public static WeightMatrix ofQ8_0(byte[] qs, float[] scales, int rows, int cols) {
        if (rows <= 0 || cols <= 0 || (cols % Q8_0_BLOCK_SIZE) != 0) {
            throw new IllegalArgumentException(
                    "Q8_0 requires positive rows and cols divisible by " + Q8_0_BLOCK_SIZE
                            + ", got " + rows + "x" + cols);
        }
        int blocksPerRow = cols / Q8_0_BLOCK_SIZE;
        if (qs.length != rows * cols || scales.length != rows * blocksPerRow) {
            throw new IllegalArgumentException(
                    "invalid Q8_0 buffer lengths for " + rows + "x" + cols
                            + ": qs=" + qs.length + ", scales=" + scales.length);
        }
        byte[] q8T = new byte[rows * cols];
        float[] scalesT = new float[rows * blocksPerRow];
        for (int r = 0; r < rows; r++) {
            int rowQBase = r * cols;
            int rowSBase = r * blocksPerRow;
            for (int b = 0; b < blocksPerRow; b++) {
                scalesT[b * rows + r] = scales[rowSBase + b];
                int colBase = b * Q8_0_BLOCK_SIZE;
                for (int j = 0; j < Q8_0_BLOCK_SIZE; j++) {
                    q8T[(colBase + j) * rows + r] = qs[rowQBase + colBase + j];
                }
            }
        }
        return new WeightMatrix(rows, cols, null, q8T, scalesT);
    }

    /** Package-private fast path for streaming GGUF loader that unpacks directly into transposed arrays. */
    static WeightMatrix ofQ8_0Transposed(byte[] q8T, float[] scalesT, int rows, int cols) {
        if (rows <= 0 || cols <= 0 || (cols % Q8_0_BLOCK_SIZE) != 0) {
            throw new IllegalArgumentException(
                    "Q8_0 requires positive rows and cols divisible by " + Q8_0_BLOCK_SIZE
                            + ", got " + rows + "x" + cols);
        }
        int blocksPerRow = cols / Q8_0_BLOCK_SIZE;
        if (q8T.length != rows * cols || scalesT.length != rows * blocksPerRow) {
            throw new IllegalArgumentException(
                    "invalid transposed Q8_0 buffer lengths for " + rows + "x" + cols);
        }
        return new WeightMatrix(rows, cols, null, q8T, scalesT);
    }

    /** Converts ggml row-major {@code W[outDim][in]} into {@code W_T[in][outDim]} with 32x32 cache blocking. */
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

    public int rows() {
        return rows;
    }

    public int cols() {
        return cols;
    }

    public boolean isQuantized() {
        return q8T != null;
    }

    /** Copies (dequantizing if needed) row {@code row} of length {@code cols} into {@code dst[0..cols-1]}. */
    public void copyRow(int row, float[] dst) {
        if (f32T != null) {
            for (int c = 0; c < cols; c++) {
                dst[c] = f32T[c][row];
            }
            return;
        }
        int blocksPerRow = cols / Q8_0_BLOCK_SIZE;
        for (int b = 0; b < blocksPerRow; b++) {
            float d = scalesT[b * rows + row];
            int colBase = b * Q8_0_BLOCK_SIZE;
            for (int j = 0; j < Q8_0_BLOCK_SIZE; j++) {
                dst[colBase + j] = q8T[(colBase + j) * rows + row] * d;
            }
        }
    }

    /** Dequantizes (or un-transposes) the entire matrix to a new row-major F32 array. */
    public float[] toFloats() {
        float[] out = new float[rows * cols];
        if (f32T != null) {
            for (int c = 0; c < cols; c++) {
                float[] col = f32T[c];
                for (int r = 0; r < rows; r++) {
                    out[r * cols + c] = col[r];
                }
            }
            return out;
        }
        int blocksPerRow = cols / Q8_0_BLOCK_SIZE;
        for (int b = 0; b < blocksPerRow; b++) {
            int sBase = b * rows;
            int colBase = b * Q8_0_BLOCK_SIZE;
            for (int j = 0; j < Q8_0_BLOCK_SIZE; j++) {
                int qBase = (colBase + j) * rows;
                int col = colBase + j;
                for (int r = 0; r < rows; r++) {
                    out[r * cols + col] = q8T[qBase + r] * scalesT[sBase + r];
                }
            }
        }
        return out;
    }

    /** Computes {@code out[o] = sum_{i=0..cols-1} W[o, i] * x[i]} for {@code o = 0..rows-1}. */
    public void matmul(float[] out, float[] x) {
        if (q8T != null) {
            matmulQ8F32(out, x, q8T, scalesT, rows, cols, scratch(rows));
        } else {
            matmulF32T(out, x, f32T, cols, rows);
        }
    }

    /** Overload accepting a caller-owned scratch buffer of length {@code >= rows}. */
    void matmul(float[] out, float[] x, float[] scratch) {
        if (q8T != null) {
            matmulQ8F32(out, x, q8T, scalesT, rows, cols, scratch);
        } else {
            matmulF32T(out, x, f32T, cols, rows);
        }
    }

    /**
     * Batched GEMM across {@code count} tokens, reusing each weight row/block across up to 4 tokens
     * while preserving bit-exact equivalence with sequential {@link #matmul}.
     * {@code accBatch} must provide at least 4 scratch arrays of length {@code >= rows}.
     */
    void matmulBatch(float[][] outRows, float[][] xRows, int count, float[][] accBatch) {
        if (q8T != null) {
            matmulBatchQ8F32(outRows, xRows, q8T, scalesT, rows, cols, count, accBatch);
        } else {
            matmulBatchF32T(outRows, xRows, f32T, cols, rows, count);
        }
    }

    private static float[] scratch(int rows) {
        float[] s = MATMUL_SCRATCH.get();
        if (s.length < rows) {
            s = new float[rows];
            MATMUL_SCRATCH.set(s);
        }
        return s;
    }

    /**
     * Single-token F32 matrix-vector multiply using transposed {@code wT[in][outDim]} with 4-way
     * {@code i} unrolling. Preserves exact left-to-right FP summation order.
     */
    private static void matmulF32T(float[] out, float[] x, float[][] wT, int in, int outDim) {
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
     * Batched F32 GEMM using transposed {@code wT[in][outDim]}: reuses each weight row across 4
     * SIMD output streams with exact left-to-right FP summation order.
     */
    private static void matmulBatchF32T(
            float[][] outRows, float[][] xRows, float[][] wT, int in, int outDim, int count) {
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
            matmulF32T(outRows[t], xRows[t], wT, in, outDim);
        }
    }

    /**
     * Vectorized Q8_0 x F32 matrix-vector product.
     * Each 32-element quantization block accumulates into {@code acc[0..outDim-1]} four input columns
     * at a time so HotSpot C2 SuperWord emits AVX2/AVX-512 SIMD without horizontal float reductions,
     * then scales and adds the block result into {@code out[0..outDim-1]}.
     */
    private static void matmulQ8F32(
            float[] out, float[] x, byte[] qsT, float[] scT, int outDim, int inDim, float[] acc) {
        int blocksPerRow = inDim / Q8_0_BLOCK_SIZE;
        Arrays.fill(out, 0, outDim, 0f);
        int qIdx = 0;
        int sIdx = 0;
        for (int b = 0; b < blocksPerRow; b++) {
            int xOff = b * Q8_0_BLOCK_SIZE;
            float x0 = x[xOff], x1 = x[xOff + 1], x2 = x[xOff + 2], x3 = x[xOff + 3];
            int q0 = qIdx, q1 = q0 + outDim, q2 = q1 + outDim, q3 = q2 + outDim;
            qIdx += 4 * outDim;
            for (int k = 0; k < outDim; k++) {
                acc[k] = qsT[q0 + k] * x0 + qsT[q1 + k] * x1 + qsT[q2 + k] * x2 + qsT[q3 + k] * x3;
            }
            for (int j = 4; j < Q8_0_BLOCK_SIZE; j += 4) {
                x0 = x[xOff + j];
                x1 = x[xOff + j + 1];
                x2 = x[xOff + j + 2];
                x3 = x[xOff + j + 3];
                q0 = qIdx;
                q1 = q0 + outDim;
                q2 = q1 + outDim;
                q3 = q2 + outDim;
                qIdx += 4 * outDim;
                for (int k = 0; k < outDim; k++) {
                    acc[k] += qsT[q0 + k] * x0 + qsT[q1 + k] * x1 + qsT[q2 + k] * x2 + qsT[q3 + k] * x3;
                }
            }
            for (int k = 0; k < outDim; k++) {
                out[k] += acc[k] * scT[sIdx + k];
            }
            sIdx += outDim;
        }
    }

    /**
     * Batched Q8_0 x F32 GEMM: reuses each unpacked Q8_0 weight block and scale vector across up to
     * 4 tokens while preserving bit-exact equivalence with {@link #matmulQ8F32}.
     */
    private static void matmulBatchQ8F32(
            float[][] outRows,
            float[][] xRows,
            byte[] qsT,
            float[] scT,
            int outDim,
            int inDim,
            int count,
            float[][] accBatch) {
        int blocksPerRow = inDim / Q8_0_BLOCK_SIZE;
        float[] acc0 = accBatch[0];
        float[] acc1 = accBatch[1];
        float[] acc2 = accBatch[2];
        float[] acc3 = accBatch[3];
        int t = 0;
        for (; t + 3 < count; t += 4) {
            float[] xr0 = xRows[t], xr1 = xRows[t + 1], xr2 = xRows[t + 2], xr3 = xRows[t + 3];
            float[] o0 = outRows[t], o1 = outRows[t + 1], o2 = outRows[t + 2], o3 = outRows[t + 3];
            Arrays.fill(o0, 0, outDim, 0f);
            Arrays.fill(o1, 0, outDim, 0f);
            Arrays.fill(o2, 0, outDim, 0f);
            Arrays.fill(o3, 0, outDim, 0f);
            int qIdx = 0;
            int sIdx = 0;
            for (int b = 0; b < blocksPerRow; b++) {
                int xOff = b * Q8_0_BLOCK_SIZE;
                float x00 = xr0[xOff], x01 = xr0[xOff + 1], x02 = xr0[xOff + 2], x03 = xr0[xOff + 3];
                float x10 = xr1[xOff], x11 = xr1[xOff + 1], x12 = xr1[xOff + 2], x13 = xr1[xOff + 3];
                float x20 = xr2[xOff], x21 = xr2[xOff + 1], x22 = xr2[xOff + 2], x23 = xr2[xOff + 3];
                float x30 = xr3[xOff], x31 = xr3[xOff + 1], x32 = xr3[xOff + 2], x33 = xr3[xOff + 3];
                int q0 = qIdx, q1 = q0 + outDim, q2 = q1 + outDim, q3 = q2 + outDim;
                qIdx += 4 * outDim;
                for (int k = 0; k < outDim; k++) {
                    float w0 = qsT[q0 + k], w1 = qsT[q1 + k], w2 = qsT[q2 + k], w3 = qsT[q3 + k];
                    acc0[k] = w0 * x00 + w1 * x01 + w2 * x02 + w3 * x03;
                    acc1[k] = w0 * x10 + w1 * x11 + w2 * x12 + w3 * x13;
                    acc2[k] = w0 * x20 + w1 * x21 + w2 * x22 + w3 * x23;
                    acc3[k] = w0 * x30 + w1 * x31 + w2 * x32 + w3 * x33;
                }
                for (int j = 4; j < Q8_0_BLOCK_SIZE; j += 4) {
                    int xj = xOff + j;
                    x00 = xr0[xj]; x01 = xr0[xj + 1]; x02 = xr0[xj + 2]; x03 = xr0[xj + 3];
                    x10 = xr1[xj]; x11 = xr1[xj + 1]; x12 = xr1[xj + 2]; x13 = xr1[xj + 3];
                    x20 = xr2[xj]; x21 = xr2[xj + 1]; x22 = xr2[xj + 2]; x23 = xr2[xj + 3];
                    x30 = xr3[xj]; x31 = xr3[xj + 1]; x32 = xr3[xj + 2]; x33 = xr3[xj + 3];
                    q0 = qIdx; q1 = q0 + outDim; q2 = q1 + outDim; q3 = q2 + outDim;
                    qIdx += 4 * outDim;
                    for (int k = 0; k < outDim; k++) {
                        float w0 = qsT[q0 + k], w1 = qsT[q1 + k], w2 = qsT[q2 + k], w3 = qsT[q3 + k];
                        acc0[k] += w0 * x00 + w1 * x01 + w2 * x02 + w3 * x03;
                        acc1[k] += w0 * x10 + w1 * x11 + w2 * x12 + w3 * x13;
                        acc2[k] += w0 * x20 + w1 * x21 + w2 * x22 + w3 * x23;
                        acc3[k] += w0 * x30 + w1 * x31 + w2 * x32 + w3 * x33;
                    }
                }
                for (int k = 0; k < outDim; k++) {
                    float sc = scT[sIdx + k];
                    o0[k] += acc0[k] * sc;
                    o1[k] += acc1[k] * sc;
                    o2[k] += acc2[k] * sc;
                    o3[k] += acc3[k] * sc;
                }
                sIdx += outDim;
            }
        }
        for (; t + 1 < count; t += 2) {
            float[] xr0 = xRows[t], xr1 = xRows[t + 1];
            float[] o0 = outRows[t], o1 = outRows[t + 1];
            Arrays.fill(o0, 0, outDim, 0f);
            Arrays.fill(o1, 0, outDim, 0f);
            int qIdx = 0;
            int sIdx = 0;
            for (int b = 0; b < blocksPerRow; b++) {
                int xOff = b * Q8_0_BLOCK_SIZE;
                float x00 = xr0[xOff], x01 = xr0[xOff + 1], x02 = xr0[xOff + 2], x03 = xr0[xOff + 3];
                float x10 = xr1[xOff], x11 = xr1[xOff + 1], x12 = xr1[xOff + 2], x13 = xr1[xOff + 3];
                int q0 = qIdx, q1 = q0 + outDim, q2 = q1 + outDim, q3 = q2 + outDim;
                qIdx += 4 * outDim;
                for (int k = 0; k < outDim; k++) {
                    float w0 = qsT[q0 + k], w1 = qsT[q1 + k], w2 = qsT[q2 + k], w3 = qsT[q3 + k];
                    acc0[k] = w0 * x00 + w1 * x01 + w2 * x02 + w3 * x03;
                    acc1[k] = w0 * x10 + w1 * x11 + w2 * x12 + w3 * x13;
                }
                for (int j = 4; j < Q8_0_BLOCK_SIZE; j += 4) {
                    int xj = xOff + j;
                    x00 = xr0[xj]; x01 = xr0[xj + 1]; x02 = xr0[xj + 2]; x03 = xr0[xj + 3];
                    x10 = xr1[xj]; x11 = xr1[xj + 1]; x12 = xr1[xj + 2]; x13 = xr1[xj + 3];
                    q0 = qIdx; q1 = q0 + outDim; q2 = q1 + outDim; q3 = q2 + outDim;
                    qIdx += 4 * outDim;
                    for (int k = 0; k < outDim; k++) {
                        float w0 = qsT[q0 + k], w1 = qsT[q1 + k], w2 = qsT[q2 + k], w3 = qsT[q3 + k];
                        acc0[k] += w0 * x00 + w1 * x01 + w2 * x02 + w3 * x03;
                        acc1[k] += w0 * x10 + w1 * x11 + w2 * x12 + w3 * x13;
                    }
                }
                for (int k = 0; k < outDim; k++) {
                    float sc = scT[sIdx + k];
                    o0[k] += acc0[k] * sc;
                    o1[k] += acc1[k] * sc;
                }
                sIdx += outDim;
            }
        }
        if (t < count) {
            matmulQ8F32(outRows[t], xRows[t], qsT, scT, outDim, inDim, acc0);
        }
    }
}
