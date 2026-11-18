package dev.beechat.loadtest;

import dev.beechat.loadtest.LoadtestCounters;
import dev.beechat.brain.BeeBrain;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Wraps the configured brain to (a) time inference and (b) optionally emit canned replies containing
 * a GO_TO_BLOCK action, which the bundled stub model never produces. Installed via the public
 * {@code BeeChatServer.setBrain} API; the mod's behaviour policy is untouched.
 */
public final class TimingBrain implements BeeBrain {
    private final BeeBrain delegate;
    private final double goProb;

    public TimingBrain(BeeBrain delegate, double goProb) {
        this.delegate = delegate;
        this.goProb = goProb;
    }

    @Override
    public String respond(String prompt) {
        long start = System.nanoTime();
        String reply = delegate.respond(prompt);
        LoadtestCounters.inference((System.nanoTime() - start) / 1_000_000);
        return reply;
    }

    @Override
    public String respond(String prompt, String prefill) {
        if (goProb > 0 && ThreadLocalRandom.current().nextDouble() < goProb) {
            LoadtestCounters.inference(0);
            return "[happy:high] Bzz! *visits the grass block*";
        }
        long start = System.nanoTime();
        String reply = delegate.respond(prompt, prefill);
        LoadtestCounters.inference((System.nanoTime() - start) / 1_000_000);
        return reply;
    }

    public static List<Long> inferenceMillis() {
        return LoadtestCounters.INFERENCE_MS;
    }
}
