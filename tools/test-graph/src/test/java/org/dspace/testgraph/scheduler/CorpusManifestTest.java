package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link CorpusManifest}: schema validation, JSON round trip and
 * file load/save.
 */
class CorpusManifestTest {

    private static CorpusManifest manifest(List<CorpusManifest.CorpusEntry> entries) {
        return new CorpusManifest(
                CorpusManifest.SCHEMA_VERSION,
                entries,
                "every tenth merged PR in the window, seeded by PR number",
                new CorpusManifest.Window(
                        "2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z"),
                300,
                "Replay corpus for M5 shadow validation.");
    }

    private static CorpusManifest.CorpusEntry entry(String commit) {
        return new CorpusManifest.CorpusEntry(commit, 42, "2025-06-01T12:00:00Z");
    }

    @Test
    void exposesTheManifestFields() {
        CorpusManifest manifest = manifest(List.of(entry("abc1234")));
        assertEquals(CorpusManifest.SCHEMA_VERSION, manifest.schemaVersion());
        assertEquals(1, manifest.entries().size());
        assertEquals("abc1234", manifest.entries().get(0).commit());
        assertEquals(42, manifest.entries().get(0).pr());
        assertEquals("2025-06-01T12:00:00Z", manifest.entries().get(0).mergedAt());
        assertEquals(300, manifest.minimumCorpusSize());
    }

    @Test
    void jsonRoundTripPreservesTheManifest() {
        CorpusManifest manifest = manifest(List.of(entry("abc1234"), entry("def5678")));
        String json = manifest.toJson();
        assertTrue(json.contains("\"samplingRule\""), json);
        assertTrue(json.contains("\"minimumCorpusSize\":300"), json);
        assertEquals(manifest, CorpusManifest.fromJson(json));
    }

    @Test
    void saveAndLoadRoundTrip(@TempDir Path directory) throws IOException {
        CorpusManifest manifest = manifest(List.of(entry("abc1234")));
        Path file = directory.resolve("corpus.json");
        manifest.save(file);
        assertTrue(Files.exists(file));
        assertEquals(manifest, CorpusManifest.load(file));
    }

    @Test
    void loadRejectsAMissingFile(@TempDir Path directory) {
        assertThrows(IOException.class, () -> CorpusManifest.load(directory.resolve("nope.json")));
    }

    @Test
    void rejectsDuplicateCommits() {
        assertThrows(
                IllegalArgumentException.class,
                () -> manifest(List.of(entry("abc1234"), entry("abc1234"))));
    }

    @Test
    void canonicalizesCommitsBeforeDeduplicating() {
        CorpusManifest manifest = manifest(List.of(entry("  ABC1234  ")));
        assertEquals("abc1234", manifest.entries().get(0).commit());
        assertThrows(
                IllegalArgumentException.class,
                () -> manifest(List.of(entry("abc1234"), entry(" ABC1234 "))));
    }

    @Test
    void rejectsUnsupportedSchemaVersion() {
        CorpusManifest.CorpusEntry entry = entry("abc1234");
        CorpusManifest.Window window =
                new CorpusManifest.Window("2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z");
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("2.0", List.of(entry), "rule", window, 300, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1", List.of(entry), "rule", window, 300, "notes"));
    }

    @Test
    void rejectsEntriesOutsideTheWindow() {
        assertThrows(
                IllegalArgumentException.class,
                () -> manifest(List.of(
                        new CorpusManifest.CorpusEntry(
                                "abc1234", 1, "2024-12-31T23:59:59Z"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> manifest(List.of(
                        new CorpusManifest.CorpusEntry(
                                "abc1234", 1, "2026-01-01T00:00:00Z"))));
        // Window endpoints are inclusive.
        CorpusManifest edge = manifest(List.of(
                new CorpusManifest.CorpusEntry("abc1234", 1, "2025-01-01T00:00:00Z"),
                new CorpusManifest.CorpusEntry("def5678", 2, "2025-12-31T23:59:59Z")));
        assertEquals(2, edge.entries().size());
    }

    @Test
    void rejectsEmptyOrInvalidWindow() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.Window("", "2025-12-31T23:59:59Z"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.Window("2025-01-01T00:00:00Z", " "));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.Window(
                        "2025-12-31T23:59:59Z", "2025-01-01T00:00:00Z"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.Window("not-a-date", "2025-12-31T23:59:59Z"));
    }

    @Test
    void rejectsInvalidEntries() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.CorpusEntry("", 1, "2025-06-01T12:00:00Z"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.CorpusEntry("abc", 0, "2025-06-01T12:00:00Z"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.CorpusEntry("abc", 1, "not-a-date"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest.CorpusEntry("abc", 1, ""));
    }

    @Test
    void rejectsInvalidManifestFields() {
        CorpusManifest.CorpusEntry entry = entry("abc1234");
        CorpusManifest.Window window =
                new CorpusManifest.Window("2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z");
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("", List.of(entry), "rule", window, 5, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", List.of(entry), " ", window, 5, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", List.of(entry), "rule", window, 0, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", List.of(entry), "rule", window, 299, "notes"));
        assertEquals(
                300,
                new CorpusManifest("1.0", List.of(entry), "rule", window, 300, "notes")
                        .minimumCorpusSize());
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", List.of(entry), "rule", null, 5, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", null, "rule", window, 5, "notes"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", Arrays.asList(entry, null), "rule", window, 5, ""));
        assertThrows(
                IllegalArgumentException.class,
                () -> new CorpusManifest("1.0", List.of(entry), "rule", window, 5, null));
    }

    @Test
    void rejectsMalformedOrInvalidJson() {
        assertThrows(IllegalArgumentException.class, () -> CorpusManifest.fromJson(""));
        assertThrows(IllegalArgumentException.class, () -> CorpusManifest.fromJson("{oops"));
        // Duplicate commits are rejected even when they arrive through JSON.
        String duplicateCommits = """
                {
                  "schemaVersion": "1.0",
                  "entries": [
                    {"commit": "abc", "pr": 1, "mergedAt": "2025-06-01T12:00:00Z"},
                    {"commit": "abc", "pr": 2, "mergedAt": "2025-06-02T12:00:00Z"}
                  ],
                  "samplingRule": "rule",
                  "window": {"from": "2025-01-01T00:00:00Z", "to": "2025-12-31T23:59:59Z"},
                  "minimumCorpusSize": 300,
                  "notes": ""
                }
                """;
        assertThrows(
                IllegalArgumentException.class, () -> CorpusManifest.fromJson(duplicateCommits));
    }

    @Test
    void ignoresUnknownJsonFieldsForForwardCompatibility() throws IOException {
        String json = """
                {
                  "schemaVersion": "1.0",
                  "entries": [],
                  "samplingRule": "rule",
                  "window": {"from": "2025-01-01T00:00:00Z", "to": "2025-12-31T23:59:59Z"},
                  "minimumCorpusSize": 300,
                  "notes": "",
                  "futureField": {"nested": true}
                }
                """;
        CorpusManifest manifest = CorpusManifest.fromJson(json);
        assertEquals(300, manifest.minimumCorpusSize());
    }

    @Test
    void allCorpusEntriesAreReadableFromJson() throws IOException {
        String json = """
                {
                  "schemaVersion": "1.0",
                  "entries": [
                    {"commit": "abc", "pr": 1, "mergedAt": "2025-06-01T12:00:00Z"},
                    {"commit": "def", "pr": null, "mergedAt": "2025-06-02T12:00:00Z"}
                  ],
                  "samplingRule": "rule",
                  "window": {"from": "2025-01-01T00:00:00Z", "to": "2025-12-31T23:59:59Z"},
                  "minimumCorpusSize": 300,
                  "notes": ""
                }
                """;
        CorpusManifest manifest = CorpusManifest.fromJson(json);
        assertEquals(2, manifest.entries().size());
        assertEquals(null, manifest.entries().get(1).pr());
        // Serialized JSON stays a valid manifest document.
        ObjectMapper mapper = new ObjectMapper();
        assertTrue(mapper.readTree(manifest.toJson()).has("entries"));
    }
}
