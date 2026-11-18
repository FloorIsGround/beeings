package dev.beechat.mind;

/**
 * Something a bee noticed, described with game-agnostic names so it can become a prompt.
 *
 * @param kind         what happened
 * @param actor        display name of who did it ("Zombie", "Steve"), or null
 * @param actorHostile whether the actor is a hostile mob (monster); players are never hostile here
 * @param actorPlayer  whether the actor is a player
 * @param object       display name of the block/item involved ("Dandelion", "Beehive"), or null
 */
public record BeeEvent(Kind kind, String actor, boolean actorHostile, boolean actorPlayer, String object) {

    public enum Kind {
        // Hard: vanilla already angers bees for these, rules always decide.
        HURT(Tier.HARD),
        HIVE_BROKEN(Tier.HARD),
        HONEY_TAKEN(Tier.HARD),
        // Soft: rules have an opinion, the model may override it (temperament), never into hostility.
        FLOWER_PLACED(Tier.SOFT),
        HIVE_PLACED(Tier.SOFT),
        FLOWER_OFFERED(Tier.SOFT),
        FLOWER_BROKEN(Tier.SOFT),
        HONEY_TAKEN_SMOKED(Tier.SOFT),
        // No rule: the model decides; hostility only toward hostile actors.
        CREATURE_NEAR(Tier.NONE),
        RAIN(Tier.NONE),
        NIGHT(Tier.NONE),
        IDLE(Tier.NONE),
        // Social: idle remarks shaped by the bees around this one, and two bees meeting.
        CROWD(Tier.NONE),
        LONELY(Tier.NONE),
        BEE_MET(Tier.NONE);

        public final Tier tier;

        Kind(Tier tier) {
            this.tier = tier;
        }
    }

    public enum Tier { HARD, SOFT, NONE }

    public static BeeEvent of(Kind kind) {
        return new BeeEvent(kind, null, false, false, null);
    }

    public static BeeEvent byActor(Kind kind, String actor, boolean hostile, boolean player) {
        return new BeeEvent(kind, actor, hostile && !player, player, null);
    }

    public BeeEvent withObject(String objectName) {
        return new BeeEvent(kind, actor, actorHostile, actorPlayer, objectName);
    }
}
