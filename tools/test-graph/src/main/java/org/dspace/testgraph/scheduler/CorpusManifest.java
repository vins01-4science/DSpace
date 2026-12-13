package org.dspace.testgraph.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * JSON manifest of the replay corpus used for M5 shadow validation.
 *
 * <p>The manifest is the pre-registered input of the validation: it fixes
 * which merged PRs are replayed ({@code commit}, {@code pr}, {@code mergedAt}),
 * the sampling rule, the time window, the minimum corpus size and free-form
 * notes. The protocol itself lives in
 * {@code tools/test-graph/docs/VALIDATION-PROTOCOL.md}.</p>
 *
 * <p>Validation guarantees a usable corpus description: the schema version is
 * the supported one, the window is present and ordered, every entry's merge
 * instant lies inside the window, timestamps are ISO-8601 instants, commits are
 * canonicalized (trimmed, lower case) and unique, and the minimum size respects
 * the protocol floor of {@value #MINIMUM_CORPUS_SIZE}. Duplicate commits are
 * rejected because replaying the same commit twice would silently double-weight
 * it in recall.</p>
 *
 * <p>File IO exists only in {@link #load(Path)} and {@link #save(Path)}; the
 * JSON helpers are pure.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record CorpusManifest(
        String schemaVersion,
        List<CorpusEntry> entries,
        String samplingRule,
        Window window,
        int minimumCorpusSize,
        String notes) {

    /** Current manifest schema version; no other version is accepted. */
    public static final String SCHEMA_VERSION = "1.0";

    /**
     * Minimum corpus size fixed by the pre-registered M5 protocol: a lower
     * floor cannot support the recall claim, so smaller manifests are
     * rejected rather than silently accepted.
     */
    public static final int MINIMUM_CORPUS_SIZE = 300;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    public CorpusManifest {
        if (!SCHEMA_VERSION.equals(schemaVersion)) {
            throw new IllegalArgumentException(
                    "schemaVersion must be '" + SCHEMA_VERSION + "', got " + schemaVersion);
        }
        if (entries == null) {
            throw new IllegalArgumentException("entries must not be null");
        }
        if (window == null) {
            throw new IllegalArgumentException("window must not be null");
        }
        Instant windowStart = Instant.parse(window.from());
        Instant windowEnd = Instant.parse(window.to());
        Set<String> commits = new HashSet<>();
        for (CorpusEntry entry : entries) {
            if (entry == null) {
                throw new IllegalArgumentException("entries must not contain null elements");
            }
            if (!commits.add(entry.commit())) {
                throw new IllegalArgumentException("duplicate commit in corpus: " + entry.commit());
            }
            Instant mergedAt = Instant.parse(entry.mergedAt());
            if (mergedAt.isBefore(windowStart) || mergedAt.isAfter(windowEnd)) {
                throw new IllegalArgumentException(
                        "entry " + entry.commit() + " mergedAt " + entry.mergedAt()
                                + " is outside the corpus window");
            }
        }
        entries = List.copyOf(entries);
        if (samplingRule == null || samplingRule.isBlank()) {
            throw new IllegalArgumentException("samplingRule must not be blank");
        }
        if (minimumCorpusSize < MINIMUM_CORPUS_SIZE) {
            throw new IllegalArgumentException(
                    "minimumCorpusSize must be >= " + MINIMUM_CORPUS_SIZE);
        }
        if (notes == null) {
            throw new IllegalArgumentException("notes must not be null");
        }
    }

    /**
     * One replayed commit.
     *
     * <p>{@code commit} is canonicalized to its trimmed lower-case form, so
     * {@code " ABC "} and {@code "abc"} are the same commit. {@code mergedAt}
     * is canonicalized to {@link Instant#toString()}.</p>
     *
     * @param commit   git commit SHA, non-blank
     * @param pr       pull-request number, null when the commit has no PR
     * @param mergedAt ISO-8601 instant of the merge
     */
    public record CorpusEntry(String commit, Integer pr, String mergedAt) {

        public CorpusEntry {
            if (commit == null || commit.isBlank()) {
                throw new IllegalArgumentException("commit must not be blank");
            }
            commit = commit.trim().toLowerCase(Locale.ROOT);
            if (pr != null && pr < 1) {
                throw new IllegalArgumentException("pr must be >= 1 when present");
            }
            mergedAt = requireInstant(mergedAt, "mergedAt").toString();
        }
    }

    /**
     * Closed time window of the corpus.
     *
     * @param from ISO-8601 instant, inclusive
     * @param to   ISO-8601 instant, inclusive
     */
    public record Window(String from, String to) {

        public Window {
            Instant start = requireInstant(from, "from");
            Instant end = requireInstant(to, "to");
            if (start.isAfter(end)) {
                throw new IllegalArgumentException("window.from must not be after window.to");
            }
            from = start.toString();
            to = end.toString();
        }
    }

    private static Instant requireInstant(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(name + " must be an ISO-8601 instant", e);
        }
    }

    /** Serializes this manifest to compact JSON. */
    public String toJson() {
        try {
            return OBJECT_MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize CorpusManifest", e);
        }
    }

    /**
     * Deserializes and validates a manifest.
     *
     * @param json the JSON document
     * @return the validated manifest
     * @throws IllegalArgumentException when the JSON is blank, malformed or
     *                                  violates a manifest invariant
     */
    public static CorpusManifest fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("CorpusManifest JSON must not be blank");
        }
        try {
            CorpusManifest manifest = OBJECT_MAPPER.readValue(json, CorpusManifest.class);
            if (manifest == null) {
                throw new IllegalArgumentException("CorpusManifest JSON must not be null");
            }
            return manifest;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid CorpusManifest JSON", e);
        }
    }

    /**
     * Reads a manifest from disk.
     *
     * @param path the manifest file
     * @return the validated manifest
     * @throws IOException when the file cannot be read
     * @throws IllegalArgumentException when its content is invalid
     */
    public static CorpusManifest load(Path path) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        return fromJson(Files.readString(path));
    }

    /**
     * Writes this manifest to disk as indented JSON.
     *
     * @param path the destination file
     * @throws IOException when the file cannot be written
     */
    public void save(Path path) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this);
        Files.writeString(path, json + System.lineSeparator());
    }
}
