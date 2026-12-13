package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TestIdentityTest {

    @Test
    void rejectsBlankModuleOrTestClass() {
        assertThrows(IllegalArgumentException.class, () -> new TestIdentity(
                "   ", "org.dspace.content.ItemServiceTest"));
        assertThrows(IllegalArgumentException.class, () -> new TestIdentity(
                "dspace-api", "   "));
    }

    @Test
    void ordersByModuleThenTestClass() {
        TestIdentity api = new TestIdentity("dspace-api", "org.dspace.content.ItemServiceTest");
        TestIdentity webapp = new TestIdentity(
                "dspace-server-webapp", "org.dspace.app.rest.ItemRestControllerIT");

        assertEquals(api, TestIdentity.of(new ExecutionCandidate(
                "dspace-api", "org.dspace.content.ItemServiceTest", TestType.UNIT,
                ImpactReason.DIRECT_CHANGE, 10L)));
        assertEquals(-1, Integer.signum(api.compareTo(webapp)));
    }
}
