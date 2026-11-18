package dev.beeings.engine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    private static final int MAX_SEQ = 256;

    private final LlamaModel model;
    private final BeeTokenizer tokenizer;
    private final int userToken, beeToken;
    private final String name;
    private final ThreadLocal<LlamaModel.State> states;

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

    private String generate(List<Integer> prompt, Sampling sampling, Random rng) {
        int keep = Math.max(1, MAX_SEQ - sampling.maxTokens() - 1);
        if (prompt.size() > keep) { // keep the tail so <|bee|> stays last
            List<Integer> tail = new ArrayList<>(prompt.subList(prompt.size() - keep + 1, prompt.size()));
            tail.add(0, tokenizer.bos);
            prompt = tail;
        }
        LlamaModel.State s = states.get();
        int pos = 0;
        for (int t : prompt) model.forward(s, t, pos++);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < sampling.maxTokens() && pos < MAX_SEQ; i++) {
            int next = sample(s.logits, sampling, rng);
            if (next == tokenizer.eos) break;
            tokenizer.decodeInto(next, out);
            model.forward(s, next, pos++);
        }
        String text = out.toString(StandardCharsets.UTF_8);
        return text.isBlank() ? "" : text.stripTrailing();
    }

    private static int sample(float[] logits, Sampling sp, Random rng) {
        int n = logits.length;
        if (sp.temperature() <= 0f) {
            int best = 0;
            for (int i = 1; i < n; i++) if (logits[i] > logits[best]) best = i;
            return best;
        }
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
