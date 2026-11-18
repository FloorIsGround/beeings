package dev.beeings.mind;

import dev.beeings.brain.BeeReply;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.mind.BeeEvent.Tier;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns world events into prompts and model replies into (bounded, vanilla-flavoured) behaviour.
 *
 * <p>Policy: the model may add flavour but never escalate.
 * <ul>
 *   <li>HARD events (vanilla already angers bees): rules always pick the mood; anger targets the actor.</li>
 *   <li>SOFT events: rules pick the mood unless temperament lets the model decide; the model may then
 *       choose any mood, but "angry" only produces a grumpy bubble, never an attack.</li>
 *   <li>NONE events: the model decides; hostility only toward hostile mobs.</li>
 * </ul>
 */
public final class BeeMind {
    private BeeMind() {
    }

    /** What the bee will do; durations and pathing are up to the game side. */
    public enum Behaviour { NONE, ANGER_AT_ACTOR, FOLLOW_ACTOR, HOVER_NEAR_ACTOR, GO_HOME, WANDER, SPIN, GO_TO_BLOCK }

    /**
     * @param prompt     user text for the model
     * @param prefill    forced start of the reply (e.g. "[angry:"), or null to let the model choose
     * @param ruleMood   the mood rules picked, or null when the model decides
     */
    public record Plan(BeeEvent event, String prompt, String prefill, String ruleMood) {
        public boolean rulesDecide() {
            return ruleMood != null;
        }
    }

    /**
     * @param blockTarget for GO_TO_BLOCK: noun to fuzzy-match against nearby block names (see
     *                    {@link ActionLexicon#closestName}); if nothing matches, fall back to {@code fallback}
     */
    public record Outcome(BeeReply reply, Behaviour behaviour, String blockTarget, Behaviour fallback,
                          ActionLexicon.Action action, boolean rulesDecided) {}

    private static final Map<Kind, String> RULE_MOOD = Map.of(
            Kind.HURT, "angry",
            Kind.HIVE_BROKEN, "angry",
            Kind.HONEY_TAKEN, "angry",
            Kind.FLOWER_PLACED, "happy",
            Kind.HIVE_PLACED, "happy",
            Kind.FLOWER_OFFERED, "happy",
            Kind.FLOWER_BROKEN, "sad",
            Kind.HONEY_TAKEN_SMOKED, "sad");

    /** Per-bee temperament: chance the model overrides a SOFT rule. ~10% of bees are contrarian. */
    public static double temperament(long beeSeed, double baseChaos) {
        boolean contrarian = Math.floorMod(new Random(beeSeed).nextInt(), 10) == 0;
        return Math.clamp(contrarian ? baseChaos + 0.5 : baseChaos, 0, 1);
    }

    public static Plan plan(BeeEvent e, double temperament, Random rng) {
        return plan(e, temperament, rng, null);
    }

    /**
     * A bee that is already angry (vanilla revenge or hive defence, or a hostile mob) stays angry in what it says
     * until that wears off: whatever happens, the reply starts as anger. Low-stakes events still cannot escalate,
     * because resolve() only allows hostility for HARD events and hostile actors.
     */
    public static Plan plan(BeeEvent e, double temperament, Random rng, String nudge, boolean alreadyAngry) {
        if (alreadyAngry) return new Plan(e, prompt(e, rng), "[angry:", "angry");
        return plan(e, temperament, rng, nudge);
    }

    /** Moods a bee may pick up from a neighbour. Anger never spreads this way. */
    private static final List<String> CATCHING = List.of("happy", "loving", "sad", "confused");

    /**
     * @param nudge a mood caught from a nearby bee, or null. It only seeds events the model decides anyway
     *              (no rule mood), and never anger, so it can colour a remark but cannot escalate.
     */
    public static Plan plan(BeeEvent e, double temperament, Random rng, String nudge) {
        String prompt = prompt(e, rng);
        String rule = RULE_MOOD.get(e.kind());
        boolean rulesDecide = switch (e.kind().tier) {
            case HARD -> true;
            case SOFT -> rng.nextDouble() >= temperament;
            case NONE -> false;
        };
        if (rulesDecide && rule != null) return new Plan(e, prompt, "[" + rule + ":", rule);
        String prefill = nudge != null && CATCHING.contains(nudge) ? "[" + nudge + ":" : null;
        return new Plan(e, prompt, prefill, null);
    }

    private static final Pattern TAG = Pattern.compile("^\\s*\\[([a-z]+):(low|high)]");

    /** @param raw the full model reply including any prefill */
    public static Outcome resolve(Plan plan, String raw) {
        BeeEvent e = plan.event();
        BeeReply parsed = BeeReply.parse(raw);
        String mood = parsed.mood();
        boolean high = parsed.high();
        if (plan.rulesDecide() && !plan.ruleMood().equals(mood)) {
            // malformed continuation of the prefill: keep the rule's mood
            Matcher m = TAG.matcher(raw);
            mood = plan.ruleMood();
            high = m.find() && "high".equals(m.group(2));
        }
        BeeReply reply = new BeeReply(mood, high, parsed.text());

        boolean hostilityAllowed = e.actor() != null && switch (e.kind().tier) {
            case HARD -> plan.rulesDecide();
            case SOFT -> false;
            case NONE -> e.actorHostile();
        };
        boolean friendlyActor = e.actor() != null && !e.actorHostile();

        Behaviour moodBehaviour = switch (mood) {
            case "angry" -> hostilityAllowed ? Behaviour.ANGER_AT_ACTOR : Behaviour.NONE;
            case "happy" -> friendlyActor ? Behaviour.FOLLOW_ACTOR : high ? Behaviour.SPIN : Behaviour.NONE;
            case "loving" -> friendlyActor ? Behaviour.HOVER_NEAR_ACTOR : Behaviour.NONE;
            case "sad" -> Behaviour.GO_HOME;
            case "confused", "curious" -> Behaviour.WANDER;
            default -> Behaviour.NONE;
        };

        ActionLexicon.Action action = ActionLexicon.firstAction(raw);
        if (moodBehaviour == Behaviour.ANGER_AT_ACTOR || action == null) {
            // vanilla-backed anger is never cancelled by a cute action
            return new Outcome(reply, moodBehaviour, null, moodBehaviour, action, plan.rulesDecide());
        }
        Behaviour fromAction = switch (action.primitive()) {
            case STING -> hostilityAllowed ? Behaviour.ANGER_AT_ACTOR : null;
            case SPIN -> Behaviour.SPIN;
            case HOVER_NEAR -> friendlyActor ? Behaviour.HOVER_NEAR_ACTOR : null;
            case GO_TO -> action.target() != null ? Behaviour.GO_TO_BLOCK
                    : friendlyActor ? Behaviour.FOLLOW_ACTOR : null;
        };
        if (fromAction == null) {
            return new Outcome(reply, moodBehaviour, null, moodBehaviour, action, plan.rulesDecide());
        }
        String target = fromAction == Behaviour.GO_TO_BLOCK ? action.target() : null;
        return new Outcome(reply, fromAction, target, moodBehaviour, action, plan.rulesDecide());
    }

    // ---- prompts -------------------------------------------------------------------------------

    private static String prompt(BeeEvent e, Random rng) {
        String a = e.actor() == null ? null : e.actor().toLowerCase(Locale.ROOT);
        String o = e.object() == null ? "flower" : e.object().toLowerCase(Locale.ROOT);
        boolean player = e.actorPlayer(), mob = a != null && !player;
        List<String> options = switch (e.kind()) {
            case HURT -> player ? List.of("*swats at you*", "*hits you*", "*smacks you*")
                    : mob ? List.of("*{A} attacks you*", "*{A} hits you*") : List.of("*something hurts you*");
            case HIVE_BROKEN -> player ? List.of("*breaks your beehive*", "*smashes your hive*")
                    : mob ? List.of("*{A} breaks your hive*") : List.of("*your hive is destroyed*");
            case HONEY_TAKEN -> List.of("*takes honey from your hive*", "*steals your honey*");
            case HONEY_TAKEN_SMOKED -> List.of("*calms the hive with smoke and takes some honey*",
                    "*gently takes honey from your smoky hive*");
            case FLOWER_PLACED -> List.of("*plants {O} next to you*", "*places {O} near you*", "*plants {O} for you*");
            case HIVE_PLACED -> List.of("*places {O} near you*", "*builds you a new home*");
            case FLOWER_OFFERED -> List.of("*holds out {O}*", "*offers you {O}*", "*gives you {O}*");
            case FLOWER_BROKEN -> List.of("*breaks the {o} you were on*", "*picks the {o}*", "*tramples {O}*");
            case CREATURE_NEAR -> player ? List.of("*walks up to you*", "*waves at you*")
                    : e.actorHostile() ? List.of("*{A} walks past you*", "*{A} creeps toward you*",
                            "*{A} comes near your hive*")
                    : List.of("*{A} sits next to you*", "*{A} walks past you*");
            case RAIN -> List.of("*it starts to rain*", "*rain falls on your wings*");
            case NIGHT -> List.of("*the sun goes down*", "*it gets dark*");
            case IDLE -> List.of("*buzzes around*", "*flies over the meadow*");
            // Wordings picked by sampling the 12M model (30 each): crowd -> loving/happy, alone -> sad, meeting -> happy.
            case CROWD -> List.of("*the other bees buzz all around you*", "*flies with your friends*",
                    "*lots of bees fly next to you*");
            case LONELY -> List.of("*flies alone, no other bees around*", "*you can't find any other bees*",
                    "*the other bees are far away*");
            case BEE_MET -> List.of("*another bee flies up to you*", "*a bee lands next to you*",
                    "*a bee bumps into you*", "*another bee buzzes hello*");
        };
        String t = options.get(rng.nextInt(options.size()));
        return t.replace("{A}", a == null ? "something" : article(a))
                .replace("{O}", article(o))
                .replace("{o}", o);
    }

    private static String article(String noun) {
        return ("aeiou".indexOf(noun.charAt(0)) >= 0 ? "an " : "a ") + noun;
    }

    static Tier tierOf(Kind k) {
        return k.tier;
    }
}
