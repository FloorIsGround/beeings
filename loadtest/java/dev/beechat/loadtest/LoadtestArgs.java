package dev.beechat.loadtest;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Scenario arguments, passed as the system property "beechat.loadtest.args": comma-separated k=v pairs. */
public final class LoadtestArgs {
    public final int bees;
    public final String layout;     // "dense" | "spread"
    public final int players;       // fake players near the bees
    public final String model;      // "12m" | "1m" | "stub" (informational; config file drives it)
    public final double goProb;     // chance the timing brain answers with a canned GO_TO_BLOCK reply
    public final boolean rain;      // start rain at the beginning of the measurement window
    public final boolean jfr;       // record JFR during the measurement window
    public final int warmupTicks;   // default 400 (20 s)
    public final int windowTicks;    // default 1200 (60 s)

    private final Map<String, String> raw = new HashMap<>();

    private LoadtestArgs(Map<String, String> raw) {
        this.raw.putAll(raw);
        bees = intOf("bees", 0);
        layout = stringOf("layout", "dense");
        players = intOf("players", 2);
        model = stringOf("model", "stub");
        goProb = raw.containsKey("actions") ? Double.parseDouble(raw.get("actions")) : 0.0;
        rain = boolOf("rain", false);
        jfr = boolOf("jfr", false);
        warmupTicks = intOf("warmup", 400);
        windowTicks = intOf("window", 1200);
    }

    static LoadtestArgs parse(String property) {
        Map<String, String> raw = new HashMap<>();
        if (property != null && !property.isBlank()) {
            for (String pair : property.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) raw.put(pair.substring(0, eq).strip(), pair.substring(eq + 1).strip());
                else if (!pair.isBlank()) raw.put(pair.strip(), "true");
            }
        }
        return new LoadtestArgs(raw);
    }

    private int intOf(String key, int fallback) {
        try {
            return raw.containsKey(key) ? Integer.parseInt(raw.get(key)) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private boolean boolOf(String key, boolean fallback) {
        if (!raw.containsKey(key)) return fallback;
        String value = raw.get(key).strip().toLowerCase(Locale.ROOT);
        return value.equals("1") || value.equals("true") || value.equals("yes") || value.equals("on");
    }

    private String stringOf(String key, String fallback) {
        return raw.getOrDefault(key, fallback).toLowerCase(Locale.ROOT);
    }

    public String describe() {
        return "bees=" + bees + ",layout=" + layout + ",players=" + players + ",model=" + model
                + ",actions=" + goProb + ",rain=" + rain + ",jfr=" + jfr
                + ",warmupTicks=" + warmupTicks + ",windowTicks=" + windowTicks;
    }
}
