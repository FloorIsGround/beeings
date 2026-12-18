package dev.beeings.brain;

import dev.beeings.engine.BeeEngine;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.ref.SoftReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/** BeeBrain backed by a bundled BeeLLM mood model running in-process (pure Java, no network). */
public final class LlmBrain implements BeeBrain {
    /** Short replies: bubbles show ~60 characters anyway, and angry bees otherwise buzz to the token limit. */
    private static final BeeEngine.Sampling SAMPLING = new BeeEngine.Sampling(0.8f, 40, 0.95f, 32);

    /**
     * Shared cache of loaded immutable {@link BeeEngine} instances keyed by model resource path.
     * Lets singleplayer client+server and world switches share one loaded model in heap while
     * allowing GC to reclaim unreferenced models under memory pressure.
     */
    private static final ConcurrentHashMap<String, SoftReference<BeeEngine>> ENGINE_CACHE = new ConcurrentHashMap<>();

    private final String resource;
    private volatile BeeEngine engine;

    /** @param model a bundled model file name, e.g. "BeeLLM-2.0-12M-Mood" */
    public LlmBrain(String model) {
        this.resource = "/beeings/models/" + model + ".gguf";
    }

    /** Loads (or reuses a cached) model now; it is otherwise loaded lazily on the first prompt. */
    public BeeEngine engine() {
        BeeEngine e = engine;
        if (e != null) return e;
        synchronized (this) {
            e = engine;
            if (e != null) return e;
            e = getOrLoad(resource);
            engine = e;
            return e;
        }
    }

    private static BeeEngine getOrLoad(String resource) {
        SoftReference<BeeEngine> ref = ENGINE_CACHE.get(resource);
        BeeEngine existing = ref != null ? ref.get() : null;
        if (existing != null) return existing;
        BeeEngine[] holder = new BeeEngine[1];
        ENGINE_CACHE.compute(resource, (key, curRef) -> {
            BeeEngine cur = curRef != null ? curRef.get() : null;
            if (cur != null) {
                holder[0] = cur;
                return curRef;
            }
            BeeEngine loaded = loadFromResource(key);
            holder[0] = loaded;
            return new SoftReference<>(loaded);
        });
        return holder[0];
    }

    private static BeeEngine loadFromResource(String resource) {
        try (InputStream in = LlmBrain.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("bundled model not found: " + resource);
            return BeeEngine.load(in);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Override
    public String respond(String prompt) {
        return engine().reply(prompt, SAMPLING, ThreadLocalRandom.current());
    }

    @Override
    public String respond(String prompt, String prefill) {
        if (prefill == null) return respond(prompt);
        return engine().reply(prompt, prefill, SAMPLING, ThreadLocalRandom.current());
    }
}
