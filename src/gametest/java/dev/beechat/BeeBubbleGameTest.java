package dev.beechat;

import dev.beechat.brain.BeeBrain;
import dev.beechat.brain.LlmBrain;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.minecraft.block.BeehiveBlock;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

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
    private static final Vec3d BEE_START = new Vec3d(0.5, -59.45, 4.5);
    private static final BlockPos FLOWER = new BlockPos(3, -60, 4);

    @Override
    public void runTest(ClientGameTestContext context) {
        AtomicInteger localRequests = new AtomicInteger();
        BeeChatClient.setBrain(prompt -> {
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
            context.waitFor(client -> BeeChatClient.serverAuthoritative());

            hitByPlayer(context, server);
            flowerPlacement(context, server);
            zombieArrival(context, server);
            stingGuardrail(context, server, true);
            stingGuardrail(context, server, false);
            honeyHarvest(context, server, false);
            honeyHarvest(context, server, true);
            cosmeticSpin(context, server);
            realBrain(context, server);

            check(localRequests.get() == 0, "A negotiated BeeChat connection invoked the local scheduler");
        }
    }

    private static void hitByPlayer(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, prompt -> "[happy:high] Bzz!");
            var player = player(mc);
            BeeEntity bee = spawnBee(player.getEntityWorld(), true);
            player.attack(bee);
            check(bee.getHealth() < bee.getMaxHealth(), "Player attack did not damage the bee");
            return bee.getUuid();
        });
        awaitBubble(context, id, 0xFF8E80);
        long deadline = server.computeOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            check(bee.getTarget() == player(mc) && goal(bee).ownsAnger(), "HURT did not anger the bee at the attacker");
            return bee.getAngerEndTime();
        });
        waitForServer(context, 140, () -> server.computeOnServer(mc -> player(mc).getEntityWorld().getTime() > deadline));
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            check(bee.getTarget() == null && !bee.hasAngerTime(), "BeeChat anger persisted past the directive");
            bee.discard();
        });
        System.out.println("BeeChat GameTest passed: player damage, attacker target and expiration");
    }

    private static void flowerPlacement(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, prompt -> {
                check(prompt.contains("dandelion"), "Flower prompt did not use its display name: " + prompt);
                return "[happy:high] Bzz! *flies to the londelion*";
            });
            var player = player(mc);
            BeeEntity bee = spawnBee(player.getEntityWorld(), false);
            placeFlower(player);
            return bee.getUuid();
        });
        awaitBubble(context, id, 0xFFDB73);
        waitForServer(context, 120, () -> server.computeOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            return FLOWER.equals(bee.getFlowerPos())
                    && bee.squaredDistanceTo(Vec3d.ofCenter(FLOWER)) <= 1.25 * 1.25;
        }));
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            check(bee.getTarget() == null && !bee.hasAngerTime(), "Flower placement angered the bee");
            bee.discard();
            player(mc).getEntityWorld().removeBlock(FLOWER, false);
        });
        System.out.println("BeeChat GameTest passed: player placement, happy packet, fuzzy path to dandelion");
    }

    private static void zombieArrival(ClientGameTestContext context, TestServerContext server) {
        UUID[] ids = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, prompt -> {
                check(prompt.contains("zombie"), "Creature prompt did not use the zombie's display name: " + prompt);
                return "[angry:high] *stings you*";
            });
            ServerWorld world = player(mc).getEntityWorld();
            var zombie = EntityType.ZOMBIE.create(world, SpawnReason.COMMAND);
            zombie.setAiDisabled(true);
            zombie.setPosition(3.5, -60, 4.5);
            world.spawnEntity(zombie);
            return new UUID[] {spawnBee(world, true).getUuid(), zombie.getUuid()};
        });
        awaitBubble(context, ids[0], 0xFF8E80);
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, ids[0]);
            check(bee.getTarget() != null && bee.getTarget().getUuid().equals(ids[1]) && goal(bee).ownsAnger(),
                    "Hostile arrival did not target the zombie");
            bee.getTarget().discard();
            bee.discard();
        });
        System.out.println("BeeChat GameTest passed: hostile arrival targets zombie");
    }

    private static void stingGuardrail(ClientGameTestContext context, TestServerContext server, boolean soft) {
        UUID[] ids = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, new BeeBrain() {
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
            var world = player.getEntityWorld();
            BeeEntity bee = spawnBee(world, true);
            if (soft) {
                placeFlower(player);
                return new UUID[] {bee.getUuid(), null};
            }
            var pig = EntityType.PIG.create(world, SpawnReason.COMMAND);
            pig.setAiDisabled(true);
            pig.setPosition(3.5, -60, 4.5);
            world.spawnEntity(pig);
            return new UUID[] {bee.getUuid(), pig.getUuid()};
        });
        awaitBubble(context, ids[0], soft ? 0 : 0xFF8E80);
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, ids[0]);
            check(bee.getTarget() == null && !bee.hasAngerTime() && !goal(bee).ownsAnger(),
                    "Forbidden sting escalated " + (soft ? "flower placement" : "a passive arrival"));
            if (soft) player(mc).getEntityWorld().removeBlock(FLOWER, false);
            else player(mc).getEntityWorld().getEntity(ids[1]).discard();
            bee.discard();
        });
        System.out.println("BeeChat GameTest passed: rejected sting on " + (soft ? "SOFT placement" : "passive arrival"));
    }

    private static void honeyHarvest(ClientGameTestContext context, TestServerContext server, boolean smoked) {
        BlockPos hive = new BlockPos(4, -58, 4);
        UUID id = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, prompt -> {
                check(prompt.contains("honey") && prompt.contains("smok") == smoked,
                        "Wrong prompt for honey harvest: " + prompt);
                return "[angry:high] *stings you*";
            });
            var player = player(mc);
            ServerWorld world = player.getEntityWorld();
            BeeEntity bee = spawnBee(world, true);
            if (smoked) world.setBlockState(hive.down(2), Blocks.CAMPFIRE.getDefaultState());
            world.setBlockState(hive, Blocks.BEEHIVE.getDefaultState().with(BeehiveBlock.HONEY_LEVEL, 5));
            var stack = new ItemStack(smoked ? Items.SHEARS : Items.GLASS_BOTTLE);
            player.setStackInHand(Hand.MAIN_HAND, stack);
            var hit = new BlockHitResult(Vec3d.ofCenter(hive), Direction.NORTH, hive, false);
            check(player.interactionManager.interactBlock(player, world, stack, Hand.MAIN_HAND, hit).isAccepted()
                    && world.getBlockState(hive).get(BeehiveBlock.HONEY_LEVEL) == 0, "Honey harvest failed");
            player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            return bee.getUuid();
        });
        awaitBubble(context, id, smoked ? 0 : 0xFF8E80);
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            if (smoked) {
                check(bee.getTarget() == null && !bee.hasAngerTime(), "Smoked harvest escalated to anger");
            } else {
                check(bee.getTarget() == player(mc) && goal(bee).ownsAnger(), "Unsmoked harvest did not target the player");
            }
            var world = player(mc).getEntityWorld();
            world.removeBlock(hive, false);
            if (smoked) world.removeBlock(hive.down(2), false);
            bee.discard();
        });
        System.out.println("BeeChat GameTest passed: " + (smoked ? "smoked shears" : "unsmoked bottle") + " harvest");
    }

    private static void cosmeticSpin(ClientGameTestContext context, TestServerContext server) {
        UUID id = server.computeOnServer(mc -> {
            BeeChatServer.setBrain(mc, prompt -> "[happy:high] Bzz! *twirls*");
            var player = player(mc);
            BeeEntity bee = spawnBee(player.getEntityWorld(), true);
            placeFlower(player);
            return bee.getUuid();
        });
        awaitBubble(context, id, 0xFFDB73);
        context.runOnClient(client -> {
            BeeEntity bee = (BeeEntity) client.world.getEntity(id);
            float startYaw = BeeChatClient.spinYaw(bee, 0);
            float endYaw = BeeChatClient.spinYaw(bee, 1);
            check(endYaw > startYaw, "Spin payload did not animate the bee's render yaw");
        });
        context.waitTicks(62);
        context.runOnClient(client -> {
            BeeEntity bee = (BeeEntity) client.world.getEntity(id);
            check(BeeChatClient.spinYaw(bee, 0) == 0, "Bee's spin did not expire");
        });
        server.runOnServer(mc -> {
            bee(mc, id).discard();
            player(mc).getEntityWorld().removeBlock(FLOWER, false);
        });
        System.out.println("BeeChat GameTest passed: timed cosmetic spin");
    }

    private static void realBrain(ClientGameTestContext context, TestServerContext server) {
        var model = new LlmBrain("BeeLLM-2.0-12M-Mood");
        server.runCommand("tp @a 0.5 -60 0.5 0 3");
        UUID id = server.computeOnServer(mc -> {
            Thread serverThread = Thread.currentThread();
            BeeChatServer.setBrain(mc, new BeeBrain() {
                @Override
                public String respond(String prompt) {
                    return respond(prompt, null);
                }

                @Override
                public String respond(String prompt, String prefill) {
                    check(Thread.currentThread() != serverThread, "Real model ran on the server tick thread");
                    String reply = model.respond(prompt, prefill);
                    System.out.println("BeeChat 12m transcript: " + prompt + " -> " + reply);
                    return reply;
                }
            });
            var player = player(mc);
            // Keep the subject in the camera frame until the real reply is received.
            BeeEntity bee = spawnBee(player.getEntityWorld(), true);
            player.attack(bee);
            return bee.getUuid();
        });
        awaitBubble(context, id, 0);
        capture(context, "beechat-server-12m-bubble");
        server.runOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            check(goal(bee).ownsAnger() && bee.getTarget() == player(mc), "Real model did not apply the anger directive");
            bee.setAiDisabled(false);
        });
        waitForServer(context, 120, () -> server.computeOnServer(mc -> {
            BeeEntity bee = bee(mc, id);
            return bee.squaredDistanceTo(player(mc)) < 9 || bee.hasStung();
        }));
        capture(context, "beechat-server-12m-pursuit");
        System.out.println("BeeChat GameTest passed: real off-thread model, server bubble and vanilla pursuit");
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
        context.waitFor(client -> client.world.getEntity(id) instanceof BeeEntity bee
                && BeeChatClient.bubbleFor(bee) instanceof BeeBubble bubble && (color == 0 || bubble.rgb() == color), 300);
    }

    private static BeeEntity spawnBee(ServerWorld world, boolean noAi) {
        BeeEntity bee = EntityType.BEE.create(world, SpawnReason.COMMAND);
        bee.setAiDisabled(noAi);
        bee.setNoGravity(true);
        bee.refreshPositionAndAngles(BEE_START.x, BEE_START.y, BEE_START.z, 180, 0);
        check(world.spawnEntity(bee), "Could not spawn test bee");
        return bee;
    }

    private static void placeFlower(ServerPlayerEntity player) {
        var stack = new ItemStack(Items.DANDELION);
        player.setStackInHand(Hand.MAIN_HAND, stack);
        BlockPos ground = FLOWER.down();
        var hit = new BlockHitResult(Vec3d.ofCenter(ground).add(0, 0.5, 0), Direction.UP, ground, false);
        check(player.interactionManager.interactBlock(player, player.getEntityWorld(), stack, Hand.MAIN_HAND, hit).isAccepted()
                && player.getEntityWorld().getBlockState(FLOWER).isOf(Blocks.DANDELION), "Player did not place the dandelion");
        player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
    }

    private static ServerPlayerEntity player(MinecraftServer server) {
        return server.getPlayerManager().getPlayerList().getFirst();
    }

    private static BeeEntity bee(MinecraftServer server, UUID id) {
        return (BeeEntity) player(server).getEntityWorld().getEntity(id);
    }

    private static BeeDirectiveGoal goal(BeeEntity bee) {
        return ((BeeDirectiveGoal.Holder) bee).beechat$goal();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
