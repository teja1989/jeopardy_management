package com.jeopardy.engine.core.engine;

import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;

import java.util.List;
import java.util.SortedSet;

/**
 * What one input (event or timer) produced (spec 002, FR-005).
 *
 * @param mutations         entity and milestone changes, in emission order (become MongoDB writes, outbox
 *                          messages and analytics rows)
 * @param signals           cross-order signals for other journeys (re-published by the caller)
 * @param timersRegistered  deadlines registered by this input
 * @param timersDeleted     deadlines deleted by this input
 * @param stateChanged      whether the entity state was written (false means nothing to persist)
 */
public record EngineResult(
        List<EntityMutation> mutations,
        List<CrossOrderSignal> signals,
        SortedSet<Long> timersRegistered,
        SortedSet<Long> timersDeleted,
        boolean stateChanged) {
}
