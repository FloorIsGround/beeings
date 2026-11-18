package dev.beeings.engine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal GGUF (v2/v3) reader: metadata plus F32/F16 tensors, everything loaded into heap arrays. */
public final class Gguf {
    private static final int MAGIC = 0x46554747; // "GGUF" little-endian
    private static final int TYPE_F32 = 0;
    private static final int TYPE_F16 = 1;

    public final Map<String, Object> metadata = new LinkedHashMap<>();
    private final Map<String, TensorInfo> tensors = new LinkedHashMap<>();
    private final ByteBuffer buf;
    private long dataStart;

    public record TensorInfo(String name, long[] shape, int type, long offset) {
        public long elementCount() {
            long n = 1;
            for (long d : shape) n *= d;
            return n;
        }
    }

    private Gguf(byte[] bytes) {
        this.buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        parse();
    }

    public static Gguf read(InputStream in) throws IOException {
        return new Gguf(in.readAllBytes());
    }

    public static Gguf read(byte[] bytes) {
        return new Gguf(bytes);
    }

    private void parse() {
        if (buf.getInt() != MAGIC) throw new IllegalArgumentException("not a GGUF file");
        int version = buf.getInt();
        if (version < 2 || version > 3) throw new IllegalArgumentException("unsupported GGUF version " + version);
        long tensorCount = buf.getLong();
        long kvCount = buf.getLong();
        for (long i = 0; i < kvCount; i++) {
            String key = readString();
            metadata.put(key, readValue(buf.getInt()));
        }
        for (long i = 0; i < tensorCount; i++) {
            String name = readString();
            int nDims = buf.getInt();
            long[] shape = new long[nDims];
            for (int d = 0; d < nDims; d++) shape[d] = buf.getLong();
            int type = buf.getInt();
            long offset = buf.getLong();
            tensors.put(name, new TensorInfo(name, shape, type, offset));
        }
        long alignment = metadata.get("general.alignment") instanceof Number n ? n.longValue() : 32;
        long pos = buf.position();
        dataStart = (pos + alignment - 1) / alignment * alignment;
    }

    private String readString() {
        long len = buf.getLong();
        byte[] b = new byte[Math.toIntExact(len)];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private Object readValue(int type) {
        return switch (type) {
            case 0 -> (int) (buf.get() & 0xFF);
            case 1 -> (int) buf.get();
            case 2 -> buf.getShort() & 0xFFFF;
            case 3 -> (int) buf.getShort();
            case 4 -> buf.getInt() & 0xFFFFFFFFL;
            case 5 -> buf.getInt();
            case 6 -> buf.getFloat();
            case 7 -> buf.get() != 0;
            case 8 -> readString();
            case 9 -> {
                int elemType = buf.getInt();
                long n = buf.getLong();
                List<Object> list = new ArrayList<>(Math.toIntExact(n));
                for (long i = 0; i < n; i++) list.add(readValue(elemType));
                yield list;
            }
            case 10, 11 -> buf.getLong();
            case 12 -> buf.getDouble();
            default -> throw new IllegalArgumentException("unknown GGUF value type " + type);
        };
    }

    public boolean hasTensor(String name) {
        return tensors.containsKey(name);
    }

    public TensorInfo tensorInfo(String name) {
        TensorInfo t = tensors.get(name);
        if (t == null) throw new IllegalArgumentException("missing tensor " + name);
        return t;
    }

    /** Returns the tensor's elements in ggml order (dimension 0 contiguous). */
    public float[] floats(String name) {
        TensorInfo t = tensorInfo(name);
        int n = Math.toIntExact(t.elementCount());
        float[] out = new float[n];
        int base = Math.toIntExact(dataStart + t.offset());
        switch (t.type()) {
            case TYPE_F32 -> buf.slice(base, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out);
            case TYPE_F16 -> {
                ByteBuffer s = buf.slice(base, n * 2).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < n; i++) out[i] = Float.float16ToFloat(s.getShort(i * 2));
            }
            default -> throw new IllegalArgumentException(
                    "tensor " + name + " has unsupported type " + t.type() + " (only F32/F16)");
        }
        return out;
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
