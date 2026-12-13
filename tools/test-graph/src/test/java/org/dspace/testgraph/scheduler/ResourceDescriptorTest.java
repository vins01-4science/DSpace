package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link ResourceDescriptor}: canonical identity and deterministic
 * ordering.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class ResourceDescriptorTest {

    @Test
    void factoriesProduceCanonicalIdentities() {
        assertEquals(
                new ResourceDescriptor(ResourceDescriptor.Kind.DATABASE_SCHEMA, "dspace"),
                ResourceDescriptor.databaseSchema(" dspace "));
        assertEquals(
                new ResourceDescriptor(ResourceDescriptor.Kind.FIXED_PORT, "8080"),
                ResourceDescriptor.fixedPort(8080));
        assertEquals(
                new ResourceDescriptor(ResourceDescriptor.Kind.EXTERNAL_SERVICE, "kafka"),
                ResourceDescriptor.externalService(" kafka "));
        Path canonical = Path.of("target", "it", "data").toAbsolutePath().normalize();
        assertEquals(
                ResourceDescriptor.filesystemPath(canonical),
                ResourceDescriptor.filesystemPath(Path.of("target", "it", "x", "..", "data")));
    }

    @Test
    void constructorCanonicalizesKindSpecificNames() {
        assertEquals("8080", new ResourceDescriptor(ResourceDescriptor.Kind.FIXED_PORT, " 08080 ").name());
        assertEquals(
                Path.of("a", "..", "b").toAbsolutePath().normalize().toString(),
                new ResourceDescriptor(ResourceDescriptor.Kind.FILESYSTEM_PATH, "a/../b").name());
    }

    @Test
    void symlinkedPathResolvesToTheSameIdentity(@TempDir Path tempDir) throws IOException {
        Path target = Files.createDirectories(tempDir.resolve("data"));
        Path link = tempDir.resolve("link");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "symbolic links are not supported here: " + e);
        }

        assertEquals(
                ResourceDescriptor.filesystemPath(target),
                ResourceDescriptor.filesystemPath(link),
                "a symlink and its target must be the same lock identity");
    }

    @Test
    void missingPathFallsBackToAbsoluteNormalization(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("missing").resolve("..").resolve("missing");
        assertEquals(
                missing.toAbsolutePath().normalize().toString(),
                ResourceDescriptor.filesystemPath(missing).name());
    }

    @Test
    void identityIsKindAndName() {
        ResourceDescriptor schema = ResourceDescriptor.databaseSchema("dspace");
        ResourceDescriptor same = ResourceDescriptor.databaseSchema("dspace");
        ResourceDescriptor otherKind = ResourceDescriptor.externalService("dspace");

        assertEquals(schema, same);
        assertEquals(schema.hashCode(), same.hashCode());
        assertNotEquals(schema, otherKind);
        assertNotEquals(schema, ResourceDescriptor.databaseSchema("other"));
    }

    @Test
    void displayNameIsHumanReadable() {
        assertEquals("database-schema:dspace", ResourceDescriptor.databaseSchema("dspace").displayName());
        assertEquals("fixed-port:8080", ResourceDescriptor.fixedPort(8080).displayName());
        assertEquals("external-service:kafka", ResourceDescriptor.externalService("kafka").displayName());
        String path = ResourceDescriptor.filesystemPath(Path.of("target", "data")).displayName();
        assertEquals("filesystem-path:" + Path.of("target", "data").toAbsolutePath().normalize(), path);
    }

    @Test
    void naturalOrderIsKindThenName() {
        List<ResourceDescriptor> resources = new ArrayList<>(List.of(
                ResourceDescriptor.externalService("kafka"),
                ResourceDescriptor.fixedPort(8080),
                ResourceDescriptor.databaseSchema("b"),
                ResourceDescriptor.databaseSchema("a")));

        resources.sort(null);

        assertEquals(
                List.of(
                        ResourceDescriptor.databaseSchema("a"),
                        ResourceDescriptor.databaseSchema("b"),
                        ResourceDescriptor.fixedPort(8080),
                        ResourceDescriptor.externalService("kafka")),
                resources);
    }

    @Test
    void rejectsInvalidValues() {
        assertThrows(NullPointerException.class,
                () -> new ResourceDescriptor(null, "x"));
        assertThrows(NullPointerException.class,
                () -> new ResourceDescriptor(ResourceDescriptor.Kind.DATABASE_SCHEMA, null));
        assertThrows(IllegalArgumentException.class,
                () -> ResourceDescriptor.databaseSchema("  "));
        assertThrows(IllegalArgumentException.class,
                () -> ResourceDescriptor.externalService(""));
        assertThrows(IllegalArgumentException.class,
                () -> ResourceDescriptor.fixedPort(0));
        assertThrows(IllegalArgumentException.class,
                () -> ResourceDescriptor.fixedPort(65536));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceDescriptor(ResourceDescriptor.Kind.FIXED_PORT, "not-a-port"));
    }
}
