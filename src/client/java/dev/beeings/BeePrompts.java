package dev.beeings;

import net.minecraft.block.CampfireBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

final class BeePrompts {
    // Earlier entries win when multiple triggers apply.
    private enum Trigger {
        HURT("*swats at you*"),
        ANGRY("*you anger the hive*"),
        FLOWER("*holds out a %s*"),
        RAIN("*it starts to rain*"),
        NIGHT("*the sun goes down*"),
        NECTAR("*you are full of pollen*"),
        SMOKE("*you smell campfire smoke near the hive*"),
        HIVE("*you buzz past the hive*"),
        IDLE("*buzzes around*");

        final String prompt;

        Trigger(String prompt) {
            this.prompt = prompt;
        }
    }

    private static final long EVENT_LIFETIME = TimeUnit.SECONDS.toNanos(3);

    private BeePrompts() {
    }

    static final class Observations {
        private int hurtTime;
        private boolean angry;
        private boolean raining;
        private boolean night;
        private Trigger pending;
        private long pendingSince;

        void update(BeeEntity bee, ClientWorld world, long now) {
            boolean beeAngry = bee.hasAngerTime();
            boolean beeInRain = world.hasRain(bee.getBlockPos());
            long dayTime = Math.floorMod(world.getTimeOfDay(), 24000L);
            boolean beeAtNight = !world.getDimension().hasFixedTime() && dayTime >= 13000 && dayTime < 23000;

            if (pending != null && now - pendingSince >= EVENT_LIFETIME) {
                pending = null;
            }
            if (bee.hurtTime > hurtTime) {
                remember(Trigger.HURT, now);
            } else if (beeAngry && !angry) {
                remember(Trigger.ANGRY, now);
            } else if (beeInRain && !raining) {
                remember(Trigger.RAIN, now);
            } else if (beeAtNight && !night) {
                remember(Trigger.NIGHT, now);
            }
            hurtTime = bee.hurtTime;
            angry = beeAngry;
            raining = beeInRain;
            night = beeAtNight;
        }

        private void remember(Trigger trigger, long now) {
            if (pending == null || trigger.ordinal() <= pending.ordinal()) {
                pending = trigger;
                pendingSince = now;
            }
        }

        /**
         * @param allowCalm    whether a non-urgent reaction may start now (the player's bubble cap has room)
         * @param allowAmbient whether an unprompted remark may start now (the bee's ambient cooldown has passed
         *                     and it isn't angry); pending ambient triggers are kept, not consumed, when false
         */
        String choose(BeeEntity bee, ClientPlayerEntity player, ClientWorld world, boolean allowCalm, boolean allowAmbient) {
            if (pending == Trigger.HURT || pending == Trigger.ANGRY) {
                return takePending();
            }
            if (!allowCalm) {
                return null;
            }

            if (bee.squaredDistanceTo(player) <= 25) {
                ItemStack flower = player.getMainHandStack();
                if (!flower.isIn(ItemTags.FLOWERS)) {
                    flower = player.getOffHandStack();
                }
                if (flower.isIn(ItemTags.FLOWERS)) {
                    return Trigger.FLOWER.prompt.formatted(flower.getItem().getName().getString());
                }
            }

            if (!allowAmbient) {
                return null;
            }
            if (pending != null) {
                return takePending();
            }
            if (bee.hasNectar()) {
                return Trigger.NECTAR.prompt;
            }
            if (bee.age % 20 != 0) {
                return null;
            }
            for (BlockPos pos : BlockPos.iterateOutwards(bee.getBlockPos(), 4, 3, 4)) {
                if (world.getBlockState(pos).isIn(BlockTags.BEEHIVES)) {
                    return CampfireBlock.isLitCampfireInRange(world, pos) ? Trigger.SMOKE.prompt : Trigger.HIVE.prompt;
                }
            }
            return ThreadLocalRandom.current().nextInt(20) == 0 ? Trigger.IDLE.prompt : null;
        }

        private String takePending() {
            String prompt = pending.prompt;
            pending = null;
            return prompt;
        }
    }
}
