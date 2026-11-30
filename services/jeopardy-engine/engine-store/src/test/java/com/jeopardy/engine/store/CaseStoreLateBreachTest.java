package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.store.engine.CaseStore;
import com.mongodb.client.ClientSession;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CaseStoreLateBreachTest extends MongoTestSupport {

    @Test
    @DisplayName("004/FR-046 a breach decided by a late completion is recorded as a BREACHED case, closed at once, never paged")
    void lateCompletionCaseIsAuditedAndClosed() {
        EntityMutation m = new EntityMutation();
        m.setEntityKey("ORD-1:ITM-1");
        m.setMilestoneId("S2");
        m.setMilestoneStatus("COMPLETED");
        m.setMilestoneBreached(true);
        m.setHasJeopardyAlert(true);
        m.setAlertPagingSuppressed(true);
        m.setAlertReasonCode(JourneyEngine.REASON_COMPLETED_AFTER_BREACH);
        m.setCaseId("CASE-ORD-1:ITM-1-S2");
        try (ClientSession s = client.startSession()) {
            new CaseStore(db).apply(s, "ORD-1", List.of(m), new Date());
        }
        Document c = db.getCollection(CaseStore.COLLECTION).find(new Document("_id", "CASE-ORD-1:ITM-1-S2")).first();
        assertThat(c.getString("status")).isEqualTo("CLOSED");
        assertThat(c.getString("severity")).isEqualTo("BREACHED");
        assertThat(c.getString("closeReason")).isEqualTo("COMPLETED_AFTER_BREACH");
        assertThat(c.getBoolean("paged")).isFalse();
    }
}
