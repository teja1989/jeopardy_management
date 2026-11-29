package com.jeopardy.platform.bench;

import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Benchmark settings (spec 001, FR-011, FR-014, FR-016).
 *
 * <p>Each setting comes from {@code --name=value} or the environment variable {@code BENCH_NAME}; flags win.
 * The connection string is read only from {@code MONGODB_URI} and never from a flag, so it can't leak through a
 * process list or a Cloud Foundry task command. It is deliberately left out of {@link #toString()}.
 */
public record BenchConfig(
        String mongoUri,
        String database,
        int threads,
        int durationSeconds,
        int warmupSeconds,
        int targetRate,
        int journeys,
        int eventBytes,
        double duplicateRatio,
        long p99BudgetMs,
        boolean cleanup,
        long seed) {

    private static final Pattern DB_NAME = Pattern.compile("^[A-Za-z0-9_-]{1,57}_bench$");

    public BenchConfig {
        if (mongoUri == null || mongoUri.isBlank()) {
            throw new IllegalArgumentException("MONGODB_URI is not set. Provide the connection string through the environment.");
        }
        if (database == null || !DB_NAME.matcher(database).matches()) {
            throw new IllegalArgumentException("Database name must end in \"_bench\" (letters, digits, - and _ only), got \""
                    + database + "\". The benchmark refuses to write to any other database.");
        }
        requireRange("threads", threads, 1, 512);
        requireRange("duration", durationSeconds, 1, 86_400);
        requireRange("warmup", warmupSeconds, 0, 3_600);
        requireRange("rate", targetRate, 1, 1_000_000);
        requireRange("journeys", journeys, 1, 10_000_000);
        requireRange("event-bytes", eventBytes, 0, 1_048_576);
        if (duplicateRatio < 0 || duplicateRatio > 0.5) {
            throw new IllegalArgumentException("duplicate-ratio must be between 0 and 0.5, got " + duplicateRatio);
        }
        if (p99BudgetMs < 0) {
            throw new IllegalArgumentException("p99-budget-ms must be 0 or more, got " + p99BudgetMs);
        }
    }

    public static BenchConfig from(Map<String, String> flags, Function<String, String> env) {
        Function<String, String> get = name -> {
            String v = flags.get(name);
            if (v == null) {
                v = env.apply("BENCH_" + name.toUpperCase(Locale.ROOT).replace('-', '_'));
            }
            return v == null || v.isBlank() ? null : v.trim();
        };
        return new BenchConfig(
                env.apply("MONGODB_URI"),
                orDefault(get.apply("database"), "jeopardy_bench"),
                intOf(get, "threads", 32),
                intOf(get, "duration", 60),
                intOf(get, "warmup", 10),
                intOf(get, "rate", 250),
                intOf(get, "journeys", 50_000),
                intOf(get, "event-bytes", 1024),
                doubleOf(get, "duplicate-ratio", 0.01),
                (long) intOf(get, "p99-budget-ms", 50),
                Boolean.parseBoolean(orDefault(get.apply("cleanup"), "false")),
                (long) intOf(get, "seed", 42));
    }

    /** Log-safe description: every setting except the connection string. */
    @Override
    public String toString() {
        return "BenchConfig[database=" + database + ", threads=" + threads + ", duration=" + durationSeconds
                + "s, warmup=" + warmupSeconds + "s, rate=" + targetRate + "/s, journeys=" + journeys
                + ", eventBytes=" + eventBytes + ", duplicateRatio=" + duplicateRatio
                + ", p99BudgetMs=" + p99BudgetMs + ", cleanup=" + cleanup + ", seed=" + seed + "]";
    }

    private static void requireRange(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max + ", got " + value);
        }
    }

    private static int intOf(Function<String, String> get, String name, int def) {
        String v = get.apply(name);
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, got \"" + v + "\"");
        }
    }

    private static double doubleOf(Function<String, String> get, String name, double def) {
        String v = get.apply(name);
        if (v == null) {
            return def;
        }
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number, got \"" + v + "\"");
        }
    }

    private static String orDefault(String v, String def) {
        return v == null ? def : v;
    }
}
