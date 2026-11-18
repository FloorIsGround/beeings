package dev.beechat.brain;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

public final class StubBrain implements BeeBrain {
    private static final List<String> FLOWER = List.of(
            "[happy:high] A flower! For me? *wiggles*", "[curious:low] Bzz… mind if I take a sniff?");
    private static final List<String> THREAT = List.of(
            "[angry:high] BZZ! Back off!", "[scared:high] Hey! Watch the wings!");
    private static final List<String> RAIN = List.of(
            "[sad:low] My wings are getting soggy…", "[scared:low] Oh bzz, where's the hive?");
    private static final List<String> NIGHT = List.of(
            "[sleepy:low] Just one more buzz…", "[sleepy:low] Time to tuck in my wings.");
    private static final List<String> POLLEN = List.of(
            "[happy:high] Pollen pants! *wiggles*", "[happy:low] Another load for the hive.");
    private static final List<String> SMOKE = List.of(
            "[sleepy:low] Warm and cozy…", "[curious:low] Does anyone else smell woodsmoke?");
    private static final List<String> HIVE = List.of(
            "[happy:low] Home sweet honey.", "[curious:low] Wonder who's in the hive.");
    private static final List<String> IDLE = List.of(
            "[curious:low] What's over there? Bzz.", "[happy:low] Just doing bee things.");

    @Override
    public String respond(String prompt) {
        String key = prompt.toLowerCase(Locale.ROOT);
        List<String> replies;
        if (key.contains("swats") || key.contains("anger")) {
            replies = THREAT;
        } else if (key.contains("holds out")) {
            replies = FLOWER;
        } else if (key.contains("rain")) {
            replies = RAIN;
        } else if (key.contains("sun goes down")) {
            replies = NIGHT;
        } else if (key.contains("pollen")) {
            replies = POLLEN;
        } else if (key.contains("smoke")) {
            replies = SMOKE;
        } else if (key.contains("hive")) {
            replies = HIVE;
        } else {
            replies = IDLE;
        }
        return replies.get(ThreadLocalRandom.current().nextInt(replies.size()));
    }
}
