package com.netroute.config;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigurationValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void defaultConfigurationIsValid() {
        Set<ConstraintViolation<NetRouteProperties>> violations = validator.validate(new NetRouteProperties());
        assertTrue(violations.isEmpty(), () -> "Unexpected violations: " + violations);
    }

    @Test
    void invalidPortsThresholdsAndPoolSizesAreRejected() {
        NetRouteProperties properties = new NetRouteProperties();
        properties.getProxy().setPort(70000);
        properties.getProxy().setRelayThreads(10);
        properties.getProxy().setMaxConcurrentConnections(100);
        properties.getHealth().setFailureThreshold(0);
        properties.getBalancing().setAlgorithm(null);

        Set<ConstraintViolation<NetRouteProperties>> violations = validator.validate(properties);
        assertFalse(violations.isEmpty());
        assertTrue(violations.size() >= 4, () -> "Expected several violations, got: " + violations);
    }

    @Test
    void relayCapacityInvariantIsEnforced() {
        NetRouteProperties properties = new NetRouteProperties();
        properties.getProxy().setRelayThreads(100);
        properties.getProxy().setMaxConcurrentConnections(200);
        Set<ConstraintViolation<NetRouteProperties>> violations = validator.validate(properties);
        assertTrue(violations.stream().anyMatch(v -> v.getMessage().contains("relay-threads")));
    }

    @Test
    void backendDefinitionValidationCatchesBadInput() {
        NetRouteProperties properties = new NetRouteProperties();
        NetRouteProperties.BackendDefinition definition = new NetRouteProperties.BackendDefinition();
        definition.setId("bad id!");
        definition.setName("");
        definition.setHost("");
        definition.setPort(0);
        definition.setWeight(0);
        properties.setBackends(List.of(definition));

        Set<ConstraintViolation<NetRouteProperties>> violations = validator.validate(properties);
        assertFalse(violations.isEmpty());
        assertTrue(violations.size() >= 4);
    }

    @Test
    void validBackendDefinitionPasses() {
        NetRouteProperties properties = new NetRouteProperties();
        NetRouteProperties.BackendDefinition definition = new NetRouteProperties.BackendDefinition();
        definition.setId("backend-a");
        definition.setName("Backend-A");
        definition.setHost("localhost");
        definition.setPort(9001);
        definition.setWeight(1);
        properties.setBackends(List.of(definition));

        assertEquals(0, validator.validate(properties).size());
    }
}
