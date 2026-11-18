package dev.beechat;

import dev.beechat.brain.LlmBrain;
import dev.beechat.brain.StubBrain;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.entity.passive.BeeEntity;
import net.minecraft.item.Items;

import java.util.concurrent.atomic.AtomicReference;

@SuppressWarnings("UnstableApiUsage")
public final class BeeBubbleGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        StubBrain stub = new StubBrain();
        LlmBrain llm = new LlmBrain("BeeLLM-2.0-12M-Mood");
        AtomicReference<String> lastPrompt = new AtomicReference<>();
        java.util.List<String> transcript = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Thread clientThread = context.computeOnClient(client -> Thread.currentThread());
        BeeChatClient.setBrain(prompt -> {
            if (Thread.currentThread() == clientThread) {
                throw new AssertionError("BeeBrain ran on the client thread");
            }
            lastPrompt.set(prompt);
            String reply = llm.respond(prompt);
            transcript.add(prompt + " -> " + reply);
            return reply;
        });

        try (TestSingleplayerContext singleplayer = context.worldBuilder().create()) {
            var server = singleplayer.getServer();
            server.runCommand("time set noon");
            server.runCommand("weather clear");
            server.runCommand("tp @a 0.5 -60 0.5 0 0");
            server.runCommand("item replace entity @a weapon.mainhand with minecraft:poppy");
            context.waitFor(client -> client.player.getMainHandStack().isOf(Items.POPPY));
            singleplayer.getClientWorld().waitForChunksRender();

            server.runCommand("summon minecraft:bee 0.5 -59.15 3.9 {NoAI:1b,NoGravity:1b,Rotation:[180f,0f]}");
            context.waitFor(client -> !client.world.getEntitiesByClass(BeeEntity.class,
                    client.player.getBoundingBox().expand(5),
                    bee -> BeeChatClient.bubbleFor(bee) != null).isEmpty());
            if (!"*holds out a Poppy*".equals(lastPrompt.get())) {
                throw new AssertionError("Expected a prompt using the held poppy, got " + lastPrompt.get());
            }
            context.waitTick();
            context.takeScreenshot("beechat-poppy");

            // A few more bees around the player, to see several real replies at once.
            server.runCommand("summon minecraft:bee -1.6 -59.0 3.4 {NoAI:1b,NoGravity:1b,Rotation:[200f,0f]}");
            server.runCommand("summon minecraft:bee 2.6 -59.0 3.4 {NoAI:1b,NoGravity:1b,Rotation:[160f,0f]}");
            context.waitFor(client -> client.world.getEntitiesByClass(BeeEntity.class,
                    client.player.getBoundingBox().expand(6),
                    bee -> BeeChatClient.bubbleFor(bee) != null).size() >= 2, 400);
            context.waitTick();
            context.takeScreenshot("beechat-llm-bees");
            transcript.forEach(line -> System.out.println("[BeeChat transcript] " + line));
        } finally {
            BeeChatClient.setBrain(stub);
        }
    }
}
