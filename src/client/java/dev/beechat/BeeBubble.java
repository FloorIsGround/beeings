package dev.beechat;

import dev.beechat.brain.BeeReply;
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.render.command.OrderedRenderCommandQueue;
import net.minecraft.client.render.entity.state.EntityRenderState;
import net.minecraft.client.render.state.CameraRenderState;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public record BeeBubble(List<OrderedText> lines, int rgb, long start, long duration, double radiusSquared) {
    public static final RenderStateDataKey<BeeBubble> KEY = RenderStateDataKey.create(() -> "beechat:bubble");

    static BeeBubble create(BeeReply reply, TextRenderer font, long duration, double radiusSquared) {
        List<OrderedText> wrapped = font.wrapLines(Text.literal(reply.text()), 125);
        List<OrderedText> lines = wrapped;
        if (wrapped.size() > 3) {
            lines = new ArrayList<>(wrapped.subList(0, 3));
            lines.set(2, OrderedText.concat(lines.get(2), Text.literal("…").asOrderedText()));
        }
        int color = switch (reply.mood()) {
            case "happy" -> reply.high() ? 0xFFDB73 : 0xFFEBB0;
            // Low anger is peach-orange, not pale pink, so it can't be mistaken for low loving (0xFFC4E1).
            case "angry" -> reply.high() ? 0xFF8E80 : 0xFFAA85;
            case "sad" -> reply.high() ? 0x8FCBFF : 0xBFDEFA;
            case "loving" -> reply.high() ? 0xFF8FC7 : 0xFFC4E1;
            case "curious", "confused" -> reply.high() ? 0x8AE3C9 : 0xC3EDDF;
            case "scared" -> reply.high() ? 0xD4A6FF : 0xE5D3FB;
            case "sleepy" -> reply.high() ? 0xABB5FF : 0xCFD4F6;
            default -> 0xFFFFFF;
        };
        return new BeeBubble(List.copyOf(lines), color, System.nanoTime(), duration, radiusSquared);
    }

    boolean expired(long now) {
        return now - start >= duration;
    }

    public void submit(EntityRenderState state, TextRenderer font, MatrixStack matrices,
                       OrderedRenderCommandQueue queue, CameraRenderState camera) {
        if (state.invisible || state.squaredDistanceToCamera > radiusSquared) {
            return;
        }
        long remaining = duration - (System.nanoTime() - start);
        long fadeDuration = Math.min(duration, TimeUnit.MILLISECONDS.toNanos(850));
        float opacity = Math.clamp((float) remaining / fadeDuration, 0, 1);
        int alpha = Math.round(255 * opacity);
        if (alpha < 8) {
            return;
        }
        int foreground = (alpha << 24) | rgb;
        int background = (Math.round(155 * opacity) << 24) | 0x18130E;
        double height = state.height + 0.30;
        if (state.nameLabelPos != null) {
            height = Math.max(height, state.nameLabelPos.y + 0.84);
        }

        matrices.push();
        matrices.translate(0, height, 0);
        matrices.multiply(camera.orientation);
        matrices.scale(0.025F, -0.025F, 0.025F);
        int lineHeight = font.fontHeight + 1;
        int y = -lines.size() * lineHeight;
        for (OrderedText line : lines) {
            queue.submitText(matrices, -font.getWidth(line) / 2.0F, y, line, false,
                    TextRenderer.TextLayerType.NORMAL, state.light, foreground, background, 0);
            y += lineHeight;
        }
        matrices.pop();
    }
}
