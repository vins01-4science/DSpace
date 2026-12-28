package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link DSpaceIntegrationResourceResolver}: which exclusive
 * resources a DSpace unit or integration group declares.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class DSpaceIntegrationResourceResolverTest {

    @TempDir
    Path repositoryRoot;

    private DSpaceIntegrationResourceResolver resolver() {
        return DSpaceIntegrationResourceResolver.forRepositoryRoot(repositoryRoot);
    }

    private static ModuleExecutionGroup group(TestType testType, String module) {
        return new ModuleExecutionGroup(
                module,
                testType,
                List.of(new ExecutionCandidate(
                        module,
                        "org.dspace.test." + module.replace('-', '.') + "Test",
                        testType,
                        ImpactReason.DIRECT_CHANGE,
                        10L)));
    }

    private static Set<ResourceDescriptor> ofKind(
            Set<ResourceDescriptor> resources, ResourceDescriptor.Kind kind) {
        return resources.stream()
                .filter(resource -> resource.kind() == kind)
                .collect(Collectors.toSet());
    }

    @Test
    void unitGroupsStillOwnTheModuleTargetDirectory() {
        // Surefire groups also write <module>/target and MavenTestRunner purges
        // both report families at group start: a mixed UT+IT wave of the same
        // module must serialize on this resource (see the isolation test).
        assertEquals(
                Set.of(ResourceDescriptor.filesystemPath(
                        repositoryRoot.resolve("dspace-api").resolve("target"))),
                resolver().resolve(group(TestType.UNIT, "dspace-api")));
    }

    @Test
    void integrationGroupsOfTheSameModuleShareTheDatabaseResource() {
        Set<ResourceDescriptor> first =
                resolver().resolve(group(TestType.INTEGRATION, "dspace-api"));
        Set<ResourceDescriptor> second =
                resolver().resolve(group(TestType.INTEGRATION, "dspace-api"));

        assertEquals(first, second, "the same group must always resolve to the same resources");
        Set<ResourceDescriptor> databases = ofKind(first, ResourceDescriptor.Kind.DATABASE_SCHEMA);
        assertEquals(1, databases.size(), "one database resource per integration group");
        assertTrue(
                databases.contains(ResourceDescriptor.databaseSchema("dspace-it-dspace-api")),
                databases.toString());
    }

    @Test
    void integrationGroupsOfDifferentModulesUseDistinctDatabaseAndTargetResources() {
        Set<ResourceDescriptor> api =
                resolver().resolve(group(TestType.INTEGRATION, "dspace-api"));
        Set<ResourceDescriptor> webapp =
                resolver().resolve(group(TestType.INTEGRATION, "dspace-server-webapp"));

        assertNotEquals(
                ofKind(api, ResourceDescriptor.Kind.DATABASE_SCHEMA),
                ofKind(webapp, ResourceDescriptor.Kind.DATABASE_SCHEMA),
                "two modules must not share a database schema");
        assertNotEquals(
                ofKind(api, ResourceDescriptor.Kind.FILESYSTEM_PATH),
                ofKind(webapp, ResourceDescriptor.Kind.FILESYSTEM_PATH),
                "two modules must not share a target directory");

        assertEquals(
                Set.of(ResourceDescriptor.filesystemPath(
                        repositoryRoot.resolve("dspace-api").resolve("target"))),
                ofKind(api, ResourceDescriptor.Kind.FILESYSTEM_PATH));
    }

    @Test
    void sharedExternalServicesAreCommonAcrossModules() {
        DSpaceIntegrationResourceResolver resolver = resolver();
        Set<ResourceDescriptor> api =
                resolver.resolve(group(TestType.INTEGRATION, "dspace-api"));
        Set<ResourceDescriptor> webapp =
                resolver.resolve(group(TestType.INTEGRATION, "dspace-server-webapp"));

        Set<ResourceDescriptor> shared = ofKind(api, ResourceDescriptor.Kind.EXTERNAL_SERVICE);
        assertFalse(shared.isEmpty(), "integration groups must declare the shared services");
        assertEquals(shared, ofKind(webapp, ResourceDescriptor.Kind.EXTERNAL_SERVICE));
        assertTrue(resolver.sharedServices().containsAll(shared));
        assertFalse(
                ofKind(api, ResourceDescriptor.Kind.FIXED_PORT).isEmpty(),
                "the shared fixed port must be declared too");
    }

    @Test
    void sharedServicesAreConfigurable() {
        ResourceDescriptor broker = ResourceDescriptor.externalService("kafka");
        DSpaceIntegrationResourceResolver resolver =
                DSpaceIntegrationResourceResolver.of(repositoryRoot, Set.of(broker));

        Set<ResourceDescriptor> resources =
                resolver.resolve(group(TestType.INTEGRATION, "dspace-api"));

        assertTrue(resources.contains(broker));
        assertEquals(Set.of(broker), resolver.sharedServices());
    }

    @Test
    void aNullGroupIsRejected() {
        assertThrows(NullPointerException.class, () -> resolver().resolve(null));
    }

    @Test
    void aModuleThatEscapesTheRepositoryRootIsRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> resolver().resolve(group(TestType.INTEGRATION, "../outside")));
        assertThrows(
                IllegalArgumentException.class,
                () -> resolver().resolve(group(TestType.INTEGRATION, "/absolute")));
    }
}
