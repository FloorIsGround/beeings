package dev.beechat.loadtest;

import net.minecraft.entity.passive.BeeEntity;

import java.lang.reflect.Field;
import java.util.Map;

/**
 * Samples BeeChat's per-bee state (the private State objects inside BeeReactions) once per second.
 * Read-only reflection over the map exposed by the loadtest accessor mixin.
 */
public final class StateSampler {
    private Field pendingField;
    private Field inFlightField;
    private Field timeField;

    public static final class Snapshot {
        public int tracked;
        public int pending;
        public int pendingExpired;      // pending older than the 180-tick event lifetime
        public long pendingMaxAgeTicks;
        public int inFlight;
    }

    public Snapshot sample(Map<BeeEntity, Object> states, long nowTicks) throws ReflectiveOperationException {
        Snapshot snapshot = new Snapshot();
        for (Object state : states.values()) {
            snapshot.tracked++;
            if (pendingField == null) {
                Class<?> stateClass = state.getClass();
                pendingField = stateClass.getDeclaredField("pending");
                pendingField.setAccessible(true);
                inFlightField = stateClass.getDeclaredField("inFlight");
                inFlightField.setAccessible(true);
                timeField = pendingField.getType().getDeclaredField("time");
                timeField.setAccessible(true);
            }
            Object pending = pendingField.get(state);
            if ((boolean) inFlightField.get(state)) snapshot.inFlight++;
            if (pending != null) {
                snapshot.pending++;
                long age = nowTicks - timeField.getLong(pending);
                if (age > 180) snapshot.pendingExpired++;
                snapshot.pendingMaxAgeTicks = Math.max(snapshot.pendingMaxAgeTicks, age);
            }
        }
        return snapshot;
    }
}
