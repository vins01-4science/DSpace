package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Immutable metrics report for one selective execution.
 *
 * <p>The model carries the M5 metrics of PLAN §8 plus the SPEC §11 extras.
 * Counts are test counts; {@code executionDuration}, {@code firstFeedbackDuration}
 * and {@code averageTestDuration} are milliseconds. Rates
 * ({@code fallbackRate}, {@code mappingCoverage}, {@code precision},
 * {@code recall}, {@code regressionEscapeRate}) are ratios in {@code [0, 1]};
 * only {@code selectionPercentage} is expressed as a percentage in
 * {@code [0, 100]}.</p>
 *
 * <p>Precision is reported but never gated: with mostly green PRs the
 * denominator is tiny and noisy. The gated efficiency metric is
 * {@code selectionPercentage = 100 * selectedTests / totalTests} (SPEC §11).</p>
 *
 * <p>Instances are created through {@link #builder()}, which validates every
 * field, and serialize to and from JSON with Jackson.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record MetricsReport(
        int totalTests,
        int selectedTests,
        int executedTests,
        int skippedTests,
        long executionDuration,
        long firstFeedbackDuration,
        double fallbackRate,
        double mappingCoverage,
        double precision,
        double recall,
        double selectionPercentage,
        double averageTestDuration,
        double regressionEscapeRate) {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public MetricsReport {
        requireNonNegative(totalTests, "totalTests");
        requireNonNegative(selectedTests, "selectedTests");
        requireNonNegative(executedTests, "executedTests");
        requireNonNegative(skippedTests, "skippedTests");
        requireNonNegative(executionDuration, "executionDuration");
        requireNonNegative(firstFeedbackDuration, "firstFeedbackDuration");
        if (selectedTests > totalTests) {
            throw new IllegalArgumentException("selectedTests must not exceed totalTests");
        }
        if (skippedTests > executedTests) {
            throw new IllegalArgumentException("skippedTests must not exceed executedTests");
        }
        requireRate(fallbackRate, "fallbackRate");
        requireRate(mappingCoverage, "mappingCoverage");
        requireRate(precision, "precision");
        requireRate(recall, "recall");
        requireRate(regressionEscapeRate, "regressionEscapeRate");
        if (!Double.isFinite(selectionPercentage)
                || selectionPercentage < 0.0
                || selectionPercentage > 100.0) {
            throw new IllegalArgumentException("selectionPercentage must be in [0, 100]");
        }
        if (!Double.isFinite(averageTestDuration) || averageTestDuration < 0.0) {
            throw new IllegalArgumentException("averageTestDuration must be finite and >= 0");
        }
    }

    private static void requireNonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " must be >= 0");
        }
    }

    private static void requireRate(double value, String name) {
        if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
            throw new IllegalArgumentException(name + " must be in [0, 1]");
        }
    }

    /** Serializes this report to JSON. */
    public String toJson() {
        try {
            return OBJECT_MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize MetricsReport", e);
        }
    }

    /**
     * Deserializes a report, applying the same validation as the constructor.
     *
     * @param json the JSON document
     * @return the validated report
     * @throws IllegalArgumentException when the JSON is blank, malformed or
     *                                  carries invalid metric values
     */
    public static MetricsReport fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("MetricsReport JSON must not be blank");
        }
        try {
            MetricsReport report = OBJECT_MAPPER.readValue(json, MetricsReport.class);
            if (report == null) {
                throw new IllegalArgumentException("MetricsReport JSON must not be null");
            }
            return report;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid MetricsReport JSON", e);
        }
    }

    /** Returns a builder with every metric initialized to zero. */
    public static Builder builder() {
        return new Builder();
    }

    /** Mutable builder for {@link MetricsReport}; {@link #build()} validates. */
    public static final class Builder {

        private int totalTests;
        private int selectedTests;
        private int executedTests;
        private int skippedTests;
        private long executionDuration;
        private long firstFeedbackDuration;
        private double fallbackRate;
        private double mappingCoverage;
        private double precision;
        private double recall;
        private double selectionPercentage;
        private double averageTestDuration;
        private double regressionEscapeRate;

        private Builder() {
        }

        public Builder totalTests(int value) {
            this.totalTests = value;
            return this;
        }

        public Builder selectedTests(int value) {
            this.selectedTests = value;
            return this;
        }

        public Builder executedTests(int value) {
            this.executedTests = value;
            return this;
        }

        public Builder skippedTests(int value) {
            this.skippedTests = value;
            return this;
        }

        public Builder executionDuration(long value) {
            this.executionDuration = value;
            return this;
        }

        public Builder firstFeedbackDuration(long value) {
            this.firstFeedbackDuration = value;
            return this;
        }

        public Builder fallbackRate(double value) {
            this.fallbackRate = value;
            return this;
        }

        public Builder mappingCoverage(double value) {
            this.mappingCoverage = value;
            return this;
        }

        public Builder precision(double value) {
            this.precision = value;
            return this;
        }

        public Builder recall(double value) {
            this.recall = value;
            return this;
        }

        public Builder selectionPercentage(double value) {
            this.selectionPercentage = value;
            return this;
        }

        public Builder averageTestDuration(double value) {
            this.averageTestDuration = value;
            return this;
        }

        public Builder regressionEscapeRate(double value) {
            this.regressionEscapeRate = value;
            return this;
        }

        /**
         * Builds the report.
         *
         * @return the validated immutable report
         * @throws IllegalArgumentException when a metric is out of range or the
         *                                  counts are inconsistent
         */
        public MetricsReport build() {
            return new MetricsReport(
                    totalTests,
                    selectedTests,
                    executedTests,
                    skippedTests,
                    executionDuration,
                    firstFeedbackDuration,
                    fallbackRate,
                    mappingCoverage,
                    precision,
                    recall,
                    selectionPercentage,
                    averageTestDuration,
                    regressionEscapeRate);
        }
    }
}
