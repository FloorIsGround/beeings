package dev.beechat.engine;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * SentencePiece-style (GGUF "llama") tokenizer, mirroring llama.cpp's SPM algorithm:
 * greedy highest-score bigram merges, then re-segmentation with byte fallback.
 */
public final class BeeTokenizer {
    private static final int TYPE_CONTROL = 3;
    private static final int TYPE_BYTE = 6;
    private static final String SPACE = "▁";

    private final String[] pieces;
    private final float[] scores;
    private final int[] types;
    private final Map<String, Integer> idOf = new HashMap<>();
    private final int[] byteToken = new int[256];
    private final boolean addSpacePrefix;
    public final int bos, eos;

    BeeTokenizer(Gguf g) {
        List<String> toks = g.getList("tokenizer.ggml.tokens");
        List<Number> sc = g.getList("tokenizer.ggml.scores");
        List<Number> ty = g.getList("tokenizer.ggml.token_type");
        int n = toks.size();
        pieces = toks.toArray(new String[0]);
        scores = new float[n];
        types = new int[n];
        java.util.Arrays.fill(byteToken, -1);
        for (int i = 0; i < n; i++) {
            scores[i] = sc.get(i).floatValue();
            types[i] = ty.get(i).intValue();
            idOf.putIfAbsent(pieces[i], i);
            if (types[i] == TYPE_BYTE && pieces[i].length() == 6 && pieces[i].startsWith("<0x")) {
                byteToken[Integer.parseInt(pieces[i].substring(3, 5), 16)] = i;
            }
        }
        bos = g.getInt("tokenizer.ggml.bos_token_id", 1);
        eos = g.getInt("tokenizer.ggml.eos_token_id", 2);
        addSpacePrefix = g.getBool("tokenizer.ggml.add_space_prefix", true);
    }

    public int vocabSize() {
        return pieces.length;
    }

    /** Looks up a token by its exact piece text (e.g. "<|bee|>"); returns -1 when absent. */
    public int tokenId(String piece) {
        return idOf.getOrDefault(piece, -1);
    }

    private static final class Sym {
        int prev, next, start, len; // offsets into the code-point string
    }

    private record Bigram(int left, int right, float score, int size) {}

    /** Encodes plain text. Special tokens in {@code text} are NOT recognised (safe for untrusted text). */
    public List<Integer> encode(String text) {
        List<Integer> out = new ArrayList<>();
        if (text.isEmpty()) return out;
        String s = (addSpacePrefix ? " " + text : text).replace(" ", SPACE);
        int[] cps = s.codePoints().toArray();
        int n = cps.length;
        Sym[] syms = new Sym[n];
        for (int i = 0; i < n; i++) {
            Sym y = new Sym();
            y.start = i;
            y.len = 1;
            y.prev = i - 1;
            y.next = i + 1 < n ? i + 1 : -1;
            syms[i] = y;
        }
        // llama.cpp ordering: highest score first, ties -> leftmost
        PriorityQueue<Bigram> queue = new PriorityQueue<>((a, b) -> {
            int c = Float.compare(b.score, a.score);
            return c != 0 ? c : Integer.compare(a.left, b.left);
        });
        Map<String, int[]> revMerge = new HashMap<>();
        for (int i = 1; i < n; i++) tryAddBigram(cps, syms, i - 1, i, queue, revMerge);
        while (!queue.isEmpty()) {
            Bigram bg = queue.poll();
            Sym l = syms[bg.left], r = syms[bg.right];
            if (l.len == 0 || r.len == 0 || l.len + r.len != bg.size) continue;
            l.len += r.len;
            r.len = 0;
            l.next = r.next;
            if (r.next >= 0) syms[r.next].prev = bg.left;
            tryAddBigram(cps, syms, l.prev, bg.left, queue, revMerge);
            tryAddBigram(cps, syms, bg.left, l.next, queue, revMerge);
        }
        for (int i = 0; i != -1; i = syms[i].next) {
            Sym y = syms[i];
            resegment(new String(cps, y.start, y.len), revMerge, out);
        }
        return out;
    }

    private void tryAddBigram(int[] cps, Sym[] syms, int left, int right, PriorityQueue<Bigram> q,
                              Map<String, int[]> revMerge) {
        if (left < 0 || right < 0) return;
        Sym l = syms[left], r = syms[right];
        String text = new String(cps, l.start, l.len + r.len);
        Integer id = idOf.get(text);
        if (id == null) return;
        q.add(new Bigram(left, right, scores[id], l.len + r.len));
        revMerge.put(text, new int[] {l.start, l.len, r.start, r.len});
    }

    private void resegment(String text, Map<String, int[]> revMerge, List<Integer> out) {
        Integer id = idOf.get(text);
        if (id != null) {
            out.add(id);
            return;
        }
        int[] m = revMerge.get(text);
        if (m == null) {
            for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
                int t = byteToken[b & 0xFF];
                out.add(t >= 0 ? t : 0);
            }
            return;
        }
        int[] cps = text.codePoints().toArray();
        int base = m[0];
        resegment(new String(cps, 0, m[1]), revMerge, out);
        resegment(new String(cps, m[2] - base, m[3]), revMerge, out);
    }

    /** Appends the bytes of one token's text; control tokens produce nothing. */
    public void decodeInto(int token, ByteArrayOutputStream sink) {
        if (token < 0 || token >= pieces.length) return;
        int type = types[token];
        if (type == TYPE_CONTROL) return;
        String p = pieces[token];
        if (type == TYPE_BYTE) {
            sink.write(Integer.parseInt(p.substring(3, 5), 16));
            return;
        }
        sink.writeBytes(p.replace(SPACE, " ").getBytes(StandardCharsets.UTF_8));
    }

    public String decode(List<Integer> tokens) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int t : tokens) decodeInto(t, bytes);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    public String piece(int token) {
        return pieces[token];
    }
}
