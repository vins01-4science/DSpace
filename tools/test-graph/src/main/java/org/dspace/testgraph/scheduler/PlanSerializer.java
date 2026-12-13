package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

/**
 * Serializes {@link ExecutionPlan} instances to deterministic JSON and back.
 *
 * <p>Record properties are emitted in alphabetical order and map entries are
 * sorted by key, so identical inputs produce byte-identical output. Runtime
 * metadata ({@code planId}, {@code createdAt}) is accepted on input but
 * excluded from the canonical form by the model.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public class PlanSerializer {

    private final ObjectMapper objectMapper;

    public PlanSerializer() {
        this.objectMapper = JsonMapper.builder()
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }

    /**
     * Serializes the given execution plan to deterministic JSON.
     *
     * @param plan the execution plan to serialize
     * @return deterministic JSON representation
     */
    public String serialize(ExecutionPlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("ExecutionPlan must not be null");
        }
        try {
            return objectMapper.writeValueAsString(plan);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize ExecutionPlan", e);
        }
    }

    /**
     * Deserializes a plan, rejecting unknown schema versions.
     *
     * @param json the JSON document
     * @return the deserialized plan
     * @throws IllegalArgumentException when the JSON is blank, malformed or
     *                                  carries an unsupported schema version
     */
    public ExecutionPlan deserialize(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("ExecutionPlan JSON must not be blank");
        }
        final ExecutionPlan plan;
        try {
            plan = objectMapper.readValue(json, ExecutionPlan.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid ExecutionPlan JSON", e);
        }
        if (plan == null) {
            throw new IllegalArgumentException("ExecutionPlan JSON must not be empty");
        }
        if (!ExecutionPlan.SCHEMA_VERSION.equals(plan.schemaVersion())) {
            throw new IllegalArgumentException(
                    "Unsupported schemaVersion: " + plan.schemaVersion());
        }
        return plan;
    }
}
