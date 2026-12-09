package com.netroute.integration;

import com.netroute.api.dto.ApiModels;
import com.netroute.balancing.AlgorithmType;
import com.netroute.events.SystemEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starts the full Spring Boot application (dashboard + REST API + TCP proxy on an
 * ephemeral port) and exercises the management API over real HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "netroute.proxy.port=0",
        "netroute.proxy.shutdown-grace-ms=500",
        "netroute.health.interval-ms=500",
        "netroute.health.timeout-ms=200",
        "netroute.health.failure-threshold=1",
        "netroute.health.recovery-threshold=1",
        "server.port=0"
})
class ApiIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void overviewDashboardAndMetricsAreLive() {
        ResponseEntity<ApiModels.Overview> overview = rest.getForEntity("/api/overview", ApiModels.Overview.class);
        assertEquals(HttpStatus.OK, overview.getStatusCode());
        ApiModels.Overview body = overview.getBody();
        assertNotNull(body);
        assertTrue(body.proxyRunning());
        assertTrue(body.listeningPort() > 0);
        assertNotNull(body.algorithm());
        assertEquals(body.totalConnections(), body.successfulConnections() + body.failedConnections());

        ResponseEntity<String> dashboard = rest.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, dashboard.getStatusCode());
        assertTrue(dashboard.getBody() != null && dashboard.getBody().contains("NetRoute"));

        ResponseEntity<ApiModels.MetricsView> metrics = rest.getForEntity("/api/metrics", ApiModels.MetricsView.class);
        assertEquals(HttpStatus.OK, metrics.getStatusCode());
        assertNotNull(metrics.getBody());
        assertNotNull(metrics.getBody().traffic());
        assertNotNull(metrics.getBody().connections());
        assertNotNull(metrics.getBody().backends());
        assertNotNull(metrics.getBody().latency());
    }

    @Test
    void algorithmCanBeReadAndChangedThroughTheApi() {
        ResponseEntity<ApiModels.AlgorithmView> initial =
                rest.getForEntity("/api/algorithm", ApiModels.AlgorithmView.class);
        assertEquals(HttpStatus.OK, initial.getStatusCode());
        assertEquals(3, initial.getBody().available().size());

        ResponseEntity<ApiModels.AlgorithmView> changed = rest.exchange(
                "/api/algorithm",
                HttpMethod.PUT,
                new HttpEntity<>(new ApiModels.AlgorithmRequest(AlgorithmType.ROUND_ROBIN)),
                ApiModels.AlgorithmView.class);
        assertEquals(HttpStatus.OK, changed.getStatusCode());
        assertEquals("ROUND_ROBIN", changed.getBody().algorithm());

        ResponseEntity<ApiModels.AlgorithmView> restored = rest.exchange(
                "/api/algorithm",
                HttpMethod.PUT,
                new HttpEntity<>(new ApiModels.AlgorithmRequest(AlgorithmType.ADAPTIVE)),
                ApiModels.AlgorithmView.class);
        assertEquals(HttpStatus.OK, restored.getStatusCode());
        assertEquals("ADAPTIVE", restored.getBody().algorithm());
    }

    @Test
    void backendCanBeAddedDisabledEnabledAndRemoved() {
        String id = "api-lifecycle";
        ApiModels.CreateBackendRequest request = new ApiModels.CreateBackendRequest(
                id, "API Lifecycle Backend", "localhost", 19101, 1, true);

        ResponseEntity<ApiModels.BackendView> created =
                rest.postForEntity("/api/backends", request, ApiModels.BackendView.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertEquals(id, created.getBody().id());

        ResponseEntity<ApiModels.BackendView> fetched =
                rest.getForEntity("/api/backends/" + id, ApiModels.BackendView.class);
        assertEquals(HttpStatus.OK, fetched.getStatusCode());
        assertEquals("localhost", fetched.getBody().host());
        assertEquals(19101, fetched.getBody().port());

        ResponseEntity<ApiModels.BackendView> disabled = rest.exchange(
                "/api/backends/" + id + "/disable", HttpMethod.PUT, null, ApiModels.BackendView.class);
        assertEquals(HttpStatus.OK, disabled.getStatusCode());
        assertEquals("DISABLED", disabled.getBody().state());

        ResponseEntity<ApiModels.BackendView> enabled = rest.exchange(
                "/api/backends/" + id + "/enable", HttpMethod.PUT, null, ApiModels.BackendView.class);
        assertEquals(HttpStatus.OK, enabled.getStatusCode());
        assertFalse("DISABLED".equals(enabled.getBody().state()));

        ResponseEntity<Void> deleted = rest.exchange(
                "/api/backends/" + id, HttpMethod.DELETE, null, Void.class);
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode());

        ResponseEntity<ApiModels.ErrorView> missing =
                rest.getForEntity("/api/backends/" + id, ApiModels.ErrorView.class);
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
        assertNotNull(missing.getBody());
        assertTrue(missing.getBody().message().contains("not found"));
        assertFalse(missing.getBody().message().contains("Exception"));
    }

    @Test
    void invalidInputIsRejectedWithSafeErrors() {
        ApiModels.CreateBackendRequest badPort = new ApiModels.CreateBackendRequest(
                "api-bad-port", "Bad Port", "localhost", 70000, 1, true);
        ResponseEntity<ApiModels.ErrorView> badPortResponse =
                rest.postForEntity("/api/backends", badPort, ApiModels.ErrorView.class);
        assertEquals(HttpStatus.BAD_REQUEST, badPortResponse.getStatusCode());
        assertNotNull(badPortResponse.getBody());
        assertFalse(badPortResponse.getBody().message().contains("Exception"));

        ApiModels.CreateBackendRequest badId = new ApiModels.CreateBackendRequest(
                "bad id!", "Bad Id", "localhost", 19102, 1, true);
        ResponseEntity<ApiModels.ErrorView> badIdResponse =
                rest.postForEntity("/api/backends", badId, ApiModels.ErrorView.class);
        assertEquals(HttpStatus.BAD_REQUEST, badIdResponse.getStatusCode());

        String duplicateId = "api-duplicate";
        ApiModels.CreateBackendRequest valid = new ApiModels.CreateBackendRequest(
                duplicateId, "Duplicate Test", "localhost", 19103, 1, true);
        assertEquals(HttpStatus.CREATED,
                rest.postForEntity("/api/backends", valid, ApiModels.BackendView.class).getStatusCode());
        ResponseEntity<ApiModels.ErrorView> duplicate =
                rest.postForEntity("/api/backends", valid, ApiModels.ErrorView.class);
        assertEquals(HttpStatus.BAD_REQUEST, duplicate.getStatusCode());
        rest.exchange("/api/backends/" + duplicateId, HttpMethod.DELETE, null, Void.class);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<ApiModels.ErrorView> malformed = rest.postForEntity(
                "/api/backends", new HttpEntity<>("{not valid json", headers), ApiModels.ErrorView.class);
        assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
    }

    @Test
    void healthHistoryEventsAndMetricEndpointsReturnLiveData() {
        ResponseEntity<ApiModels.HealthSummary> health =
                rest.getForEntity("/api/health", ApiModels.HealthSummary.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        assertNotNull(health.getBody());

        ResponseEntity<ApiModels.HealthHistoryView> history =
                rest.getForEntity("/api/health/history?limit=10", ApiModels.HealthHistoryView.class);
        assertEquals(HttpStatus.OK, history.getStatusCode());
        assertNotNull(history.getBody());

        assertEquals(HttpStatus.OK,
                rest.getForEntity("/api/metrics/traffic", ApiModels.TrafficView.class).getStatusCode());
        assertEquals(HttpStatus.OK,
                rest.getForEntity("/api/metrics/connections", ApiModels.ConnectionsView.class).getStatusCode());
        assertEquals(HttpStatus.OK,
                rest.getForEntity("/api/metrics/latency", ApiModels.LatencyView.class).getStatusCode());

        ResponseEntity<SystemEvent[]> events =
                rest.getForEntity("/api/events?limit=20", SystemEvent[].class);
        assertEquals(HttpStatus.OK, events.getStatusCode());
        assertNotNull(events.getBody());
        assertTrue(events.getBody().length > 0, "Expected at least the startup event");
        List<SystemEvent> eventList = List.of(events.getBody());
        assertTrue(eventList.stream().anyMatch(event -> event.type().name().equals("SYSTEM_STARTED")));
    }
}
