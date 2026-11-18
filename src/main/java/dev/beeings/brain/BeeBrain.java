package dev.beeings.brain;

@FunctionalInterface
public interface BeeBrain {
    /** Called off the render/game thread. Returns the raw model reply, e.g. "[happy:high] bzz! flower! *wiggles*". */
    String respond(String prompt);

    /**
     * Reply whose text is forced to start with {@code prefill} (e.g. "[angry:"); returns the full reply
     * including the prefill. Brains that can't seed fake it by swapping in the prefill's mood.
     */
    default String respond(String prompt, String prefill) {
        if (prefill == null) return respond(prompt);
        return prefill + respond(prompt).replaceFirst("^\\s*\\[[a-z]+:", "");
    }
}
