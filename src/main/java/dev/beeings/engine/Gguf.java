package dev.beeings.engine;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal GGUF (v2/v3) streaming reader: parses metadata and streams F32/F16/Q8_0 tensors
 * directly into their final {@code float[]} or {@link WeightMatrix} buffers without buffering
 * the full file in heap.
 */
public final class Gguf {
    private static final int MAGIC = 0x46554747; // "GGUF" little-endian
    public static final int TYPE_F32 = 0;
    public static final int TYPE_F16 = 1;
    public static final int TYPE_Q8_0 = 8;
    private static final int Q8_0_BLOCK_SIZE = WeightMatrix.Q8_0_BLOCK_SIZE;
    private static final int Q8_0_BLOCK_BYTES = 2 + Q8_0_BLOCK_SIZE; // fp16 scale + 32 int8 quants
    private static final int STREAM_BUF_SIZE = 64 * 1024;

    public final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Map<String, TensorInfo> tensors = new LinkedHashMap<>();
    private final Map<String, float[]> tensorFloats = new HashMap<>();
    private final Map<String, WeightMatrix> tensorMatrices = new HashMap<>();

    public record TensorInfo(String name, long[] shape, int type, long offset) {
        public long elementCount() {
            long n = 1;
            for (long d : shape) n *= d;
            return n;
        }
    }

    private Gguf(InputStream in) throws IOException {
        StreamReader r = new StreamReader(in);
        parseAndStream(r);
    }

    public static Gguf read(InputStream in) throws IOException {
        InputStream buffered = (in instanceof BufferedInputStream || in instanceof ByteArrayInputStream)
                ? in : new BufferedInputStream(in, STREAM_BUF_SIZE);
        return new Gguf(buffered);
    }

    public static Gguf read(byte[] bytes) {
        try {
            return new Gguf(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            throw new IllegalArgumentException("truncated or invalid GGUF data", e);
        }
    }

    private void parseAndStream(StreamReader r) throws IOException {
        if (r.readIntLE() != MAGIC) throw new IllegalArgumentException("not a GGUF file");
        int version = r.readIntLE();
        if (version < 2 || version > 3) throw new IllegalArgumentException("unsupported GGUF version " + version);
        long tensorCount = r.readLongLE();
        long kvCount = r.readLongLE();
        for (long i = 0; i < kvCount; i++) {
            String key = r.readString();
            metadata.put(key, readValue(r, r.readIntLE()));
        }
        for (long i = 0; i < tensorCount; i++) {
            String name = r.readString();
            int nDims = r.readIntLE();
            long[] shape = new long[nDims];
            for (int d = 0; d < nDims; d++) shape[d] = r.readLongLE();
            int type = r.readIntLE();
            long offset = r.readLongLE();
            tensors.put(name, new TensorInfo(name, shape, type, offset));
        }
        long alignment = metadata.get("general.alignment") instanceof Number n ? n.longValue() : 32;
        long dataStart = (r.pos + alignment - 1) / alignment * alignment;

        if (tensors.isEmpty()) return;

        // Stream tensors in ascending file-offset order directly into their final arrays.
        List<TensorInfo> ordered = new ArrayList<>(tensors.values());
        ordered.sort(Comparator.comparingLong(TensorInfo::offset));

        byte[] chunk = new byte[STREAM_BUF_SIZE];
        ByteBuffer chunkView = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN);
        FloatBuffer floatView = chunkView.asFloatBuffer();

        TensorInfo prevInfo = null;
        float[] prevFloats = null;
        WeightMatrix prevMatrix = null;

        for (TensorInfo t : ordered) {
            long targetPos = dataStart + t.offset();
            if (prevInfo != null && t.offset() == prevInfo.offset()
                    && t.type() == prevInfo.type() && t.elementCount() == prevInfo.elementCount()) {
                if (prevFloats != null) tensorFloats.put(t.name(), prevFloats);
                if (prevMatrix != null) tensorMatrices.put(t.name(), prevMatrix);
                continue;
            }
            if (targetPos < r.pos) {
                throw new IllegalArgumentException("overlapping or out-of-order tensor " + t.name()
                        + " at offset " + t.offset() + " (stream at " + (r.pos - dataStart) + ")");
            }
            if (targetPos > r.pos) {
                r.skipExact(targetPos - r.pos);
            }
            int n = Math.toIntExact(t.elementCount());
            switch (t.type()) {
                case TYPE_F32 -> {
                    float[] out = new float[n];
                    int maxFloats = chunk.length / 4;
                    int filled = 0;
                    while (filled < n) {
                        int take = Math.min(maxFloats, n - filled);
                        r.readExact(chunk, 0, take * 4);
                        floatView.position(0);
                        floatView.get(out, filled, take);
                        filled += take;
                    }
                    tensorFloats.put(t.name(), out);
                    prevFloats = out;
                    prevMatrix = null;
                }
                case TYPE_F16 -> {
                    float[] out = new float[n];
                    int maxHalfs = chunk.length / 2;
                    int filled = 0;
                    while (filled < n) {
                        int take = Math.min(maxHalfs, n - filled);
                        r.readExact(chunk, 0, take * 2);
                        for (int i = 0; i < take; i++) {
                            out[filled + i] = Float.float16ToFloat(chunkView.getShort(i * 2));
                        }
                        filled += take;
                    }
                    tensorFloats.put(t.name(), out);
                    prevFloats = out;
                    prevMatrix = null;
                }
                case TYPE_Q8_0 -> {
                    if (t.shape().length < 1 || t.shape().length > 2) {
                        throw new IllegalArgumentException(
                                "Q8_0 tensor " + t.name() + " must be 1D or 2D, got " + Arrays.toString(t.shape()));
                    }
                    int cols = Math.toIntExact(t.shape()[0]);
                    int rows = t.shape().length == 2 ? Math.toIntExact(t.shape()[1]) : 1;
                    if (cols <= 0 || (cols % Q8_0_BLOCK_SIZE) != 0) {
                        throw new IllegalArgumentException(
                                "Q8_0 tensor " + t.name() + " inner dim " + cols + " is not divisible by " + Q8_0_BLOCK_SIZE);
                    }
                    int blocksPerRow = cols / Q8_0_BLOCK_SIZE;
                    int totalBlocks = rows * blocksPerRow;
                    byte[] q8T = new byte[n];
                    float[] scalesT = new float[totalBlocks];
                    int maxBlocks = chunk.length / Q8_0_BLOCK_BYTES;
                    int blockIdx = 0;
                    while (blockIdx < totalBlocks) {
                        int takeBlocks = Math.min(maxBlocks, totalBlocks - blockIdx);
                        r.readExact(chunk, 0, takeBlocks * Q8_0_BLOCK_BYTES);
                        int off = 0;
                        for (int i = 0; i < takeBlocks; i++) {
                            int gBlock = blockIdx + i;
                            int row = gBlock / blocksPerRow;
                            int colBlock = gBlock - row * blocksPerRow;
                            scalesT[colBlock * rows + row] = Float.float16ToFloat(chunkView.getShort(off));
                            int colBase = colBlock * Q8_0_BLOCK_SIZE;
                            int qSrc = off + 2;
                            for (int j = 0; j < Q8_0_BLOCK_SIZE; j++) {
                                q8T[(colBase + j) * rows + row] = chunk[qSrc + j];
                            }
                            off += Q8_0_BLOCK_BYTES;
                        }
                        blockIdx += takeBlocks;
                    }
                    WeightMatrix mat = WeightMatrix.ofQ8_0Transposed(q8T, scalesT, rows, cols);
                    tensorMatrices.put(t.name(), mat);
                    prevFloats = null;
                    prevMatrix = mat;
                }
                default -> throw new IllegalArgumentException(
                        "tensor " + t.name() + " has unsupported type " + t.type() + " (only F32/F16/Q8_0)");
            }
            prevInfo = t;
        }
    }

    private static Object readValue(StreamReader r, int type) throws IOException {
        return switch (type) {
            case 0 -> r.readByte() & 0xFF;
            case 1 -> (int) r.readByte();
            case 2 -> r.readShortLE() & 0xFFFF;
            case 3 -> (int) r.readShortLE();
            case 4 -> r.readIntLE() & 0xFFFFFFFFL;
            case 5 -> r.readIntLE();
            case 6 -> Float.intBitsToFloat(r.readIntLE());
            case 7 -> r.readByte() != 0;
            case 8 -> r.readString();
            case 9 -> {
                int elemType = r.readIntLE();
                long n = r.readLongLE();
                List<Object> list = new ArrayList<>(Math.toIntExact(n));
                for (long i = 0; i < n; i++) list.add(readValue(r, elemType));
                yield list;
            }
            case 10, 11 -> r.readLongLE();
            case 12 -> Double.longBitsToDouble(r.readLongLE());
            default -> throw new IllegalArgumentException("unknown GGUF value type " + type);
        };
    }

    private static final class StreamReader {
        private final InputStream in;
        private final byte[] tmp = new byte[8];
        long pos;

        StreamReader(InputStream in) {
            this.in = in;
        }

        void readExact(byte[] dst, int off, int len) throws IOException {
            int n = in.readNBytes(dst, off, len);
            if (n != len) throw new EOFException("unexpected EOF in GGUF stream at byte " + (pos + n));
            pos += len;
        }

        void skipExact(long n) throws IOException {
            in.skipNBytes(n);
            pos += n;
        }

        byte readByte() throws IOException {
            int b = in.read();
            if (b < 0) throw new EOFException("unexpected EOF in GGUF stream at byte " + pos);
            pos++;
            return (byte) b;
        }

        short readShortLE() throws IOException {
            readExact(tmp, 0, 2);
            return (short) ((tmp[0] & 0xFF) | ((tmp[1] & 0xFF) << 8));
        }

        int readIntLE() throws IOException {
            readExact(tmp, 0, 4);
            return (tmp[0] & 0xFF)
                    | ((tmp[1] & 0xFF) << 8)
                    | ((tmp[2] & 0xFF) << 16)
                    | ((tmp[3] & 0xFF) << 24);
        }

        long readLongLE() throws IOException {
            readExact(tmp, 0, 8);
            return (tmp[0] & 0xFFL)
                    | ((tmp[1] & 0xFFL) << 8)
                    | ((tmp[2] & 0xFFL) << 16)
                    | ((tmp[3] & 0xFFL) << 24)
                    | ((tmp[4] & 0xFFL) << 32)
                    | ((tmp[5] & 0xFFL) << 40)
                    | ((tmp[6] & 0xFFL) << 48)
                    | ((tmp[7] & 0xFFL) << 56);
        }

        String readString() throws IOException {
            int len = Math.toIntExact(readLongLE());
            byte[] b = new byte[len];
            readExact(b, 0, len);
            return new String(b, StandardCharsets.UTF_8);
        }
    }

    public boolean hasTensor(String name) {
        return tensors.containsKey(name);
    }

    public TensorInfo tensorInfo(String name) {
        TensorInfo t = tensors.get(name);
        if (t == null) throw new IllegalArgumentException("missing tensor " + name);
        return t;
    }

    /** Returns the tensor's elements in ggml order (dimension 0 contiguous), dequantizing Q8_0 if needed. */
    public float[] floats(String name) {
        float[] out = tensorFloats.get(name);
        if (out != null) return out;
        WeightMatrix mat = tensorMatrices.get(name);
        if (mat != null) return mat.toFloats();
        throw new IllegalArgumentException("missing tensor " + name);
    }

    /** Removes and returns a tensor's float array so peak heap stays ~1x during model construction. */
    float[] takeFloats(String name) {
        float[] out = tensorFloats.remove(name);
        if (out != null) return out;
        WeightMatrix mat = tensorMatrices.remove(name);
        if (mat != null) return mat.toFloats();
        throw new IllegalArgumentException("missing tensor " + name);
    }

    /** Returns a 2D tensor as a {@link WeightMatrix} ({@code cols = shape[0]}, {@code rows = shape[1]}). */
    public WeightMatrix matrix(String name) {
        TensorInfo t = tensorInfo(name);
        if (t.shape().length != 2) {
            throw new IllegalArgumentException(
                    "tensor " + name + " must be 2D, got " + Arrays.toString(t.shape()));
        }
        int cols = Math.toIntExact(t.shape()[0]);
        int rows = Math.toIntExact(t.shape()[1]);
        WeightMatrix mat = tensorMatrices.get(name);
        if (mat != null) return mat;
        float[] data = tensorFloats.get(name);
        if (data == null) throw new IllegalArgumentException("missing tensor " + name);
        return WeightMatrix.ofF32(data, rows, cols);
    }

    /** Removes and returns a 2D tensor as a {@link WeightMatrix} so peak heap stays ~1x during model load. */
    WeightMatrix takeMatrix(String name) {
        TensorInfo t = tensorInfo(name);
        if (t.shape().length != 2) {
            throw new IllegalArgumentException(
                    "tensor " + name + " must be 2D, got " + Arrays.toString(t.shape()));
        }
        int cols = Math.toIntExact(t.shape()[0]);
        int rows = Math.toIntExact(t.shape()[1]);
        WeightMatrix mat = tensorMatrices.remove(name);
        if (mat != null) return mat;
        float[] data = tensorFloats.remove(name);
        if (data == null) throw new IllegalArgumentException("missing tensor " + name);
        return WeightMatrix.ofF32(data, rows, cols);
    }

    public int getInt(String key, int fallback) {
        return metadata.get(key) instanceof Number n ? n.intValue() : fallback;
    }

    public float getFloat(String key, float fallback) {
        return metadata.get(key) instanceof Number n ? n.floatValue() : fallback;
    }

    public boolean getBool(String key, boolean fallback) {
        return metadata.get(key) instanceof Boolean b ? b : fallback;
    }

    public String getString(String key) {
        Object v = metadata.get(key);
        return v instanceof String s ? s : null;
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> getList(String key) {
        Object v = metadata.get(key);
        if (!(v instanceof List<?> l)) throw new IllegalArgumentException("missing metadata " + key);
        return (List<T>) l;
    }

    @Override
    public String toString() {
        return "Gguf" + metadata.keySet() + " tensors=" + Arrays.toString(tensors.keySet().toArray());
    }
}
