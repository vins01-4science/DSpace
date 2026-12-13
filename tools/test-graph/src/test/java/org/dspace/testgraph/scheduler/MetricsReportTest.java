package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link MetricsReport}: validation of the metric ranges and the
 * JSON round trip.
 */
class MetricsReportTest {

    private static MetricsReport validReport() {
        return MetricsReport.builder()
                .totalTests(100)
                .selectedTests(20)
                .executedTests(18)
                .skippedTests(2)
                .executionDuration(1234L)
                .firstFeedbackDuration(100L)
                .fallbackRate(0.0)
                .mappingCoverage(0.2)
                .precision(0.5)
                .recall(0.9)
                .selectionPercentage(20.0)
                .averageTestDuration(68.5)
                .regressionEscapeRate(0.1)
                .build();
    }

    @Test
    void exposesAllRequiredMetrics() {
        MetricsReport report = validReport();
        assertEquals(100, report.totalTests());
        assertEquals(20, report.selectedTests());
        assertEquals(18, report.executedTests());
        assertEquals(2, report.skippedTests());
        assertEquals(1234L, report.executionDuration());
        assertEquals(100L, report.firstFeedbackDuration());
        assertEquals(0.0, report.fallbackRate());
        assertEquals(0.2, report.mappingCoverage());
        assertEquals(0.5, report.precision());
        assertEquals(0.9, report.recall());
        assertEquals(20.0, report.selectionPercentage());
        assertEquals(68.5, report.averageTestDuration());
        assertEquals(0.1, report.regressionEscapeRate());
    }

    @Test
    void builderDefaultsToZero() {
        MetricsReport report = MetricsReport.builder().build();
        assertEquals(0, report.totalTests());
        assertEquals(0.0, report.selectionPercentage());
        assertEquals(0.0, report.recall());
    }

    @Test
    void rejectsNegativeCountsAndDurations() {
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().totalTests(-1).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().executionDuration(-1L).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().firstFeedbackDuration(-1L).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().averageTestDuration(-0.1).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().averageTestDuration(Double.NaN).build());
    }

    @Test
    void rejectsInconsistentCounts() {
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().totalTests(1).selectedTests(2).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().executedTests(1).skippedTests(2).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder()
                        .totalTests(3)
                        .selectedTests(1)
                        .executedTests(1)
                        .skippedTests(1)
                        .build());
    }

    @Test
    void rejectsRatesOutsideUnitInterval() {
        for (java.util.function.Consumer<MetricsReport.Builder> setter : List.<
                java.util.function.Consumer<MetricsReport.Builder>>of(
                        builder -> builder.fallbackRate(1.1),
                        builder -> builder.mappingCoverage(-0.1),
                        builder -> builder.precision(1.1),
                        builder -> builder.recall(-0.1),
                        builder -> builder.regressionEscapeRate(2.0))) {
            MetricsReport.Builder builder = MetricsReport.builder();
            setter.accept(builder);
            assertThrows(IllegalArgumentException.class, builder::build);
        }
    }

    @Test
    void rejectsSelectionPercentageOutsideHundred() {
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().selectionPercentage(100.1).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().selectionPercentage(-0.1).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().selectionPercentage(Double.NaN).build());
    }

    @Test
    void acceptsBoundaryValues() {
        MetricsReport report = MetricsReport.builder()
                .totalTests(1)
                .selectedTests(1)
                .executedTests(1)
                .skippedTests(0)
                .fallbackRate(1.0)
                .mappingCoverage(1.0)
                .precision(1.0)
                .recall(1.0)
                .selectionPercentage(100.0)
                .regressionEscapeRate(0.0)
                .build();
        assertEquals(100.0, report.selectionPercentage());
    }

    @Test
    void rejectsExecutedAboveTotalOrSelected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().totalTests(1).executedTests(2).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder()
                        .totalTests(10)
                        .selectedTests(2)
                        .executedTests(3)
                        .build());
    }

    @Test
    void rejectsRecallPlusEscapeRateAboveOne() {
        // escape rate is 1 - recall; the two cannot both be large.
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.builder().recall(0.9).regressionEscapeRate(0.2).build());
        MetricsReport ok = MetricsReport.builder()
                .recall(0.9)
                .regressionEscapeRate(0.1)
                .build();
        assertEquals(0.9, ok.recall());
    }

    @Test
    void jsonRoundTripPreservesTheReport() {
        MetricsReport report = validReport();
        String json = report.toJson();
        assertTrue(json.contains("\"totalTests\":100"), json);
        assertTrue(json.contains("\"selectionPercentage\":20.0"), json);
        assertEquals(report, MetricsReport.fromJson(json));
    }

    @Test
    void jsonContainsEveryRequiredMetricName() {
        String json = validReport().toJson();
        for (String name : List.of(
                "totalTests",
                "selectedTests",
                "executedTests",
                "skippedTests",
                "executionDuration",
                "firstFeedbackDuration",
                "fallbackRate",
                "mappingCoverage",
                "precision",
                "recall",
                "selectionPercentage",
                "averageTestDuration",
                "regressionEscapeRate")) {
            assertTrue(json.contains("\"" + name + "\""), "missing " + name + " in " + json);
        }
    }

    @Test
    void rejectsBlankOrMalformedJson() {
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson(""));
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson("   "));
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson("{not json"));
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson("null"));
    }

    @Test
    void rejectsJsonWithMissingCreatorProperties() {
        // An empty document must not silently become an all-zero report.
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson("{}"));
        assertThrows(
                IllegalArgumentException.class,
                () -> MetricsReport.fromJson("{\"totalTests\": 1}"));
    }

    @Test
    void rejectsNullForPrimitiveField() {
        String json = validReport().toJson().replace("\"recall\":0.9", "\"recall\":null");
        assertTrue(json.contains("\"recall\":null"), json);
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson(json));
    }

    @Test
    void rejectsFloatingPointForIntegerField() {
        String json = validReport().toJson().replace("\"totalTests\":100", "\"totalTests\":1.9");
        assertTrue(json.contains("\"totalTests\":1.9"), json);
        assertThrows(IllegalArgumentException.class, () -> MetricsReport.fromJson(json));
    }
}
