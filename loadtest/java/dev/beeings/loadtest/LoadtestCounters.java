package dev.beeings.loadtest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.entity.animal.bee.Bee;

/**
 * Read-only measurement counters, incremented exclusively by the loadtest mixins in this source set.
 * The mod's own source never reads or writes these; nothing here changes mod behaviour.
 */
public final class LoadtestCounters {
    private LoadtestCounters() {
    }

    public static final AtomicLong OBSERVATIONS = new AtomicLong();   // BeeReactions.observe() invocations
    public static final AtomicLong BROADCASTS = new AtomicLong();     // damage/block events fanned out (BeeReactions.nearby)
    public static final AtomicLong CREATURE_NEAR = new AtomicLong();  // arrival-consumption attempts (nextArrival)
    public static final AtomicLong SUBMITTED = new AtomicLong();      // inference jobs started
    public static final AtomicLong FINISHED = new AtomicLong();       // jobs completed back on the server thread
    public static final AtomicLong BUBBLES = new AtomicLong();        // bubble payloads constructed
    public static final AtomicLong DIRECTIVES = new AtomicLong();     // AI directives applied (BeeDirectiveGoal.apply)


    /** Unbounded for a load window (bounded in practice by job throughput). */
    public static final List<Long> SUBMIT_TO_FINISH_MS = new ArrayList<>(4096);
    public static final List<Long> INFERENCE_MS = new ArrayList<>(4096);

    // In-flight detection state, bound and read on the server thread only.
    private static Map<Bee, Object> states;

    /** Binds the reactions state map for tick-side in-flight detection. Server thread only. */
    public static void bindStates(Map<Bee, Object> statesMap) {
        states = statesMap;
    }

    public static void observe() {
        OBSERVATIONS.incrementAndGet();
    }

    public static void broadcast() {
        BROADCASTS.incrementAndGet();
    }

    public static void creatureNear() {
        CREATURE_NEAR.incrementAndGet();
    }

    public static void bubble() {
        BUBBLES.incrementAndGet();
    }

    public static void directive() {
        DIRECTIVES.incrementAndGet();
    }

    public static void inference(long ms) {
        synchronized (INFERENCE_MS) {
            INFERENCE_MS.add(ms);
        }
    }

    /** submit() wall-clock times in submission order; the single worker finishes jobs in the same order. */
    private static final java.util.ArrayDeque<Long> SUBMIT_QUEUE = new java.util.ArrayDeque<>();

    /** BeeReactions.submit HEAD (server thread). */
    public static void submitted() {
        SUBMITTED.incrementAndGet();
        SUBMIT_QUEUE.addLast(System.nanoTime());
    }

    /** BeeReactions.finish HEAD (server thread). */
    public static void finished() {
        FINISHED.incrementAndGet();
        Long start = SUBMIT_QUEUE.pollFirst();
        if (start != null) {
            synchronized (SUBMIT_TO_FINISH_MS) {
                SUBMIT_TO_FINISH_MS.add((System.nanoTime() - start) / 1_000_000);
            }
        }
    }

    public static void resetWindow() {
        OBSERVATIONS.set(0);
        BROADCASTS.set(0);
        CREATURE_NEAR.set(0);
        SUBMITTED.set(0);
        FINISHED.set(0);
        BUBBLES.set(0);
        DIRECTIVES.set(0);
        SUBMIT_QUEUE.clear();
        synchronized (SUBMIT_TO_FINISH_MS) {
            SUBMIT_TO_FINISH_MS.clear();
        }
        synchronized (INFERENCE_MS) {
            INFERENCE_MS.clear();
        }
    }

    /** Binds the reactions state map through the loadtest accessor. Server thread only. */
    public static void bindToRunningServer(Object reactions) {
        // The accessor interface is applied to the BeeReactions class at runtime.
        Map<Bee, Object> statesMap = ((dev.beeings.loadtestmixin.LoadtestBeeReactionsAccessor) reactions)
                .beeings$loadtest$states();
        bindStates(statesMap);
    }

    public static void unbind() {
        states = null;
    }
}
