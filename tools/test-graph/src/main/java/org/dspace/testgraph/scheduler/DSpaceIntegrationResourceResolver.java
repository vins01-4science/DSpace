package org.dspace.testgraph.scheduler;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Production {@link ResourceResolver} for DSpace test groups.
 *
 * <p>A unit-test group needs the module {@code target/} directory: Surefire
 * writes its reports and classes there, and a mixed wave runs unit and
 * integration groups of the same module on separate executors. Since
 * {@link MavenTestRunner} purges both report families when a group starts, a
 * unit group could delete a running integration group's Failsafe reports (and
 * the reverse) - and the two Maven processes would race on the rest of the
 * build output too. The target directory is therefore exclusive for unit
 * groups as well, which serializes the two test types of one module while
 * leaving different modules independent.</p>
 *
 * <p>An integration-test group is heavier: a DSpace IT boots a whole test
 * environment, so it exclusively owns its module database, writes the module
 * {@code target/} directory and talks to the shared external services (Solr,
 * the fixed HTTP port, brokers). For every integration group the resolver
 * therefore returns:</p>
 *
 * <ul>
 *   <li>{@code database-schema:dspace-it-<module>} - one exclusive schema per
 *       module, so two modules keep their databases apart;</li>
 *   <li>{@code filesystem-path:<root>/<module>/target} - the module build
 *       output, so two Maven processes never write the same {@code target/};</li>
 *   <li>the configured shared service descriptors - by default
 *       {@code external-service:solr} and {@code fixed-port:8080} - which every
 *       integration group needs, so colliding IT groups serialize even when
 *       they belong to different modules.</li>
 * </ul>
 *
 * <p>The defaults are deliberately conservative: a module that does not use
 * Solr or the HTTP port pays with extra serialization, never with a collision.
 * Callers that know the real footprint can pass a narrower set with
 * {@link #of(Path, Set)}. The returned set is sorted by
 * {@link ResourceDescriptor#compareTo}, so {@link ResourceLockManager} always
 * acquires the resources in the same deterministic order.</p>
 *
 * <p>Module names are relative paths under the repository root (DSpace modules
 * are top-level, but nested reactor modules are valid): a module that is
 * absolute or escapes the root is rejected instead of resolving a target
 * directory outside the checkout.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class DSpaceIntegrationResourceResolver implements ResourceResolver {

    /** Prefix of the per-module database schema resource. */
    public static final String DATABASE_SCHEMA_PREFIX = "dspace-it-";

    /** Shared Solr instance used by the integration tests. */
    public static final ResourceDescriptor SOLR = ResourceDescriptor.externalService("solr");

    /** Fixed HTTP port the integration environment binds. */
    public static final ResourceDescriptor HTTP_PORT = ResourceDescriptor.fixedPort(8080);

    private static final Set<ResourceDescriptor> DEFAULT_SHARED_SERVICES =
            Collections.unmodifiableSet(new TreeSet<>(Set.of(SOLR, HTTP_PORT)));

    private final Path repositoryRoot;
    private final Set<ResourceDescriptor> sharedServices;

    private DSpaceIntegrationResourceResolver(
            Path repositoryRoot, Set<ResourceDescriptor> sharedServices) {
        Objects.requireNonNull(repositoryRoot, "repositoryRoot must not be null");
        Objects.requireNonNull(sharedServices, "sharedServices must not be null");
        TreeSet<ResourceDescriptor> canonical = new TreeSet<>();
        for (ResourceDescriptor service : sharedServices) {
            canonical.add(Objects.requireNonNull(
                    service, "sharedServices must not contain null elements"));
        }
        this.repositoryRoot = repositoryRoot.toAbsolutePath().normalize();
        this.sharedServices = Collections.unmodifiableSet(canonical);
    }

    /** Resolver with the conservative default shared services (Solr and port 8080). */
    public static DSpaceIntegrationResourceResolver forRepositoryRoot(Path repositoryRoot) {
        return new DSpaceIntegrationResourceResolver(repositoryRoot, DEFAULT_SHARED_SERVICES);
    }

    /** Resolver with an explicit set of shared external services. */
    public static DSpaceIntegrationResourceResolver of(
            Path repositoryRoot, Set<ResourceDescriptor> sharedServices) {
        return new DSpaceIntegrationResourceResolver(repositoryRoot, sharedServices);
    }

    /** Shared services every integration group declares. */
    public Set<ResourceDescriptor> sharedServices() {
        return sharedServices;
    }

    /**
     * Target directory of one module, guaranteed to stay under the repository
     * root.
     *
     * @throws IllegalArgumentException when the module is absolute or escapes
     *     the repository root
     */
    public Path targetDirectory(String module) {
        Objects.requireNonNull(module, "module must not be null");
        if (module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        Path modulePath = Path.of(module);
        if (modulePath.isAbsolute()) {
            throw new IllegalArgumentException(
                    "module must be relative to the repository root: " + module);
        }
        Path target = repositoryRoot.resolve(modulePath).resolve("target").normalize();
        if (!target.startsWith(repositoryRoot)) {
            throw new IllegalArgumentException(
                    "module escapes the repository root: " + module);
        }
        return target;
    }

    /**
     * Resources of one group: the module target directory for unit tests; the
     * module database, the target directory and the shared services for
     * integration tests.
     */
    @Override
    public Set<ResourceDescriptor> resolve(ModuleExecutionGroup group) {
        Objects.requireNonNull(group, "group must not be null");
        ResourceDescriptor target =
                ResourceDescriptor.filesystemPath(targetDirectory(group.module()));
        if (group.testType() != TestType.INTEGRATION) {
            return Set.of(target);
        }
        Set<ResourceDescriptor> resources = new TreeSet<>(sharedServices);
        resources.add(ResourceDescriptor.databaseSchema(DATABASE_SCHEMA_PREFIX + group.module()));
        resources.add(target);
        return Collections.unmodifiableSet(resources);
    }
}
