package dev.beechat.mind;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Maps the model's {@code *action*} phrases onto a handful of vanilla-friendly behaviours. */
public final class ActionLexicon {
    private ActionLexicon() {
    }

    public enum Primitive { SPIN, GO_TO, STING, HOVER_NEAR }

    /** A recognised action; {@code target} is the trailing noun phrase ("dandelion") or null. */
    public record Action(Primitive primitive, String target, String phrase) {}

    private static final Pattern ACTION = Pattern.compile("\\*([^*]{2,80})\\*");

    // Order matters: first match wins. Verb phrases are matched at word starts.
    private static final List<Rule> RULES = List.of(
            new Rule(Primitive.GO_TO, "hops onto", "hops on", "lands on", "flies to", "dives into", "dives at",
                    "zooms to", "buzzes to", "rests on", "sits on", "visits", "sniffs"),
            new Rule(Primitive.SPIN, "circles", "twirls", "spins", "dances", "does a little", "zips around",
                    "loops", "wiggles", "bounces", "flies in circles"),
            new Rule(Primitive.STING, "stings", "attacks", "charges"),
            new Rule(Primitive.HOVER_NEAR, "hugs", "snuggles", "cuddles", "nuzzles", "follows", "hides behind"));

    private record Rule(Primitive primitive, String... verbs) {}

    private static final Pattern FILLER = Pattern.compile("^(the|a|an|your|my|his|her|its|some)\\s+");

    /** First recognised action in a reply, or null. */
    public static Action firstAction(String reply) {
        Matcher m = ACTION.matcher(reply);
        while (m.find()) {
            Action a = parse(m.group(1));
            if (a != null) return a;
        }
        return null;
    }

    static Action parse(String phrase) {
        String p = phrase.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        for (Rule rule : RULES) {
            for (String verb : rule.verbs) {
                int i = p.indexOf(verb);
                if (i < 0 || (i > 0 && Character.isLetter(p.charAt(i - 1)))) continue;
                String rest = p.substring(i + verb.length()).trim();
                return new Action(rule.primitive, target(rest), phrase);
            }
        }
        return null;
    }

    /** "around the dandelion happily" -> "dandelion"; "you" / "" -> null. */
    private static String target(String rest) {
        String r = rest.replaceAll("^(around|about|over|onto|on|to|at|into|near|with)\\s+", "");
        String prev;
        do {
            prev = r;
            r = FILLER.matcher(r).replaceFirst("");
        } while (!r.equals(prev));
        r = r.replaceAll("[^a-z ].*$", "").trim(); // stop at punctuation
        String[] words = r.split(" ");
        if (r.isEmpty() || words[0].equals("you") || words[0].equals("me") || words[0].equals("herself")) return null;
        // keep up to two words ("blue orchid"), dropping trailing adverbs
        StringBuilder sb = new StringBuilder(words[0]);
        if (words.length > 1 && !words[1].endsWith("ly") && !words[1].equals("and") && !words[1].equals("is")) {
            sb.append(' ').append(words[1]);
        }
        return sb.toString();
    }

    /**
     * Best fuzzy match of {@code wanted} (possibly misspelled, e.g. "londelion") among candidate names
     * (e.g. block display names), or null if nothing is close enough.
     */
    public static String closestName(String wanted, Collection<String> candidates) {
        if (wanted == null) return null;
        String w = wanted.toLowerCase(Locale.ROOT);
        String best = null;
        double bestScore = Double.MAX_VALUE;
        for (String c : candidates) {
            String n = c.toLowerCase(Locale.ROOT);
            double score;
            if (n.equals(w)) score = 0;
            else if (n.endsWith(" " + w) || n.startsWith(w + " ")) score = 0.1; // "orchid" -> "blue orchid"
            else score = (double) levenshtein(w, n) / Math.max(w.length(), n.length());
            if (score < bestScore) {
                bestScore = score;
                best = c;
            }
        }
        return bestScore <= 0.34 ? best : null;
    }

    static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }
}
