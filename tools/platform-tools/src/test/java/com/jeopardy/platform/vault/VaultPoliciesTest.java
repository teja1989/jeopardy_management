package com.jeopardy.platform.vault;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** Spec 001, FR-040: each app's Vault policy grants only read, only on its own paths. */
class VaultPoliciesTest {

    private static final Path DIR = Path.of("../../deploy/vault/policies");
    private static final Pattern BLOCK = Pattern.compile(
            "path\\s+\"([^\"]+)\"\\s*\\{\\s*capabilities\\s*=\\s*\\[([^\\]]*)]\\s*}", Pattern.MULTILINE);

    private static final Map<String, Set<String>> EXPECTED = Map.of(
            "jeopardy-event-processor", Set.of("secret/data/jeopardy/ENV/kafka", "secret/data/jeopardy/ENV/clickhouse",
                    "secret/data/jeopardy/ENV/event-processor"),
            "jeopardy-engine", Set.of("secret/data/jeopardy/ENV/kafka", "secret/data/jeopardy/ENV/clickhouse",
                    "secret/data/jeopardy/ENV/engine"),
            "jeopardy-console", Set.of("secret/data/jeopardy/ENV/kafka", "secret/data/jeopardy/ENV/clickhouse",
                    "secret/data/jeopardy/ENV/console"));

    static Map<String, List<String>> parse(String hcl) {
        String noComments = hcl.replaceAll("(?m)^\\s*#.*$", "");
        Map<String, List<String>> out = new LinkedHashMap<>();
        Matcher m = BLOCK.matcher(noComments);
        int consumed = 0;
        while (m.find()) {
            out.put(m.group(1), List.of(m.group(2).replace("\"", "").replace(" ", "").split(",")));
            consumed++;
        }
        // Anything we could not parse as a path block is a reason to fail, not to ignore.
        long pathWords = Pattern.compile("\\bpath\\b").matcher(noComments).results().count();
        assertThat(consumed).as("every path block parsed").isEqualTo((int) pathWords);
        return out;
    }

    @Test
    @DisplayName("001/FR-040 each app's policy grants only read, exactly on its own documented paths")
    void policiesAreLeastPrivilege() throws Exception {
        for (Map.Entry<String, Set<String>> e : EXPECTED.entrySet()) {
            Map<String, List<String>> policy = parse(Files.readString(DIR.resolve(e.getKey() + ".hcl")));
            assertThat(policy.keySet()).as(e.getKey()).containsExactlyInAnyOrderElementsOf(e.getValue());
            policy.forEach((path, caps) -> {
                assertThat(caps).as(e.getKey() + " " + path).containsExactly("read");
                assertThat(path).doesNotContain("*").doesNotContain("+");
            });
        }
        try (var files = Files.list(DIR)) {
            assertThat(files.map(p -> p.getFileName().toString().replace(".hcl", "")).toList())
                    .containsExactlyInAnyOrderElementsOf(EXPECTED.keySet());
        }
    }

    @Test
    @DisplayName("001/FR-040 the event processor and engine cannot read the console's Teams and SSO secrets")
    void onlyTheConsoleReadsConsoleSecrets() throws Exception {
        for (String app : List.of("jeopardy-event-processor", "jeopardy-engine")) {
            Map<String, List<String>> policy = parse(Files.readString(DIR.resolve(app + ".hcl")));
            assertThat(policy.keySet()).noneMatch(p -> p.endsWith("/console"));
        }
    }

    @Test
    @DisplayName("001/FR-040 the parser rejects a policy it cannot fully read, so a typo can't hide a grant")
    void parserIsStrict() {
        String sneaky = "path \"secret/data/jeopardy/ENV/kafka\" { capabilities = [\"read\"] }\n"
                + "path \"secret/data/*\" { capabilities = [\"read\", \"list\"] policy = \"write\" }";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> parse(sneaky)).isInstanceOf(AssertionError.class);
    }
}
