package com.netroute.backend;

import com.netroute.config.NetRouteProperties;
import com.netroute.events.EventLog;
import com.netroute.model.BackendServer;
import com.netroute.model.BackendState;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackendRegistryTest {

    private BackendRegistry registry() {
        return new BackendRegistry(new NetRouteProperties(), new EventLog());
    }

    private BackendServer backend(String id, int port) {
        return new BackendServer(id, "Name-" + id, "127.0.0.1", port, 1, true,
                BackendState.HEALTHY, 20);
    }

    @Test
    void addsAndRetrievesBackendsInStableOrder() {
        BackendRegistry registry = registry();
        registry.add(backend("b", 9002));
        registry.add(backend("a", 9001));
        assertEquals(2, registry.size());
        assertEquals(List.of("a", "b"), registry.getAll().stream().map(BackendServer::getId).toList());
        assertEquals("a", registry.get("a").getId());
    }

    @Test
    void rejectsDuplicateIds() {
        BackendRegistry registry = registry();
        registry.add(backend("a", 9001));
        assertThrows(InvalidBackendException.class, () -> registry.add(backend("a", 9002)));
    }

    @Test
    void rejectsInvalidBackendDefinitions() {
        BackendRegistry registry = registry();
        assertThrows(InvalidBackendException.class, () -> registry.add(backend("bad id", 9001)));
        assertThrows(InvalidBackendException.class, () -> registry.add(backend("a", 0)));
        assertThrows(InvalidBackendException.class, () -> registry.add(backend("a", 70000)));
        assertThrows(InvalidBackendException.class,
                () -> registry.add(new BackendServer("a", "", "127.0.0.1", 9001, 1, true,
                        BackendState.HEALTHY, 20)));
    }

    @Test
    void onlyHealthyAndEnabledBackendsAreEligible() {
        BackendRegistry registry = registry();
        BackendServer healthy = registry.add(backend("a", 9001));
        BackendServer disabled = registry.add(backend("b", 9002));
        assertEquals(2, registry.getEligible().size());

        registry.setEnabled("b", false);
        assertEquals(BackendState.DISABLED, disabled.getState());
        assertEquals(1, registry.getEligible().size());
        assertEquals(1, registry.eligibleCount());
        assertFalse(disabled.isEligible());

        registry.setEnabled("b", true);
        assertEquals(BackendState.RECOVERING, disabled.getState());
        assertEquals(1, registry.getEligible().size());

        long now = System.currentTimeMillis();
        disabled.onHealthCheckSuccess(now, 1, 2);
        disabled.onHealthCheckSuccess(now + 100, 1, 2);
        assertTrue(disabled.isEligible());
        assertEquals(2, registry.getEligible().size());
        assertTrue(registry.getEligible().contains(healthy));
    }

    @Test
    void removeDeletesBackendAndMissingIdsThrow() {
        BackendRegistry registry = registry();
        registry.add(backend("a", 9001));
        registry.remove("a");
        assertEquals(0, registry.size());
        assertThrows(BackendNotFoundException.class, () -> registry.get("a"));
        assertThrows(BackendNotFoundException.class, () -> registry.remove("a"));
        assertThrows(BackendNotFoundException.class, () -> registry.setEnabled("a", false));
    }

    @Test
    void loadsConfiguredBackendsAtStartup() {
        NetRouteProperties properties = new NetRouteProperties();
        NetRouteProperties.BackendDefinition a = new NetRouteProperties.BackendDefinition();
        a.setId("backend-a");
        a.setName("Backend-A");
        a.setHost("localhost");
        a.setPort(9001);
        NetRouteProperties.BackendDefinition b = new NetRouteProperties.BackendDefinition();
        b.setId("backend-b");
        b.setName("Backend-B");
        b.setHost("localhost");
        b.setPort(9002);
        b.setEnabled(false);
        properties.setBackends(List.of(a, b));

        BackendRegistry registry = new BackendRegistry(properties, new EventLog());
        registry.loadConfiguredBackends();

        assertEquals(2, registry.size());
        assertEquals(BackendState.HEALTHY, registry.get("backend-a").getState());
        assertEquals(BackendState.DISABLED, registry.get("backend-b").getState());
        assertEquals(1, registry.getEligible().size());
    }

    @Test
    void duplicateIdsInConfigurationFailFast() {
        NetRouteProperties properties = new NetRouteProperties();
        NetRouteProperties.BackendDefinition a = new NetRouteProperties.BackendDefinition();
        a.setId("same");
        a.setName("A");
        a.setHost("localhost");
        a.setPort(9001);
        NetRouteProperties.BackendDefinition b = new NetRouteProperties.BackendDefinition();
        b.setId("same");
        b.setName("B");
        b.setHost("localhost");
        b.setPort(9002);
        properties.setBackends(List.of(a, b));

        BackendRegistry registry = new BackendRegistry(properties, new EventLog());
        assertThrows(InvalidBackendException.class, registry::loadConfiguredBackends);
    }
}
