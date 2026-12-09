package io.openems.edge.tibber.smartcharging;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.osgi.service.event.Event;

import com.google.gson.JsonObject;

import io.openems.common.bridge.http.api.BridgeHttpFactory;
import io.openems.common.bridge.http.api.HttpResponse;
import io.openems.common.bridge.http.dummy.DummyBridgeHttp;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.common.test.ComponentTest;

class TibberSmartChargingImplTest {

    private static class ControlledHttp extends DummyBridgeHttp {

        final CompletableFuture<HttpResponse<String>> response =
                new CompletableFuture<>();

        final CompletableFuture<HttpResponse<String>> mutationResponse =
                new CompletableFuture<>();

        final CompletableFuture<HttpResponse<String>> readbackResponse =
                new CompletableFuture<>();

        int statusRequests;
        int mutationRequests;

        @Override
        public CompletableFuture<HttpResponse<String>> request(
                Endpoint endpoint) {

            if (endpoint.url().endsWith("/v1/login.credentials")) {
                var claims = new JsonObject();
                claims.addProperty("exp",
                        Instant.now().plusSeconds(3600).getEpochSecond());

                String payload = Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(claims.toString()
                                .getBytes(StandardCharsets.UTF_8));

                var result = new JsonObject();
                result.addProperty("token", "e30." + payload + ".test");

                return CompletableFuture.completedFuture(
                        HttpResponse.ok(result.toString()));
            }

            assertTrue(endpoint.url().endsWith("/v4/gql"));
            var body = com.google.gson.JsonParser
                    .parseString(endpoint.body()).getAsJsonObject();

            String query = body.get("query").getAsString();

            if (query.startsWith("mutation")) {
                this.mutationRequests++;
                return this.mutationResponse;
            }

            assertTrue(query.startsWith("query"));
            this.statusRequests++;

            return this.statusRequests == 1
                    ? this.response
                    : this.readbackResponse;
        }

        void completeStatus(boolean enabled) {
            this.response.complete(statusResponse(enabled));
        }

        void completeReadback(boolean enabled) {
            this.readbackResponse.complete(statusResponse(enabled));
        }

        void acknowledgeMutation() {
            this.mutationResponse.complete(HttpResponse.ok("""
                    {
                      "data": {
                        "me": {
                          "setVehicleSettings": {
                            "id": "test-vehicle"
                          }
                        }
                      }
                    }
                    """));
        }

        private static HttpResponse<String> statusResponse(boolean enabled) {
            return HttpResponse.ok("""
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
                            "actionButtons": []
                          }
                        }
                      }
                    }
                    """.formatted(enabled ? "on" : "off", enabled));
        }
    }

    private static ComponentTest activate(
            TibberSmartChargingImpl sut,
            BridgeHttpFactory factory) throws Exception {

        return new ComponentTest(sut)
                .addReference("httpBridgeFactory", factory)
                .activate(MyConfig.create()
                        .setId("tibberSmartCharging0")
                        .setEnabled(true)
                        .setReadOnly(false)
                        .setEmail("test@example.invalid")
                        .setPassword("test-password")
                        .setHomeId("test-home")
                        .setVehicleId("test-vehicle")
                        .setPollingIntervalSeconds(60)
                        .setHttpTimeoutSeconds(10)
                        .build());
    }

    private static void poll(TibberSmartChargingImpl sut) {
        sut.handleEvent(new Event(
                EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                Map.of()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testLateCallbackAfterReactivation(boolean failOldRequest)
            throws Exception {

        var oldHttp = new ControlledHttp();
        var newHttp = new ControlledHttp();

        var factory = mock(BridgeHttpFactory.class);
        when(factory.get()).thenReturn(oldHttp, newHttp);

        var sut = new TibberSmartChargingImpl();

        // First lifecycle: leave the HTTP request outstanding.
        var first = activate(sut, factory);

        try {
            poll(sut);

            assertEquals(1, oldHttp.statusRequests);
            assertFalse(oldHttp.response.isDone());
        } finally {
            first.deactivate();
        }

        // Reactivate the SAME Java component instance.
        var second = activate(sut, factory);

        try {
            poll(sut);

            assertEquals(1, newHttp.statusRequests);
            assertFalse(newHttp.response.isDone());

            var before = sut.getStatusSnapshot();
            assertFalse(before.isValid());

            // Complete the old request while the new one is pending.
            if (failOldRequest) {
                oldHttp.response.completeExceptionally(
                        new TimeoutException("Old lifecycle timeout"));
            } else {
                oldHttp.completeStatus(false);
            }

            // The old callback must not publish any snapshot.
            assertEquals(before, sut.getStatusSnapshot());

            // The new request must still own the pending flag.
            var busy = assertThrows(ExecutionException.class,
                    () -> sut.disableForHandover()
                            .get(5, TimeUnit.SECONDS));

            var commandError = assertInstanceOf(
                    TibberCommandException.class, busy.getCause());

            assertEquals(
                    TibberCommandException.Outcome.NOT_EXECUTED,
                    commandError.getOutcome());

            assertEquals("Tibber busy",
                    commandError.getCause().getMessage());

            assertEquals(1, newHttp.statusRequests);

            // Complete the current lifecycle normally.
            newHttp.completeStatus(true);

            var after = sut.getStatusSnapshot();

            assertTrue(after.isValid());
            assertEquals(Boolean.TRUE, after.enabled());
            assertEquals("on", after.status());
            assertFalse(after.communicationFailed());
            assertEquals(before.generation() + 1, after.generation());

            // No stale pending flag or retry cooldown may remain.
            // The current status already satisfies this command.
            sut.setSmartChargingEnabled(true)
                    .get(5, TimeUnit.SECONDS);

            assertEquals(1, newHttp.statusRequests);

        } finally {
            second.deactivate();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void testMutationAcrossLifecycle(int deactivateAt)
            throws Exception {

        var oldHttp = new ControlledHttp();
        var newHttp = new ControlledHttp();

        var factory = mock(BridgeHttpFactory.class);
        when(factory.get()).thenReturn(oldHttp, newHttp);

        var sut = new TibberSmartChargingImpl();

        CompletableFuture<TibberSmartCharging.DisableResult> command;

        var first = activate(sut, factory);

        try {
            command = sut.disableForHandover();

            assertEquals(1, oldHttp.statusRequests);
            assertEquals(0, oldHttp.mutationRequests);
            assertFalse(command.isDone());

            if (deactivateAt >= 1) {
                oldHttp.completeStatus(true);

                assertEquals(1, oldHttp.mutationRequests);
                assertFalse(command.isDone());
            }

            if (deactivateAt >= 2) {
                oldHttp.acknowledgeMutation();

                assertEquals(2, oldHttp.statusRequests);
                assertFalse(command.isDone());
            }

        } finally {
            first.deactivate();
        }

        var second = activate(sut, factory);

        try {
            poll(sut);

            assertEquals(1, newHttp.statusRequests);
            assertEquals(0, newHttp.mutationRequests);

            var before = sut.getStatusSnapshot();

            switch (deactivateAt) {
                case 0 -> {
                    // Initial status arrives after deactivation.
                    oldHttp.completeStatus(true);

                    var error = assertThrows(
                            ExecutionException.class,
                            () -> command.get(5, TimeUnit.SECONDS));

                    var cause = assertInstanceOf(
                            TibberCommandException.class,
                            error.getCause());

                    assertEquals(
                            TibberCommandException.Outcome.NOT_EXECUTED,
                            cause.getOutcome());

                    assertEquals(0, oldHttp.mutationRequests);
                    assertEquals(1, oldHttp.statusRequests);
                }

                case 1 -> {
                    // Already dispatched mutation is acknowledged late.
                    oldHttp.acknowledgeMutation();

                    assertEquals(2, oldHttp.statusRequests);
                    assertFalse(command.isDone());

                    oldHttp.completeReadback(false);

                    assertEquals(
                            TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST,
                            command.get(5, TimeUnit.SECONDS));

                    assertEquals(1, oldHttp.mutationRequests);
                }

                case 2 -> {
                    // Mutation was acknowledged, but readback fails.
                    oldHttp.readbackResponse.completeExceptionally(
                            new TimeoutException("Old readback timeout"));

                    var error = assertThrows(
                            ExecutionException.class,
                            () -> command.get(5, TimeUnit.SECONDS));

                    var cause = assertInstanceOf(
                            TibberCommandException.class,
                            error.getCause());

                    assertEquals(
                            TibberCommandException.Outcome.ACKNOWLEDGED,
                            cause.getOutcome());

                    assertEquals(1, oldHttp.mutationRequests);
                }

                default -> throw new AssertionError();
            }

            // No old command may modify the new lifecycle.
            assertEquals(before, sut.getStatusSnapshot());

            var busy = assertThrows(
                    ExecutionException.class,
                    () -> sut.disableForHandover()
                            .get(5, TimeUnit.SECONDS));

            var busyCause = assertInstanceOf(
                    TibberCommandException.class,
                    busy.getCause());

            assertEquals("Tibber busy",
                    busyCause.getCause().getMessage());

            assertEquals(1, newHttp.statusRequests);
            assertEquals(0, newHttp.mutationRequests);

            newHttp.completeStatus(true);

            var after = sut.getStatusSnapshot();

            assertTrue(after.isValid());
            assertEquals("on", after.status());
            assertEquals(before.generation() + 1,
                    after.generation());
            assertEquals(before.lifecycleEpoch(),
                    after.lifecycleEpoch());

        } finally {
            second.deactivate();
        }
    }
}
