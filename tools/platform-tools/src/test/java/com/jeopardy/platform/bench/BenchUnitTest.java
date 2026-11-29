package com.jeopardy.platform.bench;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BenchUnitTest {

    private static final String URI = "mongodb://bench-user:Sup3rS3cret@db1.example.internal:27017,db2.example.internal:27017/?replicaSet=rs0";

    @Test
    @DisplayName("001/FR-012 nearest-rank percentiles in milliseconds")
    void percentilesUseNearestRank() {
        long[] micros = new long[100];
        for (int i = 0; i < 100; i++) {
            micros[i] = (i + 1) * 1000L; // 1 ms .. 100 ms, shuffled order should not matter
        }
        java.util.Collections.shuffle(java.util.Arrays.asList(micros));
        LatencyStats s = new LatencyStats(micros);
        assertThat(s.percentileMs(50)).isEqualTo(50.0);
        assertThat(s.percentileMs(95)).isEqualTo(95.0);
        assertThat(s.percentileMs(99)).isEqualTo(99.0);
        assertThat(s.maxMs()).isEqualTo(100.0);
        assertThat(new LatencyStats(new long[0]).percentileMs(99)).isZero();
        assertThat(new LatencyStats(new long[] {7000}).percentileMs(99)).isEqualTo(7.0);
    }

    @Test
    @DisplayName("001/FR-011 settings come from flags, then BENCH_* environment variables, then defaults")
    void settingsResolveFlagsThenEnvironmentThenDefaults() {
        Map<String, String> env = Map.of("MONGODB_URI", URI, "BENCH_THREADS", "8", "BENCH_RATE", "500");
        BenchConfig c = BenchConfig.from(Map.of("rate", "900", "duplicate-ratio", "0.2"), env::get);
        assertThat(c.threads()).isEqualTo(8);
        assertThat(c.targetRate()).isEqualTo(900);
        assertThat(c.duplicateRatio()).isEqualTo(0.2);
        assertThat(c.database()).isEqualTo("jeopardy_bench");
        assertThat(c.durationSeconds()).isEqualTo(60);
        assertThat(c.p99BudgetMs()).isEqualTo(50);
    }

    @Test
    @DisplayName("001/FR-014 refuses any database whose name does not end in _bench")
    void refusesNonBenchDatabase() {
        Map<String, String> env = Map.of("MONGODB_URI", URI);
        for (String db : List.of("jeopardy", "jeopardy_bench_prod", "admin", "x_bench; drop", "a.b_bench")) {
            assertThatThrownBy(() -> BenchConfig.from(Map.of("database", db), env::get))
                    .as(db).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(BenchConfig.from(Map.of("database", "team1_bench"), env::get).database()).isEqualTo("team1_bench");
    }

    @Test
    @DisplayName("001/FR-016 the connection string is never part of the printed settings or the report")
    void connectionStringIsNeverPrinted() {
        BenchConfig c = BenchConfig.from(Map.of(), Map.of("MONGODB_URI", URI)::get);
        assertThat(c.toString()).doesNotContain("Sup3rS3cret").doesNotContain("bench-user").doesNotContain("example.internal");
        BenchReport r = new BenchReport(c.toString(), 2, 10, 250, 250, 2500, 0, 0, 0, 0, 1, 2, 3, 4,
                true, 2500, List.of(), BenchReport.PASS, List.of());
        assertThat(r.toJsonLine()).doesNotContain("Sup3rS3cret").doesNotContain("bench-user");
        assertThat(r.toSummary()).doesNotContain("Sup3rS3cret");
    }

    @Test
    @DisplayName("001/FR-016 a missing MONGODB_URI is a clear error and the URI cannot be passed as a flag")
    void uriOnlyFromEnvironment() {
        assertThatThrownBy(() -> BenchConfig.from(Map.of("uri", URI), Map.<String, String>of()::get))
                .hasMessageContaining("MONGODB_URI");
    }

    @Test
    @DisplayName("001/FR-013 exit codes: 0 pass, 1 threshold or interrupted, 3 consistency")
    void exitCodes() {
        assertThat(report(BenchReport.PASS).exitCode()).isZero();
        assertThat(report(BenchReport.FAIL).exitCode()).isEqualTo(1);
        assertThat(report(BenchReport.INTERRUPTED).exitCode()).isEqualTo(1);
        assertThat(report(BenchReport.CONSISTENCY_FAILED).exitCode()).isEqualTo(3);
    }

    @Test
    @DisplayName("001/FR-011 rejects out-of-range settings with the setting's name")
    void rejectsOutOfRange() {
        Map<String, String> env = Map.of("MONGODB_URI", URI);
        assertThatThrownBy(() -> BenchConfig.from(Map.of("threads", "0"), env::get)).hasMessageContaining("threads");
        assertThatThrownBy(() -> BenchConfig.from(Map.of("duplicate-ratio", "0.9"), env::get)).hasMessageContaining("duplicate-ratio");
        assertThatThrownBy(() -> BenchConfig.from(Map.of("rate", "fast"), env::get)).hasMessageContaining("rate");
    }

    private static BenchReport report(String verdict) {
        return new BenchReport("s", 1, 1, 1, 1, 1, 0, 0, 0, 0, 1, 1, 1, 1, true, 1, List.of(), verdict, List.of());
    }
}
