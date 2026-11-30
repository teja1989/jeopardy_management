package com.jeopardy.engine.store;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineResult;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.engine.TimerTable;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;
import com.jeopardy.engine.store.JourneyStore.JourneyDocument;
import com.jeopardy.engine.store.JourneyStore.VersionConflictException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;

import java.util.Date;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Applies one engine input to MongoDB atomically (spec 002, FR-029): one multi-document transaction (majority write
 * concern, snapshot reads) that
 * <ol>
 *   <li>loads the journey and computes the result with the pure {@link JourneyEngine},</li>
 *   <li>appends the event to {@code journey_events} (an existing id means a redelivery: nothing is written),</li>
 *   <li>saves the journey with a version compare-and-set,</li>
 *   <li>mirrors the entity's timers into {@code sla_timers},</li>
 *   <li>adds one outbox message per mutation and per cross-order signal.</li>
 * </ol>
 * Either all of it commits or none of it does. Transient transaction errors are retried by the driver; a version
 * conflict (another writer got there first) is retried here from a fresh read, up to {@link #MAX_ATTEMPTS} times.
 *
 * <p>One instance per thread (the engine it wraps is not thread-safe).
 */
public final class JourneyUnitOfWork {

    public static final int MAX_ATTEMPTS = 5;

    public enum Status { APPLIED, DUPLICATE }

    public record Outcome(Status status, EngineResult result, long journeyVersion) {
    }

    /**
     * Extra writes made inside the same transaction, after the journey is saved (spec 004: fallouts, jeopardy cases,
     * analytics outbox rows). They commit or roll back with the journey.
     */
    @FunctionalInterface
    public interface SideEffect {
        void apply(ClientSession session, String journeyKey, EngineResult result, Date now);

        /** Called after {@link #apply} with the entity's state as saved (spec 005: the entity read model). */
        default void afterEntity(ClientSession session, String journeyKey, String entityKey,
                                 com.jeopardy.engine.core.engine.EntityState state, EngineResult result, Date now) {
        }

        /** As {@link #afterEntity(ClientSession, String, String, com.jeopardy.engine.core.engine.EntityState, EngineResult, Date)}, with the saved journey. */
        default void afterEntity(ClientSession session, JourneyStore.JourneyDocument doc, String entityKey,
                                 com.jeopardy.engine.core.engine.EntityState state, EngineResult result, Date now) {
            afterEntity(session, doc.journeyKey(), entityKey, state, result, now);
        }
    }

    private static final TransactionOptions TX = TransactionOptions.builder()
            .writeConcern(WriteConcern.MAJORITY)
            .readConcern(ReadConcern.SNAPSHOT)
            .readPreference(ReadPreference.primary())
            .build();

    private final MongoClient client;
    private final JourneyEngine engine;
    private final Supplier<CompiledBlueprintRegistry> registry;
    private final JourneyStore journeys;
    private final EventLog events;
    private final TimerStore timers;
    private final OutboxStore outbox;
    /** Test hook: runs inside the transaction just before commit. */
    private Consumer<ClientSession> beforeCommit = s -> { };
    private java.util.List<SideEffect> sideEffects = java.util.List.of();

    public JourneyUnitOfWork(MongoClient client, MongoDatabase db, JourneyEngine engine,
                             Supplier<CompiledBlueprintRegistry> registry) {
        this.client = client;
        this.engine = engine;
        this.registry = registry;
        this.journeys = new JourneyStore(db);
        this.events = new EventLog(db);
        this.timers = new TimerStore(db);
        this.outbox = new OutboxStore(db);
    }

    void beforeCommit(Consumer<ClientSession> hook) {
        this.beforeCommit = hook;
    }

    /** Registers the side effects run inside every transaction of this unit of work. */
    public JourneyUnitOfWork withSideEffects(java.util.List<SideEffect> effects) {
        this.sideEffects = java.util.List.copyOf(effects);
        return this;
    }

    /** Applies a canonical event to its journey. */
    public Outcome applyEvent(String journeyKey, CanonicalEvent event, long nowMs) {
        return retrying(journeyKey, session -> {
            JourneyDocument doc = journeys.load(session, journeyKey, registry.get());
            JourneySnapshot snap = doc.entity(event.getEntityKey());
            TimerTable before = snap.timers().copy();
            EngineResult result = engine.onEvent(snap, event, nowMs);
            Date now = new Date(nowMs);
            if (!events.append(session, journeyKey, event, result.mutations(), now)) {
                // A failed insert aborts the transaction server-side, so leave it by throwing (nothing is written).
                throw new NothingToWrite(new Outcome(Status.DUPLICATE, result, doc.version()));
            }
            return persist(session, doc, event.getEntityKey(), snap, before, result, now, null);
        });
    }

    /** Fires a claimed SLA timer for one entity of a journey. A lost claim writes nothing. */
    public Outcome applyTimer(TimerStore.ClaimedTimer timer, long nowMs) {
        return retrying(timer.journeyKey(), session -> {
            JourneyDocument doc = journeys.load(session, timer.journeyKey(), registry.get());
            JourneySnapshot snap = doc.entity(timer.entityKey());
            TimerTable before = snap.timers().copy();
            EngineResult result = engine.onTimer(snap, timer.dueAtMs(), nowMs);
            Date now = new Date(nowMs);
            if (!timers.markFired(session, timer, now)) {
                throw new NothingToWrite(new Outcome(Status.DUPLICATE, result, doc.version()));
            }
            // The engine consumes the fired deadline; make sure it's gone even when the engine ignored it.
            snap.timers().remove(timer.dueAtMs());
            return persist(session, doc, timer.entityKey(), snap, before, result, now, timer);
        });
    }

    private Outcome persist(ClientSession session, JourneyDocument doc, String entityKey, JourneySnapshot snap,
                            TimerTable before, EngineResult result, Date now, TimerStore.ClaimedTimer fired) {
        long version = journeys.save(session, doc, now);
        // 004/FR-051: only the timers this event added, changed or removed (sla_timers mirrors the journey's table)
        timers.syncChanges(session, doc.journeyKey(), entityKey, before, snap.timers());
        for (EntityMutation m : result.mutations()) {
            outbox.add(session, OutboxStore.TYPE_MUTATION, doc.journeyKey(), StoreCodec.toDocument(m), now);
        }
        for (CrossOrderSignal s : result.signals()) {
            outbox.add(session, OutboxStore.TYPE_CROSS_ORDER_SIGNAL, doc.journeyKey(), StoreCodec.toDocument(s), now);
        }
        for (SideEffect effect : sideEffects) {
            effect.apply(session, doc.journeyKey(), result, now);
            if (snap.state() != null) {
                effect.afterEntity(session, doc, entityKey, snap.state(), result, now);
            }
        }
        beforeCommit.accept(session);
        return new Outcome(Status.APPLIED, result, version);
    }

    /** Ends the transaction without writing anything (aborted), carrying the outcome to report. */
    private static final class NothingToWrite extends RuntimeException {
        final transient Outcome outcome;

        NothingToWrite(Outcome outcome) {
            super(null, null, false, false);
            this.outcome = outcome;
        }
    }

    private Outcome retrying(String journeyKey, java.util.function.Function<ClientSession, Outcome> work) {
        VersionConflictException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try (ClientSession session = client.startSession()) {
                return session.withTransaction(() -> work.apply(session), TX);
            } catch (NothingToWrite e) {
                return e.outcome;
            } catch (VersionConflictException e) {
                last = e;
            }
        }
        throw new IllegalStateException("journey " + journeyKey + " kept changing; gave up after "
                + MAX_ATTEMPTS + " attempts", last);
    }
}
