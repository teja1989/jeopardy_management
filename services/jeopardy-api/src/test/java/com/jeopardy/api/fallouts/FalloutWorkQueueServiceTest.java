package com.jeopardy.api.fallouts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

class FalloutWorkQueueServiceTest {

    @Test
    void defaultsToOpenFalloutsAndRejectsUnknownStatus() {
        assertThat(FalloutWorkQueueService.parseStatus(null)).isEqualTo(FalloutWorkQueueService.StatusGroup.OPEN);
        assertThat(FalloutWorkQueueService.parseStatus("resolved")).isEqualTo(FalloutWorkQueueService.StatusGroup.RESOLVED);
        assertThatThrownBy(() -> FalloutWorkQueueService.parseStatus("closed")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void filterValuesAreAllowListedNotEscaped() {
        assertThat(FalloutWorkQueueService.safeValue("PARTNER_OPS_L2", "queue")).isEqualTo("PARTNER_OPS_L2");
        assertThat(FalloutWorkQueueService.safeValue("ALL", "queue")).isNull();
        assertThatThrownBy(() -> FalloutWorkQueueService.safeValue("x';drop table", "queue"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FalloutWorkQueueService.safeSearch("%' OR 1=1 --"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(FalloutWorkQueueService.parseRole("companion")).isEqualTo("COMPANION");
        assertThat(FalloutWorkQueueService.parseRole("ALL")).isNull();
    }

    @Test
    void whereClauseExcludesCoalescedRowsAndBindsEveryFilter() {
        var q = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.OPEN, "PARTNER_OPS_L2",
                "PARTNER_API_503", "COMPANION", "INTERNAL_PROMO_PROVISIONING", "INS-77", true, 50, 0);
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = FalloutWorkQueueRepository.whereClause(q, params, true, true);

        assertThat(where).contains("NOT LIKE 'COALESCED_TO_BPMN:%'");
        assertThat(where).contains("f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')");
        assertThat(where).doesNotContain("PARTNER_OPS_L2").doesNotContain("INS-77"); // values are bound, not inlined
        assertThat(params.getValue("queue")).isEqualTo("PARTNER_OPS_L2");
        assertThat(params.getValue("search")).isEqualTo("%INS-77%");
        assertThat(params.getValue("journeyRole")).isEqualTo("COMPANION");
    }
}
