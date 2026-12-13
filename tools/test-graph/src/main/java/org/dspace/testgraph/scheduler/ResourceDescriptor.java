package org.dspace.testgraph.scheduler;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * An exclusive resource a test group needs while it runs: a database schema, a
 * fixed port, a shared filesystem path or an external service/broker.
 *
 * <p>Identity for locking is {@code (kind, name)}: the record equality is the
 * stable key used by {@link ResourceLockManager}, so two descriptors naming the
 * same resource always collide on the same lock. Names are canonicalized in the
 * constructor: surrounding whitespace is removed, a port becomes its decimal
 * form and a filesystem path is resolved to its real path when it exists
 * ({@link Path#toRealPath()}, so a symlink and its target share one identity),
 * falling back to the normalized absolute path otherwise. Factories should
 * therefore be preferred over the canonical constructor, and a path descriptor
 * is only stable on the machine that created it (the absolute form depends on
 * the working directory, and the identity of a path depends on the filesystem
 * state at construction time).</p>
 *
 * <p>{@link #compareTo(ResourceDescriptor)} orders by kind, then name. The
 * ordering is total and consistent with {@code equals}, which is what makes a
 * deterministic acquisition order possible.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public record ResourceDescriptor(Kind kind, String name)
        implements Comparable<ResourceDescriptor> {

    /** Kind of exclusive resource, with a stable human-readable label. */
    public enum Kind {
        DATABASE_SCHEMA("database-schema"),
        FIXED_PORT("fixed-port"),
        FILESYSTEM_PATH("filesystem-path"),
        EXTERNAL_SERVICE("external-service");

        private final String label;

        Kind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public ResourceDescriptor {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(name, "name must not be null");
        name = name.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        switch (kind) {
            case FIXED_PORT -> {
                int port;
                try {
                    port = Integer.parseInt(name);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("port must be numeric, got '" + name + "'", e);
                }
                if (port < 1 || port > 65535) {
                    throw new IllegalArgumentException("port must be in [1, 65535], got " + port);
                }
                name = Integer.toString(port);
            }
            case FILESYSTEM_PATH -> name = canonicalFilesystemPath(name);
            case DATABASE_SCHEMA, EXTERNAL_SERVICE -> {
                // The trimmed, non-blank name is already canonical.
            }
        }
    }

    private static String canonicalFilesystemPath(String name) {
        Path path = Path.of(name);
        try {
            return path.toRealPath().toString();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize().toString();
        }
    }

    public static ResourceDescriptor databaseSchema(String schema) {
        return new ResourceDescriptor(Kind.DATABASE_SCHEMA, schema);
    }

    public static ResourceDescriptor fixedPort(int port) {
        return new ResourceDescriptor(Kind.FIXED_PORT, Integer.toString(port));
    }

    public static ResourceDescriptor filesystemPath(Path path) {
        Objects.requireNonNull(path, "path must not be null");
        return new ResourceDescriptor(Kind.FILESYSTEM_PATH, path.toString());
    }

    public static ResourceDescriptor externalService(String service) {
        return new ResourceDescriptor(Kind.EXTERNAL_SERVICE, service);
    }

    /** Human-readable identifier, for example {@code fixed-port:8080}. */
    public String displayName() {
        return kind.label() + ":" + name;
    }

    @Override
    public int compareTo(ResourceDescriptor other) {
        int byKind = kind.compareTo(other.kind);
        return byKind != 0 ? byKind : name.compareTo(other.name);
    }
}
