package dev.beeings.brain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record BeeReply(String mood, boolean high, String text) {
    private static final int MAX_LENGTH = 60;
    private static final Pattern TAG = Pattern.compile("^\\[([a-z]+):(low|high)]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    public static BeeReply parse(String raw) {
        String text = raw == null ? "" : WHITESPACE.matcher(raw).replaceAll(" ").trim();
        String mood = "neutral";
        boolean high = false;
        Matcher tag = TAG.matcher(text);
        if (tag.find()) {
            mood = tag.group(1);
            high = "high".equals(tag.group(2));
            text = text.substring(tag.end()).trim();
        }
        if (text.codePointCount(0, text.length()) > MAX_LENGTH) {
            int limit = text.offsetByCodePoints(0, MAX_LENGTH - 1);
            int lastSpace = text.lastIndexOf(' ', limit);
            text = text.substring(0, lastSpace > 0 ? lastSpace : limit) + "…";
        }
        return new BeeReply(mood, high, text);
    }
}
