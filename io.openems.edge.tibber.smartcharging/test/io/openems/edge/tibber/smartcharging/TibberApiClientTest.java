package io.openems.edge.tibber.smartcharging;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.common.bridge.http.api.HttpResponse;
import io.openems.common.bridge.http.dummy.DummyBridgeHttp;

class TibberApiClientTest {

    private static class SimulatedTibber extends DummyBridgeHttp {

        boolean enabled = true;
        String status = "on";
        boolean resumeAvailable = true;

        static final String RESUME_ACTION =
                "grpc.vehicle.enableSmartCharging:test-vehicle";

        int loginRequests;
        int statusRequests;
        int mutationRequests;

        enum Failure {
            NONE,
            BEFORE_MUTATION,
            MUTATION_NOT_APPLIED,
            MUTATION_APPLIED,
            READBACK
        }

        Failure failure = Failure.NONE;

        private static CompletableFuture<HttpResponse<String>> timeout() {
            return CompletableFuture.failedFuture(
                    new java.util.concurrent.TimeoutException(
                            "Simulated HTTP timeout"));
        }

        @Override
        public CompletableFuture<HttpResponse<String>> request(Endpoint endpoint) {

            if (endpoint.url().endsWith("/v1/login.credentials")) {
                this.loginRequests++;

                var claims = new JsonObject();
                claims.addProperty("exp",
                        Instant.now().plusSeconds(3600).getEpochSecond());

                String payload = Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(claims.toString()
                                .getBytes(StandardCharsets.UTF_8));

                var response = new JsonObject();
                response.addProperty("token", "e30." + payload + ".test");

                return ok(response.toString());
            }

            assertTrue(endpoint.url().endsWith("/v4/gql"));
            assertTrue(endpoint.properties().get("Authorization")
                    .startsWith("Bearer "));

            var body = JsonParser.parseString(endpoint.body())
                    .getAsJsonObject();

            String query = body.get("query").getAsString();
            var variables = body.getAsJsonObject("variables");

            if (query.startsWith("mutation")) {
                this.mutationRequests++;

                if (this.failure == Failure.MUTATION_NOT_APPLIED) {
                    return timeout();
                }

                assertEquals("test-vehicle",
                        variables.get("vehicleId").getAsString());
                assertEquals("test-home",
                        variables.get("homeId").getAsString());

                var setting = variables.getAsJsonArray("settings")
                        .get(0).getAsJsonObject();

                if ("action".equals(setting.get("key").getAsString())) {
                    assertEquals(RESUME_ACTION,
                            setting.get("value").getAsString());
                    assertTrue(this.enabled);
                    assertTrue(this.resumeAvailable);
                    assertEquals("suspended", this.status);

                    this.status = "on";
                } else {
                    assertEquals("offline.vehicle.smartCharging.isEnabled",
                            setting.get("key").getAsString());

                    this.enabled = setting.get("value").getAsBoolean();
                    this.status = this.enabled ? "on" : "off";
                }

                if (this.failure == Failure.MUTATION_APPLIED) {
                    return timeout();
                }

                return ok("""
                        {
                          "data": {
                            "me": {
                              "setVehicleSettings": {
                                "id": "test-vehicle"
                              }
                            }
                          }
                        }
                        """);
            }

            assertTrue(query.startsWith("query"));
            assertEquals("test-vehicle",
                    variables.get("id").getAsString());

            this.statusRequests++;

            if (this.failure == Failure.BEFORE_MUTATION
                    && this.statusRequests == 1) {
                return timeout();
            }

            if (this.failure == Failure.READBACK
                    && this.mutationRequests > 0) {
                return timeout();
            }

            return ok("""
                    {
                      "data": {
                        "me": {
                          "vehicle": {
                            "id": "test-vehicle",
                            "chargingStatus": "notCharging",
                            "smartChargingStatus": "%s",
                            "battery": {"level": 50},
                            "userSettings": [
                              {
                                "key": "offline.vehicle.smartCharging.isEnabled",
                                "value": %s
                              }
                            ],
                            "actionButtons": %s
                          }
                        }
                      }
                    }
                    """.formatted(this.status, this.enabled,
                            this.enabled
                                    && "suspended".equals(this.status)
                                    && this.resumeAvailable
                            ? """
                              [{"enabled": true, "action": "%s"}]
                              """.formatted(RESUME_ACTION)
                            : "[]"));
        }

        private static CompletableFuture<HttpResponse<String>> ok(
                String body) {
            return CompletableFuture.completedFuture(
                    HttpResponse.ok(body));
        }

        TibberApiClient createClient() {
            return new TibberApiClient(
                    this,
                    "test@example.invalid",
                    "test-password",
                    "test-home",
                    "test-vehicle",
                    10);
        }
    }

    @Test
    void testAlreadyDisabled() throws Exception {
        var server = new SimulatedTibber();
        server.enabled = false;
        server.status = "off";

        var result = server.createClient()
                .disableForHandover()
                .get(5, TimeUnit.SECONDS);

        assertEquals(
                TibberSmartCharging.DisableResult.ALREADY_DISABLED,
                result.result());

        assertFalse(TibberApiClient.enabled(result.vehicle()));
        assertEquals(1, server.loginRequests);
        assertEquals(1, server.statusRequests);
        assertEquals(0, server.mutationRequests);
    }

    @Test
    void testSuspended() throws Exception {
        var server = new SimulatedTibber();
        server.status = "suspended";

        var result = server.createClient()
                .disableForHandover()
                .get(5, TimeUnit.SECONDS);

        assertEquals(
                TibberSmartCharging.DisableResult.SUSPENDED,
                result.result());

        assertTrue(TibberApiClient.enabled(result.vehicle()));
        assertEquals("suspended", server.status);
        assertEquals(1, server.loginRequests);
        assertEquals(1, server.statusRequests);
        assertEquals(0, server.mutationRequests);
    }

    @Test
    void testSuccessfulDisable() throws Exception {
        var server = new SimulatedTibber();

        var result = server.createClient()
                .disableForHandover()
                .get(5, TimeUnit.SECONDS);

        assertEquals(
                TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST,
                result.result());

        assertFalse(TibberApiClient.enabled(result.vehicle()));
        assertFalse(server.enabled);
        assertEquals("off", server.status);
        assertEquals("off", result.vehicle()
                .get("smartChargingStatus").getAsString());

        assertEquals(1, server.loginRequests);
        assertEquals(2, server.statusRequests);
        assertEquals(1, server.mutationRequests);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value = SimulatedTibber.Failure.class,
            names = {"NONE"},
            mode = org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE)
    void testHttpFailure(SimulatedTibber.Failure failure) {
        var server = new SimulatedTibber();
        server.failure = failure;

        var client = server.createClient();

        var exception = assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> client.disableForHandover()
                        .get(5, TimeUnit.SECONDS));

        var commandError = assertInstanceOf(
                TibberCommandException.class,
                exception.getCause());

        assertInstanceOf(
                java.util.concurrent.TimeoutException.class,
                commandError.getCause());

        var expectedOutcome = switch (failure) {
            case BEFORE_MUTATION ->
                TibberCommandException.Outcome.NOT_EXECUTED;
            case MUTATION_NOT_APPLIED, MUTATION_APPLIED ->
                TibberCommandException.Outcome.OUTCOME_UNKNOWN;
            case READBACK ->
                TibberCommandException.Outcome.ACKNOWLEDGED;
            default -> throw new AssertionError(failure);
        };

        assertEquals(expectedOutcome, commandError.getOutcome());

        switch (failure) {
            case BEFORE_MUTATION -> {
                assertEquals(1, server.statusRequests);
                assertEquals(0, server.mutationRequests);
                assertTrue(server.enabled);
                assertEquals("on", server.status);
            }
            case MUTATION_NOT_APPLIED -> {
                assertEquals(1, server.statusRequests);
                assertEquals(1, server.mutationRequests);
                assertTrue(server.enabled);
                assertEquals("on", server.status);
            }
            case MUTATION_APPLIED -> {
                assertEquals(1, server.statusRequests);
                assertEquals(1, server.mutationRequests);
                assertFalse(server.enabled);
                assertEquals("off", server.status);
            }
            case READBACK -> {
                assertEquals(2, server.statusRequests);
                assertEquals(1, server.mutationRequests);
                assertFalse(server.enabled);
                assertEquals("off", server.status);
            }
            default -> fail("Unexpected failure scenario");
        }

        assertEquals(1, server.loginRequests);
    }

    @Test
    void testSetEnabled() throws Exception {
        var server = new SimulatedTibber();
        var client = server.createClient();

        // Already enabled: no mutation required.
        var result = client.setEnabled(true)
                .get(5, TimeUnit.SECONDS);

        assertTrue(TibberApiClient.enabled(result));
        assertEquals(1, server.statusRequests);
        assertEquals(0, server.mutationRequests);

        // Disable Smart Charging.
        result = client.setEnabled(false)
                .get(5, TimeUnit.SECONDS);

        assertFalse(TibberApiClient.enabled(result));
        assertFalse(server.enabled);
        assertEquals("off", server.status);
        assertEquals(3, server.statusRequests);
        assertEquals(1, server.mutationRequests);

        // Already disabled: no redundant mutation.
        result = client.setEnabled(false)
                .get(5, TimeUnit.SECONDS);

        assertFalse(TibberApiClient.enabled(result));
        assertEquals(4, server.statusRequests);
        assertEquals(1, server.mutationRequests);

        // Restore Smart Charging.
        result = client.setEnabled(true)
                .get(5, TimeUnit.SECONDS);

        assertTrue(TibberApiClient.enabled(result));
        assertTrue(server.enabled);
        assertEquals("on", server.status);
        assertEquals(6, server.statusRequests);
        assertEquals(2, server.mutationRequests);

        // All requests reuse the same authentication token.
        assertEquals(1, server.loginRequests);
    }

    @Test
    void testResume() throws Exception {
        var server = new SimulatedTibber();
        server.status = "suspended";

        var client = server.createClient();

        var result = client.resume()
                .get(5, TimeUnit.SECONDS);

        assertTrue(TibberApiClient.enabled(result));
        assertEquals("on", server.status);
        assertEquals("on", result.get("smartChargingStatus").getAsString());
        assertEquals(2, server.statusRequests);
        assertEquals(1, server.mutationRequests);

        // Already resumed: no redundant mutation.
        result = client.resume()
                .get(5, TimeUnit.SECONDS);

        assertEquals("on", result.get("smartChargingStatus").getAsString());
        assertEquals(3, server.statusRequests);
        assertEquals(1, server.mutationRequests);
        assertEquals(1, server.loginRequests);
    }

    @Test
    void testResumeUnavailable() {
        var server = new SimulatedTibber();
        server.status = "suspended";
        server.resumeAvailable = false;

        var client = server.createClient();

        var error = assertThrows(
                java.util.concurrent.ExecutionException.class,
                () -> client.resume().get(5, TimeUnit.SECONDS));

        assertInstanceOf(IllegalStateException.class, error.getCause());
        assertEquals("Resume unavailable", error.getCause().getMessage());

        assertTrue(server.enabled);
        assertEquals("suspended", server.status);
        assertEquals(1, server.statusRequests);
        assertEquals(0, server.mutationRequests);
    }
}
