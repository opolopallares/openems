package io.openems.edge.evse.chargepoint.zaptec;

import static io.openems.common.test.TestUtils.createDummyClock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.osgi.service.event.Event;

import io.openems.common.bridge.http.api.HttpResponse;
import io.openems.common.bridge.http.dummy.DummyBridgeHttpBundle;
import io.openems.common.bridge.http.dummy.DummyBridgeHttpFactory;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.common.test.ComponentTest;
import io.openems.edge.common.test.DummyComponentManager;
import io.openems.edge.common.test.AbstractComponentTest.TestCase;
import io.openems.edge.common.type.Phase.SingleOrThreePhase;

class EvseChargePointZaptecImplTest {

    private static final String BASE =
            "https://api.zaptec.com";

    private static final String INSTALLATION = """
            {
                "AvailableCurrent": 0,
                "MaxCurrent": 16,
                "ActiveChargerCount": 1,
                "AvailableCurrentMode": 0,
                "ThreeToOnePhaseSwitchCurrent": 0,
                "AvailableCurrentPhase1": 0,
                "AvailableCurrentPhase2": 0,
                "AvailableCurrentPhase3": 0
            }
            """;

    private static final String CHARGER_STATE = """
            [
                {
                    "StateId": 710,
                    "ValueAsString": "2",
                    "Timestamp": "2026-12-08T12:00:00"
                },
                {
                    "StateId": 519,
                    "ValueAsString": "4",
                    "Timestamp": "2026-12-08T12:00:00"
                },
                {
                    "StateId": 510,
                    "ValueAsString": "16"
                },
                {
                    "StateId": 718,
                    "ValueAsString": "0"
                },
                {
                    "StateId": 513,
                    "ValueAsString": "0"
                }
            ]
            """;

    private static class SimulatedZaptec {

        String installation = INSTALLATION;
        String chargerState = CHARGER_STATE;

        int failNextWrites = 0;

        final List<String> requests = new ArrayList<>();
        final List<String> writes = new ArrayList<>();

        void register(DummyBridgeHttpBundle http) {
            http.fetcher().addEndpointHandler(endpoint -> {
                requests.add(endpoint.url());

                return switch (endpoint.url()) {
                    case BASE + "/oauth/token" ->
                        HttpResponse.ok("""
                                {
                                    "access_token": "test-token",
                                    "expires_in": 3600
                                }
                                """);

                    case BASE + "/api/installation/test-installation" ->
                        HttpResponse.ok(installation);

                    case BASE + "/api/chargers/test-charger/state" ->
                        HttpResponse.ok(chargerState);

                    case BASE + "/api/installation/test-installation/update" -> {
                        writes.add(endpoint.body());

                        if (failNextWrites > 0) {
                            failNextWrites--;

                            throw new io.openems.common.bridge.http.api.HttpError.ResponseError(
                                    io.openems.common.types.HttpStatus.INTERNAL_SERVER_ERROR,
                                    "Simulated Zaptec write failure");
                        }

                        yield HttpResponse.ok("{}");
                    }

                    default -> throw new AssertionError(
                            "Unexpected HTTP request: " + endpoint.url());
                };
            });
        }
    }

    @Test
    void testInitialPolling() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);
        final var requests = zaptec.requests;

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.isEvConnected());
            assertTrue(abilities.isReadyForCharging());

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    abilities.applySetPoint().phase());

            assertEquals(6, abilities.applySetPoint().min());
            assertEquals(16, abilities.applySetPoint().max());

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            assertEquals(1, requests.stream()
                    .filter(url -> url.endsWith("/oauth/token"))
                    .count());

            assertTrue(requests.contains(
                    BASE + "/api/installation/test-installation"));

            assertTrue(requests.contains(
                    BASE + "/api/chargers/test-charger/state"));

            assertTrue(requests.stream().noneMatch(url ->
                    url.endsWith("/update")
                    || url.contains("/sendCommand/")));

        } finally {
            test.deactivate();
        }
    }
    @Test
    void testPhaseSwitchPendingLimitsCurrent() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(0))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            for (int cycle = 0; cycle < 6; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            for (String body : zaptec.writes) {
                final var json = com.google.gson.JsonParser
                        .parseString(body).getAsJsonObject();

                assertEquals(6, json.get("availableCurrent").getAsInt());
            }

            // Physical phase confirmation
            zaptec.installation = INSTALLATION
                    .replace("\"AvailableCurrent\": 0",
                             "\"AvailableCurrent\": 6")
                    .replace("\"AvailableCurrentPhase1\": 0",
                             "\"AvailableCurrentPhase1\": 6")
                    .replace("\"AvailableCurrentPhase2\": 0",
                             "\"AvailableCurrentPhase2\": 6")
                    .replace("\"AvailableCurrentPhase3\": 0",
                             "\"AvailableCurrentPhase3\": 6")
                    .replace("\"ThreeToOnePhaseSwitchCurrent\": 0",
                             "\"ThreeToOnePhaseSwitchCurrent\": 32");

            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             "2026-12-08T12:01:10");

            clock.leap(121, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(!sut.isPhaseSwitchPending());

            assertEquals(SingleOrThreePhase.SINGLE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            final var lastWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, lastWrite.get("availableCurrent").getAsInt());

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testPhaseSwitchSoftTimeout() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(0))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            for (int cycle = 0; cycle < 24; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            for (String body : zaptec.writes) {
                final var json = com.google.gson.JsonParser
                        .parseString(body).getAsJsonObject();

                assertEquals(6, json.get("availableCurrent").getAsInt());
            }

            // Physical phase confirmation
            zaptec.installation = INSTALLATION
                    .replace("\"AvailableCurrent\": 0",
                             "\"AvailableCurrent\": 6")
                    .replace("\"AvailableCurrentPhase1\": 0",
                             "\"AvailableCurrentPhase1\": 6")
                    .replace("\"AvailableCurrentPhase2\": 0",
                             "\"AvailableCurrentPhase2\": 6")
                    .replace("\"AvailableCurrentPhase3\": 0",
                             "\"AvailableCurrentPhase3\": 6")
                    .replace("\"ThreeToOnePhaseSwitchCurrent\": 0",
                             "\"ThreeToOnePhaseSwitchCurrent\": 32");

            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             "2026-12-08T12:06:01");

            clock.leap(121, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(!sut.isPhaseSwitchPending());

            assertEquals(SingleOrThreePhase.SINGLE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            final var lastWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, lastWrite.get("availableCurrent").getAsInt());

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testPhaseSwitchHardTimeout() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(0))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            for (int cycle = 0; cycle < 59; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            for (String body : zaptec.writes) {
                final var json = com.google.gson.JsonParser
                        .parseString(body).getAsJsonObject();

                assertEquals(6, json.get("availableCurrent").getAsInt());
            }

            // Hard timeout at 600 seconds
            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var stopWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stopWrite.get("availableCurrent").getAsInt());

            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

            final int writesAfterAbort = zaptec.writes.size();

            for (int cycle = 0; cycle < 6; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(!sut.getChargePointAbilities().isReadyForCharging());
            }

            for (int i = writesAfterAbort; i < zaptec.writes.size(); i++) {
                final var json = com.google.gson.JsonParser
                        .parseString(zaptec.writes.get(i))
                        .getAsJsonObject();

                assertEquals(0, json.get("availableCurrent").getAsInt());
            }

            // Late confirmation after hard timeout
            zaptec.installation = INSTALLATION
                    .replace("\"ThreeToOnePhaseSwitchCurrent\": 0",
                             "\"ThreeToOnePhaseSwitchCurrent\": 32");

            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             "2026-12-08T12:11:10");

            final int writesBeforeLateConfirmation = zaptec.writes.size();

            for (int cycle = 0; cycle < 15; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            }

            assertEquals(SingleOrThreePhase.SINGLE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

            for (int i = writesBeforeLateConfirmation;
                    i < zaptec.writes.size(); i++) {

                final var json = com.google.gson.JsonParser
                        .parseString(zaptec.writes.get(i))
                        .getAsJsonObject();

                assertEquals(0, json.get("availableCurrent").getAsInt());
            }


            // Reject stale and malformed disconnect timestamps
            for (String timestamp : java.util.List.of(
                    java.time.LocalDateTime.ofInstant(
                            clock.instant().minusSeconds(300),
                            java.time.ZoneOffset.UTC).toString(),
                    "invalid-timestamp")) {

                zaptec.chargerState = CHARGER_STATE
                        .replace("\"ValueAsString\": \"2\"",
                                 "\"ValueAsString\": \"1\"")
                        .replace("\"ValueAsString\": \"4\"",
                                 "\"ValueAsString\": \"1\"")
                        .replace("2026-12-08T12:00:00", timestamp);

                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                assertTrue(!sut.getChargePointAbilities().isEvConnected());

                // Reconnect must not clear the abort latch
                zaptec.chargerState = CHARGER_STATE
                        .replace("\"ValueAsString\": \"4\"",
                                 "\"ValueAsString\": \"1\"")
                        .replace("2026-12-08T12:00:00",
                                java.time.LocalDateTime.ofInstant(
                                        clock.instant(),
                                        java.time.ZoneOffset.UTC).toString());

                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                assertTrue(sut.getChargePointAbilities().isEvConnected());
                assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

                final int writesBeforeBlockedCharge = zaptec.writes.size();

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(writesBeforeBlockedCharge, zaptec.writes.size());
            }

            // Unplug after hard timeout
            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"2\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             java.time.LocalDateTime.ofInstant(
                                    clock.instant(),
                                    java.time.ZoneOffset.UTC).toString());

            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(!sut.getChargePointAbilities().isEvConnected());
            assertTrue(!sut.isPhaseSwitchPending());

            // Reconnect vehicle
            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             java.time.LocalDateTime.ofInstant(
                                    clock.instant(),
                                    java.time.ZoneOffset.UTC).toString());

            clock.leap(130, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.getChargePointAbilities().isEvConnected());
            assertTrue(sut.getChargePointAbilities().isReadyForCharging());

            final int writesBeforeRestart = zaptec.writes.size();

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(writesBeforeRestart + 1, zaptec.writes.size());

            final var restartWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, restartWrite.get("availableCurrent").getAsInt());

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testPhaseConfirmationAfterAbortDeadline() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(0))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            for (int cycle = 0; cycle < 59; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            for (String body : zaptec.writes) {
                final var json = com.google.gson.JsonParser
                        .parseString(body).getAsJsonObject();

                assertEquals(6, json.get("availableCurrent").getAsInt());
            }


            // Start polling before the hard timeout.
            clock.leap(5, ChronoUnit.SECONDS);

            zaptec.installation = INSTALLATION
                    .replace("\"ThreeToOnePhaseSwitchCurrent\": 0",
                             "\"ThreeToOnePhaseSwitchCurrent\": 32");

            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"4\"",
                             "\"ValueAsString\": \"1\"")
                    .replace("2026-12-08T12:00:00",
                             "2026-12-08T12:11:10");

            clock.leap(4, ChronoUnit.SECONDS);

            // Cross the polling interval but not the abort deadline.
            // Polling interval is 10 seconds, so start the request
            // in the preceding cycle instead.
            clock.leap(2, ChronoUnit.SECONDS);

            // Process a late confirmation without running the watchdog.
            var method = EvseChargePointZaptecImpl.class
                    .getDeclaredMethod("processStates",
                            com.google.gson.JsonArray.class);

            method.setAccessible(true);

            method.invoke(sut,
                    com.google.gson.JsonParser
                            .parseString(zaptec.chargerState)
                            .getAsJsonArray());

            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

            final int writesBeforeStop = zaptec.writes.size();

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .build());

            assertEquals(writesBeforeStop, zaptec.writes.size());

            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var stopWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stopWrite.get("availableCurrent").getAsInt());
            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testHardTimeoutStopRetry() throws Exception {
        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new EvseChargePointZaptecImpl();

        final var test = new ComponentTest(sut)
                .addReference("componentManager",
                        new DummyComponentManager(clock))
                .addReference("httpBridgeFactory", http.factory())
                .activate(MyConfig.create()
                        .setId("evseChargePoint0")
                        .setUsername("test-user")
                        .setPassword("test-password")
                        .setChargerId("test-charger")
                        .setInstallationId("test-installation")
                        .setReadOnly(false)
                        .setStartWithExternalControl(false)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        try {
            clock.leap(301, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            final var abilities = sut.getChargePointAbilities();

            assertTrue(abilities.phaseSwitch() != null);
            assertTrue(abilities.phaseSwitch().currentlyAvailable());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(0))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            for (int cycle = 0; cycle < 59; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

            for (String body : zaptec.writes) {
                final var json = com.google.gson.JsonParser
                        .parseString(body).getAsJsonObject();

                assertEquals(6, json.get("availableCurrent").getAsInt());
            }

            // Reject the first hard timeout stop command
            zaptec.failNextWrites = 1;

            final int writesBeforeAbort = zaptec.writes.size();

            for (int attempt = 0; attempt < 2; attempt++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                assertEquals(writesBeforeAbort + attempt + 1,
                        zaptec.writes.size());

                assertEquals(0, zaptec.failNextWrites);

                final var write = com.google.gson.JsonParser
                        .parseString(zaptec.writes.getLast())
                        .getAsJsonObject();

                assertEquals(0, write.get("availableCurrent").getAsInt());

                assertTrue(!sut.getChargePointAbilities()
                        .isReadyForCharging());

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(16)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(writesBeforeAbort + attempt + 1,
                        zaptec.writes.size());
            }

        } finally {
            test.deactivate();
        }
    }

}
