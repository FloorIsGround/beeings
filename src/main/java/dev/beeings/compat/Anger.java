package dev.beeings.compat;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.bee.Bee;

import java.util.UUID;

/** Vanilla's persistent-anger API, which changed shape in 1.21.11 (end time and entity reference). */
public final class Anger {
    private Anger() {
    }

    /** Makes the bee angry at {@code actor} for {@code ticks}. */
    public static void angerAt(Bee bee, LivingEntity actor, int ticks) {
        //? if >=1.21.11 {
        bee.setPersistentAngerTarget(net.minecraft.world.entity.EntityReference.of(actor));
        bee.setTimeToRemainAngry(ticks);
        //?} else {
        /*bee.setPersistentAngerTarget(actor.getUUID());
        bee.setRemainingPersistentAngerTime(ticks);
        *///?}
    }

    /** Who the bee is persistently angry at, or null. */
    public static UUID target(Bee bee) {
        //? if >=1.21.11 {
        var target = bee.getPersistentAngerTarget();
        return target == null ? null : target.getUUID();
        //?} else
        //return bee.getPersistentAngerTarget();
    }
}
