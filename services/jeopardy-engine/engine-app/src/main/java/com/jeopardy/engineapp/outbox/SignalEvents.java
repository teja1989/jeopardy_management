package com.jeopardy.engineapp.outbox;

import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CrossOrderSignal;

import java.util.Locale;

/**
 * A cross-order signal as the canonical event the target entity's journey applies (spec 004, FR-033), converted the
 * way Flink's {@code CrossOrderSignalDeserializationSchema} did. The event ID is derived from the outbox message, so a
 * resend after a relay crash is discarded as a duplicate.
 */
public final class SignalEvents {

    public static final String SOURCE_TOPIC = "jeopardy.cross-order.signals";

    private SignalEvents() {
    }

    public static CanonicalEvent toEvent(CrossOrderSignal sig, String outboxId, long nowMs) {
        CanonicalEvent ev = new CanonicalEvent();
        ev.setEventId("xo:" + outboxId);
        ev.setEntityKey(sig.getTargetEntityKey());
        ev.setSourceTopic(SOURCE_TOPIC);
        ev.setDomain("CROSS_ORDER");
        ev.setEventTimeMs(sig.getEventTimeMs() > 0 ? sig.getEventTimeMs() : nowMs);
        ev.setIngestTimeMs(nowMs);
        ev.setFailedTemplateId(sig.getTargetTemplateId());
        ev.setLinkedChangeOrderId(sig.getSourceEntityKey());
        String action = sig.getAction() == null ? "" : sig.getAction().toUpperCase(Locale.ROOT);
        if (action.contains("PAUSE")) {
            ev.setEventType(JourneyEngine.EVENT_CROSS_ORDER_PAUSE);
        } else if (action.contains("RESUME")) {
            ev.setEventType(JourneyEngine.EVENT_CROSS_ORDER_RESUME);
        } else if (action.contains("CANCEL")) {
            ev.setEventType(JourneyEngine.EVENT_CROSS_ORDER_CANCEL);
        } else {
            ev.setEventType("CROSS_ORDER_" + action);
        }
        if (sig.getTargetTemplateId() != null) {
            ev.getDimensions().put("targetTemplateId", sig.getTargetTemplateId());
        }
        if (sig.getReason() != null) {
            ev.getDimensions().put("crossOrderReason", sig.getReason());
        }
        return ev;
    }
}
