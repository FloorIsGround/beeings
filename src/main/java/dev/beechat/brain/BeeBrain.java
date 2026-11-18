package dev.beechat.brain;

@FunctionalInterface
public interface BeeBrain {
    /** Called off the render/game thread. Returns the raw model reply, e.g. "[happy:high] bzz! flower! *wiggles*". */
    String respond(String prompt);
}
