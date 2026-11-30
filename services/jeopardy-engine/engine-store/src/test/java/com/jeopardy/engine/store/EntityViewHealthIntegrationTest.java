package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.store.engine.EntityViewStore;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 004/FR-049: the order and milestone health stored on entity views, and added to views stored before it existed. */
class EntityViewHealthIntegrationTest extends MongoTestSupport {

    private static EntityState.MilestoneState ms(String id, int seq, String status) {
        EntityState.MilestoneState m = new EntityState.MilestoneState();
        m.setMilestoneId(id);
        m.setTemplateId("TMPL_" + id);
        m.setDisplayName(id);
        m.setSequenceNo(seq);
        m.setStatus(status);
        return m;
    }

    @Test
    @DisplayName("004/FR-049 views get the order's and each milestone's health; a fallout does not change it; old views are given it and keep their journey role")
    void healthOnViews() {
        EntityState s = new EntityState();
        s.setEntityKey("ORD-H:ITM-1");
        s.setEntityLevel("ORDER_ITEM");
        s.setEntityStatus("IN_FALLOUT");
        s.setHasActiveFallout(true);
        s.setLastEventTimeMs(1_800_000_000_000L);
        s.getMilestones().put("S1", ms("S1", 1, "COMPLETED"));
        EntityState.MilestoneState s2 = ms("S2", 2, "IN_FALLOUT");
        s2.setRiskLevel("WARNING");
        s.getMilestones().put("S2", s2);
        s.getMilestones().put("S3", ms("S3", 3, "PENDING"));
        db.getCollection("journeys").insertOne(new Document("_id", "ORD-H").append("version", 1L)
                .append("createdAt", new java.util.Date()).append("updatedAt", new java.util.Date()).append("entities",
                List.of(new Document("entityKey", "ORD-H:ITM-1").append("state", StoreCodec.toDocument(s)))));
        // a view written before 004/FR-049: no health, but a journey role the journey document does not hold
        db.getCollection("entity_views").insertOne(new Document("_id", "ORD-H:ITM-1").append("journeyKey", "ORD-H")
                .append("status", "IN_FALLOUT").append("journeyRole", "ANCHOR")
                .append("createdAt", new java.util.Date()).append("updatedAt", new java.util.Date()));

        assertThat(EntityViewStore.rebuild(db)).as("health added, then the order's health stamped").isEqualTo(2);
        Document v = db.getCollection("entity_views").find(new Document("_id", "ORD-H:ITM-1")).first();
        assertThat(v.getString("health")).as("in fallout, but its SLA says at risk").isEqualTo("AT_RISK");
        assertThat(v.getString("orderHealth")).isEqualTo("AT_RISK");
        assertThat(v.getList("milestones", Document.class)).extracting(m -> m.getString("health"))
                .containsExactly("COMPLETED", "AT_RISK", "NOT_STARTED");
        assertThat(v.getString("journeyRole")).as("kept").isEqualTo("ANCHOR");

        assertThat(EntityViewStore.rebuild(db)).as("nothing left to do").isZero();
    }

    @Test
    @DisplayName("004/FR-049 a running order with a step finished late stays breached; an older view showing it on track is corrected")
    void missedSlaKeepsTheOrderBreached() {
        EntityState s = new EntityState();
        s.setEntityKey("ORD-L");
        s.setEntityLevel("ORDER");
        s.setEntityStatus("IN_PROGRESS");
        s.setLastEventTimeMs(1_800_000_000_000L);
        EntityState.MilestoneState late = ms("S1", 1, "COMPLETED");
        late.setBreached(true); // passed its breach deadline, then finished
        s.getMilestones().put("S1", late);
        s.getMilestones().put("S2", ms("S2", 2, "IN_PROGRESS"));
        db.getCollection("journeys").insertOne(new Document("_id", "ORD-L").append("version", 1L)
                .append("createdAt", new java.util.Date()).append("updatedAt", new java.util.Date()).append("entities",
                List.of(new Document("entityKey", "ORD-L").append("state", StoreCodec.toDocument(s)))));
        // stored by the rule before: on track although a step finished late
        db.getCollection("entity_views").insertOne(new Document("_id", "ORD-L").append("journeyKey", "ORD-L")
                .append("status", "IN_PROGRESS").append("health", "ON_TRACK").append("breachedLate", true)
                .append("createdAt", new java.util.Date()).append("updatedAt", new java.util.Date()));

        // another record of the same order, already closed and on time, gets the order's health too
        db.getCollection("entity_views").insertOne(new Document("_id", "ORD-L:ITM-9").append("journeyKey", "ORD-L")
                .append("status", "COMPLETED").append("health", "COMPLETED").append("closedAt", new java.util.Date())
                .append("createdAt", new java.util.Date()).append("updatedAt", new java.util.Date()));

        assertThat(EntityViewStore.rebuild(db)).as("ORD-L corrected; both records stamped").isEqualTo(3);
        Document v = db.getCollection("entity_views").find(new Document("_id", "ORD-L")).first();
        assertThat(v.getString("health")).as("in progress, SLA breached").isEqualTo("BREACHED");
        assertThat(db.getCollection("entity_views").distinct("orderHealth", new Document("journeyKey", "ORD-L"), String.class))
                .as("one value on every record of the order").containsExactly("BREACHED");
        assertThat(v.getList("milestones", Document.class)).extracting(m -> m.getString("health"))
                .containsExactly("COMPLETED", "ON_TRACK");
        assertThat(EntityViewStore.rebuild(db)).as("nothing left to do").isZero();
    }
}
