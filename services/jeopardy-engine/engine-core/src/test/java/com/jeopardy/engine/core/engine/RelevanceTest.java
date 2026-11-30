package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.model.CanonicalEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 003/FR-019: what the journey path needs, by rule. The whole-scenario proof is RelevanceEquivalenceTest. */
class RelevanceTest {

    private static final Relevance R = Relevance.of(CompiledBlueprintRegistry.parse(
            EngineFixtures.buildTestBundle(1, "Fraud", "3m", "10m", "2h", "3m", "10m", "12h")));

    private static CanonicalEvent ev(String topic, String type) {
        CanonicalEvent e = new CanonicalEvent();
        e.setEntityKey("ORD-1");
        e.setSourceTopic(topic);
        e.setEventType(type);
        return e;
    }

    @Test
    @DisplayName("003/FR-019 start, complete and fail triggers of any template are needed; a task no workflow tracks is not")
    void triggers() {
        assertThat(R.why(ev("domain.fraud.events", "FRAUD_CHECK_STARTED"))).isEqualTo(Relevance.Reason.TRIGGER);
        assertThat(R.why(ev("domain.payment.events", "PAYMENT_AUTH_CAPTURED"))).isEqualTo(Relevance.Reason.TRIGGER);
        assertThat(R.why(ev("domain.fraud.events", "FRAUD_CHECK_REJECTED"))).as("fail trigger").isEqualTo(Relevance.Reason.TRIGGER);
        assertThat(R.why(ev("domain.fraud.events", "FRAUD_CHECK_NOTE_ADDED"))).isEqualTo(Relevance.Reason.NONE);
        assertThat(R.why(ev("domain.payment.events", "FRAUD_CHECK_STARTED"))).as("right type, wrong topic").isEqualTo(Relevance.Reason.NONE);
        assertThat(Relevance.Reason.NONE.relevant()).isFalse();
    }

    @Test
    @DisplayName("003/FR-019 fallouts from any task, failures, cancellations and process start/end are needed whatever the workflow says")
    void alwaysNeeded() {
        CanonicalEvent fallout = ev("flowable.fallout.events", "FALLOUT_OPENED");
        fallout.setActivityId("task_reserve_inventory"); // a task no workflow tracks
        fallout.setFalloutOverlay(true);
        assertThat(R.why(fallout)).isEqualTo(Relevance.Reason.FALLOUT);
        CanonicalEvent failure = ev("flowable.activity.events", "JOB_EXECUTION_FAILURE");
        failure.setDomainException(true);
        assertThat(R.why(failure)).isEqualTo(Relevance.Reason.FAILURE);
        CanonicalEvent cancel = ev("domain.order.events", "ORDER_CANCELLED");
        cancel.setLifecycleCancel(true);
        assertThat(R.why(cancel)).isEqualTo(Relevance.Reason.CANCEL);
        assertThat(R.why(ev("flowable.activity.events", "PROCESS_STARTED"))).isEqualTo(Relevance.Reason.PROCESS);
        assertThat(R.why(ev("flowable.activity.events", "process_completed"))).isEqualTo(Relevance.Reason.PROCESS);
    }

    @Test
    @DisplayName("003/FR-051 the verdict names every step whose start or complete trigger matched; a fail trigger or an untracked task names none")
    void stepsMatched() {
        assertThat(R.judge(ev("domain.payment.events", "PAYMENT_AUTH_CAPTURED")).steps()).containsExactly("TMPL_PAYMENT_AUTH|COMPLETE");
        assertThat(R.judge(ev("domain.fraud.events", "FRAUD_CHECK_STARTED")).steps()).containsExactly("TMPL_FRAUD_CHECK|START");
        // one event starting and completing the same step counts for both
        assertThat(R.judge(ev("domain.order.events", "ORDER_SUBMITTED")).steps())
                .containsExactlyInAnyOrder("TMPL_ORDER_RECEIVED|START", "TMPL_ORDER_RECEIVED|COMPLETE");
        Relevance.Verdict fail = R.judge(ev("domain.fraud.events", "FRAUD_CHECK_REJECTED"));
        assertThat(fail.reason()).isEqualTo(Relevance.Reason.TRIGGER);
        assertThat(fail.steps()).isEmpty();
        assertThat(R.judge(ev("domain.fraud.events", "FRAUD_CHECK_NOTE_ADDED")).steps()).isEmpty();
    }

    @Test
    @DisplayName("003/FR-019 with no workflow loaded nothing is dropped")
    void failsOpen() {
        Relevance none = Relevance.of(CompiledBlueprintRegistry.empty());
        assertThat(none.triggerCount()).isZero();
        assertThat(none.why(ev("domain.fraud.events", "ANYTHING"))).isEqualTo(Relevance.Reason.NO_CONFIG);
        assertThat(Relevance.of(null).why(ev("x", "y")).relevant()).isTrue();
    }
}
