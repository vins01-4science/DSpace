package org.dspace.testgraph.scheduler;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlanSerializerTest {

    private static final String INDEX_VERSION =
            "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static ExecutionPlan samplePlan() {
        return ExecutionPlan.of(
                "1.0",
                "abc123def",
                "base987",
                INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                FallbackReason.NONE,
                List.of(
                        new ExecutionWave(1, WaveType.SINGLE_PASS, List.of(
                                new ExecutionCandidate("dspace-api", "org.dspace.content.ItemServiceTest",
                                        TestType.UNIT, ImpactReason.DIRECT_CHANGE, 10L),
                                new ExecutionCandidate("dspace-server-webapp", "org.dspace.app.rest.ItemRestIT",
                                        TestType.INTEGRATION, ImpactReason.TRANSITIVE_DEPENDENCY, 20L)
                        ))
                )
        );
    }

    @Test
    void serializeProducesDeterministicByteIdenticalJsonForIdenticalInputs() {
        PlanSerializer serializer = new PlanSerializer();

        ExecutionPlan plan1 = samplePlan();

        ExecutionPlan plan2 = ExecutionPlan.of(
                "1.0",
                "abc123def",
                "base987",
                INDEX_VERSION,
                ExecutionStrategy.SINGLE_PASS,
                Confidence.HIGH,
                FallbackReason.NONE,
                List.of(
                        new ExecutionWave(1, WaveType.SINGLE_PASS, List.of(
                                new ExecutionCandidate("dspace-server-webapp", "org.dspace.app.rest.ItemRestIT",
                                        TestType.INTEGRATION, ImpactReason.TRANSITIVE_DEPENDENCY, 20L),
                                new ExecutionCandidate("dspace-api", "org.dspace.content.ItemServiceTest",
                                        TestType.UNIT, ImpactReason.DIRECT_CHANGE, 10L)
                        ))
                )
        );

        String json1 = serializer.serialize(plan1);
        String json2 = serializer.serialize(plan2);

        assertFalse(json1.isBlank());
        assertEquals(json1, json2);
        assertArrayEquals(
                json1.getBytes(StandardCharsets.UTF_8),
                json2.getBytes(StandardCharsets.UTF_8)
        );
        assertTrue(json1.contains("\"baseSha\":\"base987\"") || json1.contains("\"baseSha\" : \"base987\""));
    }

    @Test
    void serializeMatchesGoldenCanonicalJson() {
        PlanSerializer serializer = new PlanSerializer();

        String expected = "{\"baseSha\":\"base987\",\"commit\":\"abc123def\","
                + "\"confidence\":\"HIGH\",\"fallbackReason\":\"NONE\","
                + "\"indexVersion\":\"" + INDEX_VERSION + "\","
                + "\"schemaVersion\":\"1.0\",\"strategy\":\"SINGLE_PASS\","
                + "\"waves\":[{\"id\":1,\"tests\":["
                + "{\"confidence\":\"MEDIUM\",\"estimatedDurationMs\":10,"
                + "\"impactReason\":\"DIRECT_CHANGE\","
                + "\"module\":\"dspace-api\",\"priority\":null,\"riskScore\":null,"
                + "\"testClass\":\"org.dspace.content.ItemServiceTest\",\"testType\":\"UNIT\","
                + "\"impactCategory\":\"DIRECT\"},"
                + "{\"confidence\":\"MEDIUM\",\"estimatedDurationMs\":20,"
                + "\"impactReason\":\"TRANSITIVE_DEPENDENCY\","
                + "\"module\":\"dspace-server-webapp\",\"priority\":null,\"riskScore\":null,"
                + "\"testClass\":\"org.dspace.app.rest.ItemRestIT\",\"testType\":\"INTEGRATION\","
                + "\"impactCategory\":\"TRANSITIVE\"}"
                + "],\"type\":\"SINGLE_PASS\"}]}";

        assertEquals(expected, serializer.serialize(samplePlan()));
    }

    @Test
    void serializeExcludesRuntimeMetadataFromCanonicalJson() {
        PlanSerializer serializer = new PlanSerializer();

        String json = serializer.serialize(
                samplePlan().withRuntimeMetadata("plan-1", "2026-12-13T00:00:00Z"));

        assertFalse(json.contains("planId"), json);
        assertFalse(json.contains("createdAt"), json);
    }

    @Test
    void deserializeRoundTripsCanonicalJson() {
        PlanSerializer serializer = new PlanSerializer();
        ExecutionPlan plan = samplePlan();

        String json = serializer.serialize(plan);
        ExecutionPlan deserialized = serializer.deserialize(json);

        assertEquals(plan, deserialized);
        assertEquals(json, serializer.serialize(deserialized));
    }

    @Test
    void deserializeAcceptsRuntimeMetadataAndDropsItFromCanonicalJson() {
        PlanSerializer serializer = new PlanSerializer();
        String canonical = serializer.serialize(samplePlan());
        String nonCanonical = canonical.substring(0, canonical.length() - 1)
                + ",\"planId\":\"plan-1\",\"createdAt\":\"2026-12-13T00:00:00Z\"}";

        ExecutionPlan plan = serializer.deserialize(nonCanonical);

        assertEquals("plan-1", plan.planId());
        assertEquals("2026-12-13T00:00:00Z", plan.createdAt());
        assertEquals(canonical, serializer.serialize(plan));
    }

    @Test
    void deserializeToleratesUnknownPropertiesForBackwardCompatibleAdditions() {
        PlanSerializer serializer = new PlanSerializer();
        String canonical = serializer.serialize(samplePlan());
        String withFutureField = canonical.substring(0, canonical.length() - 1)
                + ",\"futureField\":{\"nested\":true}}";

        assertEquals(samplePlan(), serializer.deserialize(withFutureField));
    }

    @Test
    void deserializeRejectsUnsupportedSchemaVersion() {
        PlanSerializer serializer = new PlanSerializer();

        String json = "{\"schemaVersion\":\"2.0\",\"commit\":\"abc123\","
                + "\"indexVersion\":\"" + INDEX_VERSION + "\",\"strategy\":\"SINGLE_PASS\","
                + "\"confidence\":\"HIGH\",\"waves\":[]}";

        assertThrows(IllegalArgumentException.class, () -> serializer.deserialize(json));
    }

    @Test
    void deserializeRejectsMissingSchemaVersion() {
        PlanSerializer serializer = new PlanSerializer();

        String json = "{\"commit\":\"abc123\",\"indexVersion\":\"" + INDEX_VERSION + "\","
                + "\"strategy\":\"SINGLE_PASS\",\"confidence\":\"HIGH\",\"waves\":[]}";

        assertThrows(IllegalArgumentException.class, () -> serializer.deserialize(json));
    }

    @Test
    void deserializeRejectsMalformedOrBlankJson() {
        PlanSerializer serializer = new PlanSerializer();

        assertThrows(IllegalArgumentException.class, () -> serializer.deserialize(null));
        assertThrows(IllegalArgumentException.class, () -> serializer.deserialize("   "));
        assertThrows(IllegalArgumentException.class, () -> serializer.deserialize("{not json"));
    }

    @Test
    void serializeRejectsNullPlan() {
        PlanSerializer serializer = new PlanSerializer();
        assertThrows(IllegalArgumentException.class, () -> serializer.serialize(null));
    }
}
