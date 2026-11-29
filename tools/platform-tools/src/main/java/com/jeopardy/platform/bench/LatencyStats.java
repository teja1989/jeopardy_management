package com.jeopardy.platform.bench;

import java.util.Arrays;

/** Latency percentiles over recorded samples in microseconds, by the nearest-rank method (spec 001, FR-012). */
public final class LatencyStats {

    private final long[] sortedMicros;

    public LatencyStats(long[] micros) {
        this.sortedMicros = micros.clone();
        Arrays.sort(this.sortedMicros);
    }

    public int count() {
        return sortedMicros.length;
    }

    /** Nearest-rank percentile in milliseconds; 0 when there are no samples. {@code p} is 0..100. */
    public double percentileMs(double p) {
        if (p < 0 || p > 100) {
            throw new IllegalArgumentException("percentile must be 0..100, got " + p);
        }
        if (sortedMicros.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sortedMicros.length);
        int index = Math.max(0, Math.min(sortedMicros.length - 1, rank - 1));
        return sortedMicros[index] / 1000.0;
    }

    public double maxMs() {
        return sortedMicros.length == 0 ? 0 : sortedMicros[sortedMicros.length - 1] / 1000.0;
    }
}
