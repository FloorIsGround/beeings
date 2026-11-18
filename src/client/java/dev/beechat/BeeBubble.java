package dev.beechat;

import dev.beechat.brain.BeeReply;
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.render.LightmapTextureManager;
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

    /** How bubbles are drawn; read at render time, so a change applies to bubbles already showing. */
    enum Style {
        /** Text on a dark translucent plate, like a name tag. */
        PLATE,
        /** No plate: full-bright text with a darker outline of its own colour, like glow-ink sign text. */
        OUTLINE;

        static Style of(String name) {
            return "plate".equalsIgnoreCase(name) ? PLATE : OUTLINE;
        }
    }

    static volatile Style style = Style.OUTLINE;
    /** Whether F1 (hidden HUD) also hides bubbles; off by default so screenshots keep them. */
    static volatile boolean hideWithHud = false;
    /** Outlined text takes the bee's light but never darker than this block-light level, so it stays readable
     *  at night and in caves without glowing brighter than the bee itself. */
    private static final int OUTLINE_MIN_LIGHT = 9;

    static BeeBubble create(BeeReply reply, TextRenderer font, long duration, double radiusSquared) {
        // A mood symbol in front of the text, so the mood reads without relying on colour alone.
        String glyph = symbol(reply.mood());
        String text = glyph == null ? reply.text() : reply.text().isEmpty() ? glyph : glyph + " " + reply.text();
        List<OrderedText> wrapped = font.wrapLines(Text.literal(text), 125);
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

    /** Glyphs from Minecraft's own font; null for neutral (and moods the model doesn't produce). */
    static String symbol(String mood) {
        return switch (mood) {
            case "loving" -> "\u2665"; // ♥
            case "angry" -> "!";
            case "curious", "confused" -> "?";
            case "sad" -> "\u2026"; // …
            case "happy" -> "\u266A"; // ♪
            default -> null;
        };
    }

    /** The outline colour: the mood colour at 30% brightness, as glow-ink signs darken their dye colour. */
    private static int darken(int rgb) {
        int r = (rgb >> 16 & 0xFF) * 3 / 10, g = (rgb >> 8 & 0xFF) * 3 / 10, b = (rgb & 0xFF) * 3 / 10;
        return r << 16 | g << 8 | b;
    }

    boolean expired(long now) {
        return now - start >= duration;
    }

    public void submit(EntityRenderState state, TextRenderer font, MatrixStack matrices,
                       OrderedRenderCommandQueue queue, CameraRenderState camera) {
        if (state.invisible || state.squaredDistanceToCamera > radiusSquared
                || hideWithHud && MinecraftClient.getInstance().options.hudHidden) {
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
        boolean outlined = style == Style.OUTLINE;
        int background = outlined ? 0 : (Math.round(155 * opacity) << 24) | 0x18130E;
        int outline = outlined ? (alpha << 24) | darken(rgb) : 0;
        int light = outlined ? LightmapTextureManager.applyEmission(state.light, OUTLINE_MIN_LIGHT) : state.light;
        // Close above the bee so it's clear who is talking; above the name tag when one is shown.
        double height = state.height + 0.15;
        if (state.displayName != null && state.nameLabelPos != null) {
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
                    TextRenderer.TextLayerType.NORMAL, light, foreground, background, outline);
            y += lineHeight;
        }
        matrices.pop();
    }
}
