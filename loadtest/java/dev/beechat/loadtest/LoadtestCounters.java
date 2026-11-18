package dev.beechat.loadtest;

import net.minecraft.entity.passive.BeeEntity;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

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

    /** submit() wall-clock per bee, so the tick after finish() can measure submit-to-finish latency. */
    private static final Map<UUID, Long> SUBMIT_NANOS = new ConcurrentHashMap<>();

    /** Unbounded for a load window (bounded in practice by job throughput). */
    public static final List<Long> SUBMIT_TO_FINISH_MS = new ArrayList<>(4096);
    public static final List<Long> INFERENCE_MS = new ArrayList<>(4096);

    // In-flight detection state, bound and read on the server thread only.
    private static Map<BeeEntity, Object> states;
    private static Field inFlightField;
    private static final Map<UUID, Boolean> LAST_IN_FLIGHT = new HashMap<>();

    /** Binds the reactions state map for tick-side in-flight detection. Server thread only. */
    public static void bindStates(Map<BeeEntity, Object> statesMap) {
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

    /** Called at the RETURN of BeeChatServer.tick: mirrors State.inFlight transitions. */
    public static void onBeeTick(BeeEntity bee) {
        Map<BeeEntity, Object> statesMap = states;
        if (statesMap == null) return;
        boolean inFlight = false;
        Object state = statesMap.get(bee);
        if (state != null) {
            try {
                if (inFlightField == null) {
                    inFlightField = state.getClass().getDeclaredField("inFlight");
                    inFlightField.setAccessible(true);
                }
                inFlight = inFlightField.getBoolean(state);
            } catch (ReflectiveOperationException e) {
                return;
            }
        }
        UUID id = bee.getUuid();
        Boolean was = LAST_IN_FLIGHT.put(id, inFlight);
        if (was != null && was != inFlight) {
            if (inFlight) {
                SUBMITTED.incrementAndGet();
                SUBMIT_NANOS.put(id, System.nanoTime());
            } else {
                FINISHED.incrementAndGet();
                Long start = SUBMIT_NANOS.remove(id);
                if (start != null) {
                    long ms = (System.nanoTime() - start) / 1_000_000;
                    synchronized (SUBMIT_TO_FINISH_MS) {
                        SUBMIT_TO_FINISH_MS.add(ms);
                    }
                }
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
        SUBMIT_NANOS.clear();
        LAST_IN_FLIGHT.clear();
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
        Map<BeeEntity, Object> statesMap = ((dev.beechat.loadtestmixin.LoadtestBeeReactionsAccessor) reactions)
                .beechat$loadtest$states();
        bindStates(statesMap);
    }

    public static void unbind() {
        states = null;
    }
}
