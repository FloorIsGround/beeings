package dev.beechat.loadtest;

import java.util.ArrayList;
import java.util.List;

/** Minimal statistics helpers for the load-test results. */
final class Stats {
    private Stats() {
    }

    static double mean(List<Long> values) {
        return values.stream().mapToLong(Long::longValue).average().orElse(0);
    }

    static double percentile(List<Long> values, double quantile) {
        if (values.isEmpty()) return 0;
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compare);
        int index = (int) Math.min(sorted.size() - 1, Math.round(quantile * (sorted.size() - 1)));
        return sorted.get(index);
    }

    static double max(List<Long> values) {
        return values.stream().mapToLong(Long::longValue).max().orElse(0);
    }
}
