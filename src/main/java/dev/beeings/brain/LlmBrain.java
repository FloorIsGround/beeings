package dev.beeings.brain;

import dev.beeings.engine.BeeEngine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Random;

/** BeeBrain backed by a bundled BeeLLM mood model running in-process (pure Java, no network). */
public final class LlmBrain implements BeeBrain {
    /** Short replies: bubbles show ~60 characters anyway, and angry bees otherwise buzz to the token limit. */
    private static final BeeEngine.Sampling SAMPLING = new BeeEngine.Sampling(0.8f, 40, 0.95f, 32);

    private final String resource;
    private final Random rng = new Random();
    private volatile BeeEngine engine;

    /** @param model a bundled model file name, e.g. "BeeLLM-2.0-12M-Mood" */
    public LlmBrain(String model) {
        this.resource = "/assets/beeings/models/" + model + ".gguf";
    }

    /** Loads the model now (it is otherwise loaded lazily on the first prompt). */
    public BeeEngine engine() {
        BeeEngine e = engine;
        if (e == null) {
            synchronized (this) {
                e = engine;
                if (e == null) {
                    try (InputStream in = LlmBrain.class.getResourceAsStream(resource)) {
                        if (in == null) throw new IllegalStateException("bundled model not found: " + resource);
                        engine = e = BeeEngine.load(in);
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }
            }
        }
        return e;
    }

    @Override
    public String respond(String prompt) {
        BeeEngine e = engine();
        synchronized (rng) {
            return e.reply(prompt, SAMPLING, rng);
        }
    }

    @Override
    public String respond(String prompt, String prefill) {
        if (prefill == null) return respond(prompt);
        BeeEngine e = engine();
        synchronized (rng) {
            return e.reply(prompt, prefill, SAMPLING, rng);
        }
    }
}
