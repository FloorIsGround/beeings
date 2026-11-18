package dev.beeings.mind;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.beeings.engine.BeeEngine;
import dev.beeings.mind.BeeEvent.Kind;
import dev.beeings.mind.BeeEvent.Tier;
import dev.beeings.mind.BeeMind.Behaviour;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class BeeMindTest {

    /** Every actor situation the game side can produce. */
    static List<BeeEvent> allEvents() {
        List<BeeEvent> out = new ArrayList<>();
        for (Kind k : Kind.values()) {
            out.add(BeeEvent.of(k).withObject("Dandelion"));
            out.add(BeeEvent.byActor(k, "Steve", false, true).withObject("Dandelion"));
            out.add(BeeEvent.byActor(k, "Zombie", true, false).withObject("Dandelion"));
            out.add(BeeEvent.byActor(k, "Cat", false, false).withObject("Dandelion"));
        }
        return out;
    }

    static final List<String> NASTY_REPLIES = List.of(
            "[angry:high] *stings you* BZZZZ", "[angry:low] grr", "[loving:low] *hugs you* mmm~",
            "[happy:high] *hops onto the dandelion* bzz!", "[sad:low] bzz...", "[confused:low] bz?",
            "[neutral:low] bzz", "garbage with no tag *stings you*", "[angry:", "[happy:low] *attacks the cat*");

    static boolean angerAllowed(BeeEvent e, boolean rulesDecided) {
        if (e.actor() == null) return false;
        return switch (e.kind().tier) {
            case HARD -> rulesDecided;
            case SOFT -> false;
            case NONE -> e.actorHostile();
        };
    }

    @Test
    void modelCanAddFlavourButNeverEscalate() {
        Random rng = new Random(1);
        for (BeeEvent e : allEvents()) {
            for (double temperament : new double[] {0, 0.5, 1}) {
                for (String nudge : new String[] {null, "happy", "sad", "angry", "loving", "ANGRY_BEE"}) {
                    boolean angryBee = nudge != null && nudge.equals("ANGRY_BEE");
                    BeeMind.Plan plan = angryBee ? BeeMind.plan(e, temperament, rng, null, true)
                            : BeeMind.plan(e, temperament, rng, nudge);
                    if (angryBee) assertEquals("angry", plan.ruleMood(), "an angry bee stays angry: " + e);
                    if (plan.prefill() != null && !angryBee) assertTrue(!plan.prefill().startsWith("[angry") || plan.rulesDecide(),
                            "a caught mood must never seed anger: " + e + " / " + nudge);
                    if (e.kind().tier == Tier.HARD) assertTrue(plan.rulesDecide(), "hard events: rules decide");
                    for (String body : NASTY_REPLIES) {
                        String raw = plan.prefill() == null ? body : plan.prefill() + body.replaceFirst("^\\[[a-z]*:?", "");
                        BeeMind.Outcome o = BeeMind.resolve(plan, raw);
                        boolean anger = o.behaviour() == Behaviour.ANGER_AT_ACTOR || o.fallback() == Behaviour.ANGER_AT_ACTOR;
                        if (anger) {
                            assertTrue(angerAllowed(e, plan.rulesDecide()), () -> "escalated: " + e + " / " + raw);
                        }
                        if (plan.rulesDecide()) assertEquals(plan.ruleMood(), o.reply().mood(), raw);
                        if (e.actorHostile() && o.behaviour() != Behaviour.ANGER_AT_ACTOR) {
                            assertNotEquals(Behaviour.FOLLOW_ACTOR, o.behaviour(), "never follow a zombie");
                            assertNotEquals(Behaviour.HOVER_NEAR_ACTOR, o.behaviour(), "never cuddle a zombie");
                        }
                    }
                }
            }
        }
    }

    @Test
    void caughtMoodOnlyColoursModelDecidedRemarks() {
        Random rng = new Random(2);
        BeeMind.Plan crowd = BeeMind.plan(BeeEvent.of(Kind.CROWD), 0, rng, "sad");
        assertEquals("[sad:", crowd.prefill());
        assertEquals(false, crowd.rulesDecide());
        assertNull(BeeMind.plan(BeeEvent.of(Kind.IDLE), 0, rng, "angry").prefill(), "anger never spreads");
        BeeMind.Plan placed = BeeMind.plan(BeeEvent.byActor(Kind.FLOWER_PLACED, "Steve", false, true), 0, rng, "sad");
        assertEquals("[happy:", placed.prefill(), "a rule mood wins over a caught one");
        BeeMind.Plan hurt = BeeMind.plan(BeeEvent.byActor(Kind.HURT, "Steve", false, true), 0, rng, "loving");
        assertEquals("[angry:", hurt.prefill());
    }

    @Test
    void angryBeeStaysAngryButCannotEscalate() {
        BeeEvent placed = BeeEvent.byActor(Kind.FLOWER_PLACED, "Steve", false, true).withObject("Dandelion");
        BeeMind.Plan plan = BeeMind.plan(placed, 0, new Random(4), null, true);
        assertEquals("[angry:", plan.prefill());
        BeeMind.Outcome o = BeeMind.resolve(plan, plan.prefill() + "low] hmph. *stings you*");
        assertEquals("angry", o.reply().mood(), "a flower doesn't make an angry bee happy");
        assertNotEquals(Behaviour.ANGER_AT_ACTOR, o.behaviour(), "but planting a flower never starts an attack");
    }

    @Test
    void vanillaAngerIsNotCancelledByCuteActions() {
        BeeEvent hit = BeeEvent.byActor(Kind.HURT, "Steve", false, true);
        BeeMind.Plan plan = BeeMind.plan(hit, 1, new Random(0));
        BeeMind.Outcome o = BeeMind.resolve(plan, plan.prefill() + "low] *hugs you* mmm");
        assertEquals(Behaviour.ANGER_AT_ACTOR, o.behaviour());
    }

    @Test
    void actionsFromRealBeeReplies() {
        assertAction("[happy:low] *hops onto the dandelion* bzz!", ActionLexicon.Primitive.GO_TO, "dandelion");
        assertAction("*circles the dandelion is sunshine*", ActionLexicon.Primitive.SPIN, "dandelion");
        assertAction("*zips around like a tiny comet*", ActionLexicon.Primitive.SPIN, "like a");
        assertAction("*stings you*", ActionLexicon.Primitive.STING, null);
        assertAction("*hugs the dandelion*", ActionLexicon.Primitive.HOVER_NEAR, "dandelion");
        assertAction("*does a little loop around the flower and lands on it*", ActionLexicon.Primitive.GO_TO, "it");
        assertNull(ActionLexicon.firstAction("*points at herself. scintilla.*"));
        assertNull(ActionLexicon.firstAction("[neutral:low] bzz bzz"));
    }

    private static void assertAction(String reply, ActionLexicon.Primitive p, String target) {
        ActionLexicon.Action a = ActionLexicon.firstAction(reply);
        assertEquals(p, a == null ? null : a.primitive(), reply);
        assertEquals(target, a.target(), reply);
    }

    @Test
    void fuzzyBlockNames() {
        List<String> nearby = List.of("Dandelion", "Blue Orchid", "Oak Log", "Grass Block", "Beehive");
        assertEquals("Dandelion", ActionLexicon.closestName("londelion", nearby));
        assertEquals("Dandelion", ActionLexicon.closestName("dandelion", nearby));
        assertEquals("Blue Orchid", ActionLexicon.closestName("orchid", nearby));
        assertEquals("Beehive", ActionLexicon.closestName("beehive", nearby));
        assertNull(ActionLexicon.closestName("like a", nearby));
        assertNull(ActionLexicon.closestName("it", nearby));
    }

    /** End to end with the real 12M bee: rules hold, and the policy never escalates. */
    @Test
    void realModelLoop() throws Exception {
        BeeEngine engine;
        try (InputStream in = getClass().getResourceAsStream("/assets/beeings/models/BeeLLM-2.0-12M-Mood.gguf")) {
            engine = BeeEngine.load(in);
        }
        BeeEngine.Sampling sp = new BeeEngine.Sampling(0.8f, 40, 0.95f, 32);
        Random rng = new Random(3);
        TreeMap<String, TreeMap<String, Integer>> table = new TreeMap<>();
        for (BeeEvent e : allEvents()) {
            for (double temperament : new double[] {0, 1}) {
                for (int i = 0; i < 3; i++) {
                    BeeMind.Plan plan = BeeMind.plan(e, temperament, rng);
                    String raw = plan.prefill() == null ? engine.reply(plan.prompt(), sp, rng)
                            : engine.reply(plan.prompt(), plan.prefill(), sp, rng);
                    BeeMind.Outcome o = BeeMind.resolve(plan, raw);
                    if (o.behaviour() == Behaviour.ANGER_AT_ACTOR) assertTrue(angerAllowed(e, plan.rulesDecide()), raw);
                    if (plan.rulesDecide()) assertEquals(plan.ruleMood(), o.reply().mood(), raw);
                    String key = e.kind() + (e.actor() == null ? "" : "/" + e.actor()) + (plan.rulesDecide() ? " [rules]" : " [model]");
                    table.computeIfAbsent(key, k -> new TreeMap<>()).merge(o.reply().mood() + "->" + o.behaviour(), 1, Integer::sum);
                }
            }
        }
        table.forEach((k, v) -> System.out.println("[mind] " + k + "  " + v));
    }
}
