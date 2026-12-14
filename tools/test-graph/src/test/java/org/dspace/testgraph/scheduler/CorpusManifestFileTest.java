package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Loads the registered M5 replay corpus manifest from the repository and
 * checks the protocol invariants that {@link CorpusManifest} cannot express on
 * its own: the corpus reaches the pre-registered floor, every commit is unique
 * and every merge instant lies inside the closed window.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class CorpusManifestFileTest {

    private static final String SAMPLING_RULE = "systematic every k-th merged PR "
            + "sorted by (mergedAt, pr), k = ceil(population / target)";
    private static final String WINDOW_FROM = "2025-12-01T00:00:00Z";
    private static final String WINDOW_TO = "2026-11-30T23:59:59Z";

    /** Walks up from the working directory to the repository root. */
    private static Path repoRoot() {
        Path directory = Path.of("").toAbsolutePath();
        while (directory != null) {
            if (Files.isRegularFile(directory.resolve("tools/test-graph/corpus-manifest.json"))) {
                return directory;
            }
            directory = directory.getParent();
        }
        throw new IllegalStateException(
                "tools/test-graph/corpus-manifest.json not found above "
                        + Path.of("").toAbsolutePath());
    }

    @Test
    void registeredCorpusIsValidAndLargeEnough() throws IOException {
        CorpusManifest manifest =
                CorpusManifest.load(repoRoot().resolve("tools/test-graph/corpus-manifest.json"));

        assertEquals(CorpusManifest.SCHEMA_VERSION, manifest.schemaVersion());
        assertEquals(SAMPLING_RULE, manifest.samplingRule());
        // The protocol window is pre-registered: compare it with the literals,
        // never with the manifest's own values.
        assertEquals(WINDOW_FROM, manifest.window().from());
        assertEquals(WINDOW_TO, manifest.window().to());
        assertTrue(
                manifest.minimumCorpusSize() >= CorpusManifest.MINIMUM_CORPUS_SIZE,
                "minimumCorpusSize below the protocol floor: " + manifest.minimumCorpusSize());
        assertTrue(
                manifest.entries().size() >= CorpusManifest.MINIMUM_CORPUS_SIZE,
                "corpus has fewer than " + CorpusManifest.MINIMUM_CORPUS_SIZE
                        + " entries: " + manifest.entries().size());

        Instant from = Instant.parse(WINDOW_FROM);
        Instant to = Instant.parse(WINDOW_TO);
        Set<String> commits = new HashSet<>();
        for (CorpusManifest.CorpusEntry entry : manifest.entries()) {
            assertTrue(commits.add(entry.commit()), "duplicate commit: " + entry.commit());
            Instant mergedAt = Instant.parse(entry.mergedAt());
            assertFalse(mergedAt.isBefore(from), entry.commit() + " merged before the window");
            assertFalse(mergedAt.isAfter(to), entry.commit() + " merged after the window");
        }
        assertEquals(manifest.entries().size(), commits.size());
    }
}
