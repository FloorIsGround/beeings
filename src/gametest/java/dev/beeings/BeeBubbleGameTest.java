package dev.beeings;

import dev.beeings.brain.BeeBrain;
import dev.beeings.brain.LlmBrain;
import dev.beeings.network.BeePayloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.bee.Bee;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BeehiveBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

@SuppressWarnings("UnstableApiUsage")
public final class BeeBubbleGameTest implements FabricClientGameTest {
    private static final Vec3 BEE_START = new Vec3(0.5, -59.45, 4.5);
    private static final BlockPos FLOWER = new BlockPos(3, -60, 4);

    @Override
    public void runTest(ClientGameTestContext context) {
        // The test framework renders a frame per tick; with vsync on and an idle or locked screen the driver can hold
        // each frame for up to a second, so the suite crawled at ~1 tick/s. Test-only: never block on the display.
        context.runOnClient(client -> {
            client.options.enableVsync().set(false);
            client.options.framerateLimit().set(260);
            client.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED);
        });
        AtomicInteger localRequests = new AtomicInteger();
        BeeingsClient.setBrain(prompt -> {
            localRequests.incrementAndGet();
            return "[neutral:low] Local fallback";
        });
        try (var singleplayer = context.worldBuilder().create()) {
            var server = singleplayer.getServer();
            server.runCommand("time set noon");
            server.runCommand("weather clear");
            server.runCommand("difficulty normal");
            server.runCommand("gamemode survival @a");
            server.runCommand("tp @a 0.5 -60 -3.5 0 0");
            singleplayer.getClientWorld().waitForChunksRender();
            context.waitFor(client -> BeeingsClient.serverAuthoritative());

            hitByPlayer(context, server);
            lateReplyKeepsRevenge(context, server);
            angryBeeIgnoresFlowerJoy(context, server);
            flowerPlacement(context, server);
            zombieArrival(context, server);
            stingGuardrail(context, server, true);
            stingGuardrail(context, server, false);
            honeyHarvest(context, server, false);
            honeyHarvest(context, server, true);
            cosmeticSpin(context, server);
            beesMeet(context, server);
            realBrain(context, server);
            bubbleStyles(context, server);

            check(localRequests.get() == 0, "A negotiated Beeings connection invoked the local scheduler");
        }
    }

    private static void hitByPlayer(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> "[happy:high] Bzz!");
            return spawnBee(player(mc).level(), false).getUUID();
        });
        // Vanilla's revenge goal ignores hits at age 0 (its last-attacked marker starts at 0), so let the bee live first.
        for (int i = 0; i < 5; i++) context.waitTick();
        server.runOnServer(mc -> {
            Bee bee = bee(mc, id);
            player(mc).attack(bee);
            check(bee.getHealth() < bee.getMaxHealth(), "Player attack did not damage the bee");
        });
        awaitBubble(context, id, 0xFF8E80);
        // HARD event: the bubble is angry, but the anger itself stays vanilla's (revenge), never Beeings's.
        waitForServer(context, 40, () -> server.computeOnServer(mc -> {
            Bee bee = bee(mc, id);
            check(!goal(bee).ownsAnger(), "Beeings took over vanilla's revenge anger");
            return bee.getTarget() == player(mc) || bee.hasStung();
        }));
        // Vanilla anger lasts 20-39 s; Beeings's own directives end after 5 s. After 7 s it must still be vanilla's.
        for (int i = 0; i < 140; i++) {
            server.runOnServer(mc -> check(!goal(bee(mc, id)).ownsAnger(), "Beeings took over vanilla's revenge anger"));
            context.waitTick();
        }
        server.runOnServer(mc -> {
            Bee bee = bee(mc, id);
            check(bee.isAngry() || bee.hasStung(), "Vanilla revenge anger was cut short");
            bee.discard();
        });
        System.out.println("Beeings GameTest passed: player damage keeps vanilla revenge anger");
    }

    /** A model reply about a zombie that lands while vanilla revenge is active must not retarget or shorten it. */
    private static void lateReplyKeepsRevenge(ClientGameTestContext context, TestServerContext server) {
        UUID[] ids = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> "[neutral:low] bzz");
            ServerLevel world = player(mc).level();
            var zombie = EntityType.ZOMBIE.create(world, EntitySpawnReason.COMMAND);
            zombie.setNoAi(true);
            zombie.setPos(3.5, -60, 4.5);
            world.addFreshEntity(zombie);
            return new UUID[] {spawnBee(world, false).getUUID(), zombie.getUUID()};
        });
        for (int i = 0; i < 5; i++) context.waitTick();
        server.runOnServer(mc -> player(mc).attack(bee(mc, ids[0])));
        waitForServer(context, 40, () -> server.computeOnServer(mc -> bee(mc, ids[0]).getTarget() == player(mc)));
        server.runOnServer(mc -> {
            Bee bee = bee(mc, ids[0]);
            ServerLevel world = player(mc).level();
            var zombie = (net.minecraft.world.entity.LivingEntity) world.getEntity(ids[1]);
            var late = new dev.beeings.mind.BeeMind.Outcome(
                    new dev.beeings.brain.BeeReply("angry", true, "*stings the zombie*"),
                    dev.beeings.mind.BeeMind.Behaviour.ANGER_AT_ACTOR, null,
                    dev.beeings.mind.BeeMind.Behaviour.ANGER_AT_ACTOR, null, false);
            goal(bee).apply(world, zombie, 6, late);
            check(bee.getTarget() == player(mc), "A late zombie reply retargeted vanilla revenge");
            check(!goal(bee).ownsAnger(), "A late zombie reply took over vanilla revenge anger");
            zombie.discard();
            bee.discard();
        });
        System.out.println("Beeings GameTest passed: late model anger does not override vanilla revenge");
    }

    /** Planting a flower next to a bee that is angry at you gets a grumpy bubble, never a happy one. */
    private static void angryBeeIgnoresFlowerJoy(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            // The flower reply would be happy if nothing kept the bee's anger in mind.
            BeeingsServer.setBrain(mc, prompt -> "[happy:high] yay, a flower!");
            // A still bee that is angry at the player (as after a hit), so it can't sting and end its anger early.
            Bee bee = spawnBee(player(mc).level(), true);
            bee.setPersistentAngerTarget(net.minecraft.world.entity.EntityReference.of(player(mc)));
            bee.setTimeToRemainAngry(1200);
            return bee.getUUID();
        });
        for (int i = 0; i < 5; i++) context.waitTick();
        server.runOnServer(mc -> {
            check(bee(mc, id).isAngry(), "Test bee should be angry");
            placeFlower(player(mc));
        });
        int[] seen = {0};
        context.waitFor(client -> client.level.getEntity(id) instanceof Bee bee
                && BeeingsClient.bubbleFor(bee) instanceof BeeBubble bubble && (seen[0] = bubble.rgb()) != 0, 300);
        check(seen[0] == 0xFF8E80 || seen[0] == 0xFFAA85,
                "An angry bee answered a planted flower with a non-angry bubble: #" + Integer.toHexString(seen[0]));
        server.runOnServer(mc -> {
            bee(mc, id).discard();
            player(mc).level().removeBlock(FLOWER, false);
        });
        System.out.println("Beeings GameTest passed: an angry bee stays grumpy when a flower is planted");
    }

    private static void flowerPlacement(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> {
                check(prompt.contains("dandelion"), "Flower prompt did not use its display name: " + prompt);
                return "[happy:high] Bzz! *flies to the londelion*";
            });
            var player = player(mc);
            Bee bee = spawnBee(player.level(), false);
            placeFlower(player);
            return bee.getUUID();
        });
        awaitBubble(context, id, 0xFFDB73);
        waitForServer(context, 120, () -> server.computeOnServer(mc -> {
            Bee bee = bee(mc, id);
            return FLOWER.equals(bee.getSavedFlowerPos())
                    && bee.distanceToSqr(Vec3.atCenterOf(FLOWER)) <= 1.25 * 1.25;
        }));
        server.runOnServer(mc -> {
            Bee bee = bee(mc, id);
            check(bee.getTarget() == null && !bee.isAngry(), "Flower placement angered the bee");
            bee.discard();
            player(mc).level().removeBlock(FLOWER, false);
        });
        System.out.println("Beeings GameTest passed: player placement, happy packet, fuzzy path to dandelion");
    }

    private static void zombieArrival(ClientGameTestContext context, TestServerContext server) {
        UUID[] ids = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> {
                check(prompt.contains("zombie"), "Creature prompt did not use the zombie's display name: " + prompt);
                return "[angry:high] *stings you*";
            });
            ServerLevel world = player(mc).level();
            var zombie = EntityType.ZOMBIE.create(world, EntitySpawnReason.COMMAND);
            zombie.setNoAi(true);
            zombie.setPos(3.5, -60, 4.5);
            world.addFreshEntity(zombie);
            return new UUID[] {spawnBee(world, true).getUUID(), zombie.getUUID()};
        });
        awaitBubble(context, ids[0], 0xFF8E80);
        server.runOnServer(mc -> {
            Bee bee = bee(mc, ids[0]);
            check(bee.getTarget() != null && bee.getTarget().getUUID().equals(ids[1]) && goal(bee).ownsAnger(),
                    "Hostile arrival did not target the zombie");
            bee.getTarget().discard();
            bee.discard();
        });
        System.out.println("Beeings GameTest passed: hostile arrival targets zombie");
    }

    private static void stingGuardrail(ClientGameTestContext context, TestServerContext server, boolean soft) {
        UUID[] ids = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, new BeeBrain() {
                @Override
                public String respond(String prompt) {
                    check(prompt.contains(soft ? "dandelion" : "pig"), "Unexpected guardrail prompt: " + prompt);
                    return "[angry:high] *stings you*";
                }

                @Override
                public String respond(String prompt, String prefill) {
                    return respond(prompt);
                }
            });
            var player = player(mc);
            var world = player.level();
            Bee bee = spawnBee(world, true);
            if (soft) {
                placeFlower(player);
                return new UUID[] {bee.getUUID(), null};
            }
            var pig = EntityType.PIG.create(world, EntitySpawnReason.COMMAND);
            pig.setNoAi(true);
            pig.setPos(3.5, -60, 4.5);
            world.addFreshEntity(pig);
            return new UUID[] {bee.getUUID(), pig.getUUID()};
        });
        awaitBubble(context, ids[0], soft ? 0 : 0xFF8E80);
        server.runOnServer(mc -> {
            Bee bee = bee(mc, ids[0]);
            check(bee.getTarget() == null && !bee.isAngry() && !goal(bee).ownsAnger(),
                    "Forbidden sting escalated " + (soft ? "flower placement" : "a passive arrival"));
            if (soft) player(mc).level().removeBlock(FLOWER, false);
            else player(mc).level().getEntity(ids[1]).discard();
            bee.discard();
        });
        System.out.println("Beeings GameTest passed: rejected sting on " + (soft ? "SOFT placement" : "passive arrival"));
    }

    private static void honeyHarvest(ClientGameTestContext context, TestServerContext server, boolean smoked) {
        BlockPos hive = new BlockPos(4, -58, 4);
        UUID id = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> {
                check(prompt.contains("honey") && prompt.contains("smok") == smoked,
                        "Wrong prompt for honey harvest: " + prompt);
                return "[angry:high] *stings you*";
            });
            var player = player(mc);
            ServerLevel world = player.level();
            Bee bee = spawnBee(world, true);
            if (smoked) world.setBlockAndUpdate(hive.below(2), Blocks.CAMPFIRE.defaultBlockState());
            world.setBlockAndUpdate(hive, Blocks.BEEHIVE.defaultBlockState().setValue(BeehiveBlock.HONEY_LEVEL, 5));
            var stack = new ItemStack(smoked ? Items.SHEARS : Items.GLASS_BOTTLE);
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            var hit = new BlockHitResult(Vec3.atCenterOf(hive), Direction.NORTH, hive, false);
            check(player.gameMode.useItemOn(player, world, stack, InteractionHand.MAIN_HAND, hit).consumesAction()
                    && world.getBlockState(hive).getValue(BeehiveBlock.HONEY_LEVEL) == 0, "Honey harvest failed");
            player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
            return bee.getUUID();
        });
        awaitBubble(context, id, smoked ? 0 : 0xFF8E80);
        server.runOnServer(mc -> {
            Bee bee = bee(mc, id);
            if (smoked) {
                check(bee.getTarget() == null && !bee.isAngry(), "Smoked harvest escalated to anger");
            } else {
                // Vanilla only angers bees on an unsmoked harvest when the hive has bees inside; this hive is
                // empty, so vanilla stays calm and Beeings must not add anger of its own (angry bubble only).
                check(bee.getTarget() == null && !bee.isAngry() && !goal(bee).ownsAnger(),
                        "Beeings added anger to an unsmoked harvest that vanilla would not anger over");
            }
            var world = player(mc).level();
            world.removeBlock(hive, false);
            if (smoked) world.removeBlock(hive.below(2), false);
            bee.discard();
        });
        System.out.println("Beeings GameTest passed: " + (smoked ? "smoked shears" : "unsmoked bottle") + " harvest");
    }

    private static void cosmeticSpin(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> "[happy:high] Bzz! *twirls*");
            var player = player(mc);
            Bee bee = spawnBee(player.level(), true);
            placeFlower(player);
            return bee.getUUID();
        });
        awaitBubble(context, id, 0xFFDB73);
        context.runOnClient(client -> {
            Bee bee = (Bee) client.level.getEntity(id);
            float startYaw = BeeingsClient.spinYaw(bee, 0);
            float endYaw = BeeingsClient.spinYaw(bee, 1);
            check(endYaw > startYaw, "Spin payload did not animate the bee's render yaw");
        });
        context.waitTicks(62);
        context.runOnClient(client -> {
            Bee bee = (Bee) client.level.getEntity(id);
            check(BeeingsClient.spinYaw(bee, 0) == 0, "Bee's spin did not expire");
        });
        server.runOnServer(mc -> {
            bee(mc, id).discard();
            player(mc).level().removeBlock(FLOWER, false);
        });
        System.out.println("Beeings GameTest passed: timed cosmetic spin");
    }

    /** Two bees that come within 2 blocks of each other (outside a crowd) both react, together. */
    private static void beesMeet(ClientGameTestContext context, TestServerContext server) {
        AtomicInteger meetings = new AtomicInteger();
        UUID[] ids = server.computeOnServer(mc -> {
            BeeingsServer.setBrain(mc, prompt -> {
                if (prompt.contains("bee flies up to you") || prompt.contains("bee lands next to you")
                        || prompt.contains("bee bumps into you") || prompt.contains("bee buzzes hello")) {
                    meetings.incrementAndGet();
                }
                return "[happy:low] bzz!";
            });
            ServerLevel world = player(mc).level();
            Bee first = spawnBee(world, true);
            Bee second = spawnBee(world, true);
            second.snapTo(BEE_START.x + 1.5, BEE_START.y, BEE_START.z, 0, 0);
            return new UUID[] {first.getUUID(), second.getUUID()};
        });
        context.waitFor(client -> client.level.getEntity(ids[0]) instanceof Bee a
                && client.level.getEntity(ids[1]) instanceof Bee b
                && BeeingsClient.bubbleFor(a) != null && BeeingsClient.bubbleFor(b) != null, 300);
        check(meetings.get() >= 2, "Both bees should have reacted to meeting each other, got " + meetings.get());
        server.runOnServer(mc -> {
            bee(mc, ids[0]).discard();
            bee(mc, ids[1]).discard();
        });
        System.out.println("Beeings GameTest passed: two bees meet and both react together");
    }

    private static void realBrain(ClientGameTestContext context, TestServerContext server) {
        var model = new LlmBrain("BeeLLM-2.0-12M-Mood");
        server.runCommand("tp @a 0.5 -60 0.5 0 3");
        UUID id = server.computeOnServer(mc -> {
            Thread serverThread = Thread.currentThread();
            BeeingsServer.setBrain(mc, new BeeBrain() {
                @Override
                public String respond(String prompt) {
                    return respond(prompt, null);
                }

                @Override
                public String respond(String prompt, String prefill) {
                    check(Thread.currentThread() != serverThread, "Real model ran on the server tick thread");
                    String reply = model.respond(prompt, prefill);
                    System.out.println("Beeings 12m transcript: " + prompt + " -> " + reply);
                    return reply;
                }
            });
            // Keep the subject in the camera frame until the real reply is received.
            return spawnBee(player(mc).level(), true).getUUID();
        });
        // Vanilla's revenge goal ignores hits at age 0, so let the bee live a few ticks first.
        for (int i = 0; i < 5; i++) context.waitTick();
        server.runOnServer(mc -> player(mc).attack(bee(mc, id)));
        awaitBubble(context, id, 0);
        capture(context, "beeings-server-12m-bubble");
        server.runOnServer(mc -> {
            Bee bee = bee(mc, id);
            check(!goal(bee).ownsAnger(), "Beeings took over vanilla's revenge anger");
            bee.setNoAi(false);
        });
        waitForServer(context, 120, () -> server.computeOnServer(mc -> {
            Bee bee = bee(mc, id);
            return bee.distanceToSqr(player(mc)) < 9 || bee.hasStung();
        }));
        capture(context, "beeings-server-12m-pursuit");
        System.out.println("Beeings GameTest passed: real off-thread model, server bubble and vanilla pursuit");
    }

    /** Screenshots of the same row of mood bubbles in each bubble style, for comparing looks. */
    private static void bubbleStyles(ClientGameTestContext context, TestServerContext server) {
        String[][] moods = {
                {"happy", "true", "bizz! bzzt!"}, {"loving", "false", "mmm~ friend~ bzz~"},
                {"angry", "true", "BZZT! stop!"}, {"angry", "false", "bzz. hmph."},
                {"sad", "false", "bz... sad..."}, {"confused", "false", "bz? hmm?"}};
        // A clean stage: earlier tests can leave an angry bee chasing the player (and poison on them).
        server.runCommand("kill @e[type=minecraft:bee]");
        server.runCommand("effect clear @a");
        server.runCommand("tp @a 0.5 -60 -3.5 0 0");
        int[] ids = server.computeOnServer(mc -> {
            // Keep the server's own reactions from replacing the staged bubbles (an empty reply sends nothing).
            BeeingsServer.setBrain(mc, prompt -> "[neutral:low]");
            ServerLevel world = player(mc).level();
            int[] out = new int[moods.length];
            for (int i = 0; i < moods.length; i++) {
                Bee bee = spawnBee(world, true);
                bee.snapTo(-5 + 2 * i + 0.5, i % 2 == 0 ? -59.3 : -58.3, 5.5, 180, 0);
                if (i == 4) { // one named bee, to check the bubble clears its name tag
                    bee.setCustomName(net.minecraft.network.chat.Component.literal("Bumble"));
                    bee.setCustomNameVisible(true);
                }
                out[i] = bee.getId();
            }
            return out;
        });
        for (int i = 0; i < 10; i++) context.waitTick();
        context.runOnClient(client -> client.options.hideGui = true);
        BeeBubble.Style original = BeeBubble.style;
        try {
            for (String time : new String[] {"noon", "midnight"})
            for (BeeBubble.Style style : BeeBubble.Style.values()) {
                server.runCommand("time set " + time);
                BeeBubble.style = style;
                // Fresh bubbles for every capture, so each style is photographed at the same age.
                long sentAfter = System.nanoTime();
                server.runOnServer(mc -> {
                    for (int i = 0; i < moods.length; i++) {
                        ServerPlayNetworking.send(player(mc), new BeePayloads.Bubble(ids[i], moods[i][0],
                                Boolean.parseBoolean(moods[i][1]), moods[i][2], 0));
                    }
                });
                context.waitFor(client -> java.util.Arrays.stream(ids).allMatch(id ->
                        client.level.getEntity(id) instanceof Bee bee
                                && BeeingsClient.bubbleFor(bee) instanceof BeeBubble bubble && bubble.start() > sentAfter), 100);
                for (int i = 0; i < 3; i++) context.waitTick();
                capture(context, "beeings-bubble-style-" + style.name().toLowerCase(java.util.Locale.ROOT)
                        + (time.equals("noon") ? "" : "-" + time));
            }
            server.runCommand("time set noon");
            // With the HUD on, so the named bee's tag shows (F1 hides vanilla name tags) and the spacing can be checked.
            context.runOnClient(client -> client.options.hideGui = false);
            long sentAfter = System.nanoTime();
            server.runOnServer(mc -> {
                for (int i = 0; i < moods.length; i++) {
                    ServerPlayNetworking.send(player(mc), new BeePayloads.Bubble(ids[i], moods[i][0],
                            Boolean.parseBoolean(moods[i][1]), moods[i][2], 0));
                }
            });
            context.waitFor(client -> java.util.Arrays.stream(ids).allMatch(id ->
                    client.level.getEntity(id) instanceof Bee bee
                            && BeeingsClient.bubbleFor(bee) instanceof BeeBubble bubble && bubble.start() > sentAfter), 100);
            for (int i = 0; i < 3; i++) context.waitTick();
            capture(context, "beeings-bubble-style-outline-hud");
        } finally {
            BeeBubble.style = original;
            context.runOnClient(client -> client.options.hideGui = false);
        }
        server.runOnServer(mc -> {
            ServerLevel world = player(mc).level();
            for (int id : ids) {
                if (world.getEntity(id) != null) world.getEntity(id).discard();
            }
        });
        System.out.println("Beeings GameTest passed: bubble style screenshots");
    }

    private static void waitForServer(ClientGameTestContext context, int ticks, BooleanSupplier condition) {
        for (int i = 0; i < ticks; i++) {
            if (condition.getAsBoolean()) return;
            context.waitTick();
        }
        throw new AssertionError("Server condition timed out after " + ticks + " ticks");
    }

    private static void capture(ClientGameTestContext context, String name) {
        Path screenshot = context.takeScreenshot(name);
        Path output = Path.of("..", "..", "verification", name + ".png");
        try {
            Files.createDirectories(output.getParent());
            Files.copy(screenshot, output, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void awaitBubble(ClientGameTestContext context, UUID id, int color) {
        context.waitFor(client -> client.level.getEntity(id) instanceof Bee bee
                && BeeingsClient.bubbleFor(bee) instanceof BeeBubble bubble && (color == 0 || bubble.rgb() == color), 300);
    }

    private static Bee spawnBee(ServerLevel world, boolean noAi) {
        Bee bee = EntityType.BEE.create(world, EntitySpawnReason.COMMAND);
        bee.setNoAi(noAi);
        bee.setNoGravity(true);
        bee.snapTo(BEE_START.x, BEE_START.y, BEE_START.z, 180, 0);
        check(world.addFreshEntity(bee), "Could not spawn test bee");
        return bee;
    }

    private static void placeFlower(ServerPlayer player) {
        var stack = new ItemStack(Items.DANDELION);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        BlockPos ground = FLOWER.below();
        var hit = new BlockHitResult(Vec3.atCenterOf(ground).add(0, 0.5, 0), Direction.UP, ground, false);
        check(player.gameMode.useItemOn(player, player.level(), stack, InteractionHand.MAIN_HAND, hit).consumesAction()
                && player.level().getBlockState(FLOWER).is(Blocks.DANDELION), "Player did not place the dandelion");
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
    }

    private static ServerPlayer player(MinecraftServer server) {
        return server.getPlayerList().getPlayers().getFirst();
    }

    private static Bee bee(MinecraftServer server, UUID id) {
        return (Bee) player(server).level().getEntity(id);
    }

    private static BeeDirectiveGoal goal(Bee bee) {
        return ((BeeDirectiveGoal.Holder) bee).beeings$goal();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
