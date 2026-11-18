package dev.beeings.brain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BeeReplyTest {
    @Test
    void parsesHighMoodAndCompactsWhitespace() {
        assertEquals(new BeeReply("happy", true, "bzz! flower! *wiggles*"),
                BeeReply.parse(" \n[happy:high]  bzz!\n flower!\t*wiggles*  "));
    }

    @Test
    void acceptsUnfamiliarLowercaseMood() {
        assertEquals(new BeeReply("puzzled", false, "bzz?"), BeeReply.parse("[puzzled:low] bzz?"));
    }

    @Test
    void defaultsToNeutralWithoutAValidLeadingTag() {
        for (String text : new String[]{"bzz", "[happy:medium] bzz", "[Happy:low] bzz", "bzz [happy:high]"}) {
            assertEquals(new BeeReply("neutral", false, text), BeeReply.parse(text));
        }
    }

    @Test
    void leavesEmptyRepliesEmpty() {
        assertEquals(new BeeReply("neutral", false, ""), BeeReply.parse(null));
        assertEquals(new BeeReply("sleepy", false, ""), BeeReply.parse("[sleepy:low]  "));
    }

    @Test
    void truncatesAtAWordBoundary() {
        String prefix = "buzz ".repeat(11).stripTrailing();
        assertEquals(prefix + "…", BeeReply.parse(prefix + " sunflower").text());
        String exact = "x".repeat(59);
        assertEquals(exact + "…", BeeReply.parse(exact + " buzz").text());
    }

    @Test
    void preservesExactlySixtyCodePointsAndCutsLongWordsSafely() {
        String bee = "🐝";
        assertEquals(bee.repeat(60), BeeReply.parse(bee.repeat(60)).text());
        assertEquals(bee.repeat(59) + "…", BeeReply.parse(bee.repeat(61)).text());
    }
}
