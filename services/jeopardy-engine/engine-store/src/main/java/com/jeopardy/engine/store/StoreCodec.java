package com.jeopardy.engine.store;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry.BlueprintSpec;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CrossOrderSignal;
import com.jeopardy.engine.core.model.EntityMutation;
import org.bson.Document;

import java.util.Map;

/**
 * Converts engine objects to MongoDB documents and back by their fields (spec 002, FR-022).
 *
 * <p>Field-based, so getters with side effects or derived values can't leak into storage. The pinned workflow is NOT
 * stored with the entity: only its id and version are (already fields of {@link EntityState}); the store re-attaches
 * the exact version from the workflow registry on load. That keeps journey documents small and means a change to the
 * workflow classes can never make stored state unreadable.
 */
public final class StoreCodec {

    abstract static class EntityStateMixin {
        @JsonIgnore
        BlueprintSpec pinnedBlueprint;
    }

    static final ObjectMapper MAPPER = new ObjectMapper()
            .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
            .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)
            .addMixIn(EntityState.class, EntityStateMixin.class);

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private StoreCodec() {
    }

    public static Document toDocument(Object value) {
        return new Document(MAPPER.convertValue(value, MAP));
    }

    public static EntityState entityState(Document d) {
        return MAPPER.convertValue(d, EntityState.class);
    }

    static CanonicalEvent canonicalEvent(Document d) {
        return MAPPER.convertValue(d, CanonicalEvent.class);
    }

    public static EntityMutation mutation(Document d) {
        return MAPPER.convertValue(d, EntityMutation.class);
    }

    public static CrossOrderSignal signal(Document d) {
        return MAPPER.convertValue(d, CrossOrderSignal.class);
    }

    /** Stable JSON for equality checks in tests and diffs (spec 006). */
    static String json(Object value) {
        try {
            return MAPPER.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true).writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
