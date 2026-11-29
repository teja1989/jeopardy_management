package com.jeopardy.platform.bench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of one benchmark run (spec 001, FR-012, FR-013, FR-015). Never contains the connection string.
 *
 * @param verdict PASS, FAIL, CONSISTENCY_FAILED or INTERRUPTED
 */
public record BenchReport(
        String settings,
        int hosts,
        double measuredSeconds,
        int targetRate,
        double achievedRate,
        long committed,
        long duplicatesSkipped,
        long transientRetries,
        long casRetries,
        long errors,
        double p50Ms,
        double p95Ms,
        double p99Ms,
        double maxMs,
        boolean consistencyPassed,
        long eventsStored,
        List<String> consistencyProblems,
        String verdict,
        List<String> failures) {

    public static final String PASS = "PASS";
    public static final String FAIL = "FAIL";
    public static final String CONSISTENCY_FAILED = "CONSISTENCY_FAILED";
    public static final String INTERRUPTED = "INTERRUPTED";

    private static final ObjectMapper JSON = new ObjectMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    /** Process exit code: 0 pass, 1 a threshold failed or interrupted, 3 consistency check failed. */
    public int exitCode() {
        return switch (verdict) {
            case PASS -> 0;
            case CONSISTENCY_FAILED -> 3;
            default -> 1;
        };
    }

    public String toJsonLine() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tool", "jeopardy-mongo-latency-bench");
        m.put("verdict", verdict);
        m.put("failures", failures);
        m.put("settings", settings);
        m.put("hosts", hosts);
        m.put("measuredSeconds", round(measuredSeconds));
        m.put("targetRate", targetRate);
        m.put("achievedRate", round(achievedRate));
        m.put("committed", committed);
        m.put("duplicatesSkipped", duplicatesSkipped);
        m.put("transientRetries", transientRetries);
        m.put("casRetries", casRetries);
        m.put("errors", errors);
        m.put("latencyMs", Map.of("p50", round(p50Ms), "p95", round(p95Ms), "p99", round(p99Ms), "max", round(maxMs)));
        m.put("consistency", Map.of("passed", consistencyPassed, "eventsStored", eventsStored,
                "problems", consistencyProblems));
        try {
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public String toSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Jeopardy MongoDB latency benchmark: ").append(verdict).append('\n');
        sb.append(String.format("  rate      %.1f/s achieved of %d/s target over %.1fs%n", achievedRate, targetRate, measuredSeconds));
        sb.append(String.format("  latency   p50 %.1f ms · p95 %.1f ms · p99 %.1f ms · max %.1f ms%n", p50Ms, p95Ms, p99Ms, maxMs));
        sb.append(String.format("  counts    %d committed · %d duplicates skipped · %d transient retries · %d version retries · %d errors%n",
                committed, duplicatesSkipped, transientRetries, casRetries, errors));
        sb.append("  check     ").append(consistencyPassed ? "consistent" : "INCONSISTENT")
                .append(" (").append(eventsStored).append(" events stored)\n");
        for (String p : consistencyProblems) {
            sb.append("            ").append(p).append('\n');
        }
        for (String f : failures) {
            sb.append("  failed    ").append(f).append('\n');
        }
        sb.append("  settings  ").append(settings).append('\n');
        return sb.toString();
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
