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

        boolean failChargerPoll = false;
        boolean failInstallationPoll = false;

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

                    case BASE + "/api/installation/test-installation" -> {
                    if (failInstallationPoll) {
                        throw new io.openems.common.bridge.http.api.HttpError.ResponseError(
                                io.openems.common.types.HttpStatus.INTERNAL_SERVER_ERROR,
                                "Simulated Zaptec failInstallationPoll");
                    }
                    yield HttpResponse.ok(installation);
                }

                    case BASE + "/api/chargers/test-charger/state" -> {
                    if (failChargerPoll) {
                        throw new io.openems.common.bridge.http.api.HttpError.ResponseError(
                                io.openems.common.types.HttpStatus.INTERNAL_SERVER_ERROR,
                                "Simulated Zaptec failChargerPoll");
                    }
                    yield HttpResponse.ok(chargerState);
                }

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
    void testRestCommunicationFailureAndRecovery() throws Exception {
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

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(abilities.isReadyForCharging());
            assertEquals(0, zaptec.writes.size());

            // Charger failure, installation failure, complete failure,
            // partial recovery and finally complete recovery.
            final boolean[][] scenarios = {
                    {true, false},
                    {false, true},
                    {true, true},
                    {false, true},
                    {false, false}
            };

            for (boolean[] scenario : scenarios) {
                zaptec.failChargerPoll = scenario[0];
                zaptec.failInstallationPoll = scenario[1];

                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                final boolean healthy = !scenario[0] && !scenario[1];

                assertEquals(healthy, sut.isRestCommunicationHealthy());

                if (!healthy) {
                    // Previously valid actions must not bypass REST health.
                    for (int amps : new int[] {16, 0}) {
                        sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                                .from(abilities)
                                .setApplySetPointInAmpere(amps)
                                .build());

                        for (int i = 0; i < 10; i++) {
                            http.runTasksImmediately();
                        }

                        assertEquals(0, zaptec.writes.size());
                    }
                }
            }

            // Allow the regular write interval to elapse.
            clock.leap(130, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());

            final var write = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, write.get("availableCurrent").getAsInt());

        } finally {
            test.deactivate();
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
    void testExternalControlPreparationRetry() throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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

            // Reject the first external control preparation command.
            zaptec.failNextWrites = 1;
            clock.leap(10, ChronoUnit.SECONDS);

            assertTrue(!sut.prepareExternalControl());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());
            assertEquals(0, zaptec.failNextWrites);
            assertTrue(sut.isPhaseSwitchPending());

            // No immediate retry and no positive local setpoint.
            assertTrue(!sut.prepareExternalControl());

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());

            // Retry after the write cooldown.
            clock.leap(10, ChronoUnit.SECONDS);

            assertTrue(!sut.prepareExternalControl());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(3, zaptec.writes.size());

            final var stopWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stopWrite.get("availableCurrent").getAsInt());
            assertEquals(0, stopWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            // HTTP acceptance alone must not complete the handover.
            assertTrue(!sut.prepareExternalControl());
            assertTrue(sut.isPhaseSwitchPending());

            // Reject positive local setpoints during preparation.
            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(3, zaptec.writes.size());

            // Confirm zero current and three-phase configuration.
            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.prepareExternalControl());
            assertTrue(!sut.isPhaseSwitchPending());
            assertTrue(sut.getChargePointAbilities().isReadyForCharging());

            sut.setExternalControlActive(true);

            assertTrue(sut.isControlQuiescent());
            assertEquals(3, zaptec.writes.size());

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testExternalControlDuringPhaseSwitch() throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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

            // Request external control while phase switching is pending.
            clock.leap(10, ChronoUnit.SECONDS);

            assertTrue(!sut.prepareExternalControl());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());

            final var stopWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stopWrite.get("availableCurrent").getAsInt());
            assertEquals(0, stopWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            // HTTP acceptance alone must not complete the handover.
            assertTrue(!sut.prepareExternalControl());
            assertTrue(sut.isPhaseSwitchPending());

            // Reject positive local setpoints during preparation.
            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());

            // Confirm zero current and three-phase configuration.
            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.prepareExternalControl());
            assertTrue(!sut.isPhaseSwitchPending());
            assertTrue(sut.getChargePointAbilities().isReadyForCharging());

            sut.setExternalControlActive(true);

            assertTrue(sut.isControlQuiescent());
            assertEquals(2, zaptec.writes.size());

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testExternalControlQuiescenceDuringPendingWrite() throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            assertTrue(sut.isPhaseSwitchPending());
            assertTrue(!sut.isControlQuiescent());

            // External control requested before the HTTP callback.
            sut.setExternalControlActive(true);

            assertTrue(!sut.isControlQuiescent());
            assertTrue(sut.isPhaseSwitchPending());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());

            // The write is complete, but physical phase confirmation
            // is still outstanding.
            assertTrue(sut.isPhaseSwitchPending());
            assertTrue(sut.isControlQuiescent());

            // Discard the obsolete phase target after the write completes.
            sut.setExternalControlActive(true);

            assertTrue(!sut.isPhaseSwitchPending());
            assertTrue(sut.isControlQuiescent());
            assertEquals(1, zaptec.writes.size());

            // Discarding the target must not change the reported phase.
            assertEquals(abilities.applySetPoint().phase(),
                    sut.getChargePointAbilities().applySetPoint().phase());

            // Reject both positive and zero local setpoints.
            for (int amps : new int[] {16, 0}) {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(1, zaptec.writes.size());
                assertTrue(sut.isControlQuiescent());
            }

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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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

            clock.leap(10, ChronoUnit.SECONDS);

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

            final java.util.function.IntConsumer applyCurrent = amps -> {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final java.util.function.IntConsumer advance = seconds -> {
                clock.leap(seconds, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final int baseline = zaptec.writes.size();

            // A failed update must respect retry backoff.
            zaptec.failNextWrites = 1;
            applyCurrent.accept(7);
            assertEquals(baseline + 1, zaptec.writes.size());

            applyCurrent.accept(7);
            assertEquals(baseline + 1, zaptec.writes.size());

            advance.accept(9);
            test.next(new TestCase());
            applyCurrent.accept(7);
            assertEquals(baseline + 1, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());
            applyCurrent.accept(7);
            assertEquals(baseline + 2, zaptec.writes.size());
            assertEquals(0, zaptec.failNextWrites);

            // Multiple ramp updates within the acceleration window.
            advance.accept(9);
            test.next(new TestCase());
            applyCurrent.accept(10);
            assertEquals(baseline + 2, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());
            applyCurrent.accept(10);
            assertEquals(baseline + 3, zaptec.writes.size());

            advance.accept(10);
            test.next(new TestCase());
            applyCurrent.accept(13);
            assertEquals(baseline + 4, zaptec.writes.size());

            advance.accept(10);
            test.next(new TestCase());
            applyCurrent.accept(16);
            assertEquals(baseline + 5, zaptec.writes.size());

            // At 60 seconds the acceleration window expires.
            advance.accept(20);
            test.next(new TestCase());
            applyCurrent.accept(12);
            assertEquals(baseline + 5, zaptec.writes.size());

            // Normal throttling is measured from the last write.
            advance.accept(99);
            test.next(new TestCase());
            applyCurrent.accept(12);
            assertEquals(baseline + 5, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());
            applyCurrent.accept(12);
            assertEquals(baseline + 6, zaptec.writes.size());

            // Verify the actual transmitted currents.
            final int[] expected = {7, 7, 10, 13, 16, 12};

            for (int i = 0; i < expected.length; i++) {
                final var json = com.google.gson.JsonParser
                        .parseString(zaptec.writes.get(baseline + i))
                        .getAsJsonObject();

                assertEquals(expected[i],
                        json.get("availableCurrent").getAsInt());
            }

        } finally {
            test.deactivate();
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"STOP", "SUSPEND", "EXTERNAL"})
    void testPostPhaseAccelerationSafety(String scenario) throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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

            clock.leap(10, ChronoUnit.SECONDS);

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

            final java.util.function.IntConsumer applyCurrent = amps -> {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final java.util.function.IntConsumer advance = seconds -> {
                clock.leap(seconds, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final int baseline = zaptec.writes.size();

            if ("STOP".equals(scenario)) {
                zaptec.failNextWrites = 1;
                applyCurrent.accept(16);
                assertEquals(baseline + 1, zaptec.writes.size());
                assertEquals(0, zaptec.failNextWrites);

                // Stop must not be delayed by positive-current backoff.
                applyCurrent.accept(0);
                assertEquals(baseline + 2, zaptec.writes.size());

                final var stop = com.google.gson.JsonParser
                        .parseString(zaptec.writes.getLast())
                        .getAsJsonObject();

                assertEquals(0, stop.get("availableCurrent").getAsInt());

                applyCurrent.accept(16);
                assertEquals(baseline + 2, zaptec.writes.size());

                return;
            }

            // Establish a successful write inside the acceleration window.
            applyCurrent.accept(7);
            assertEquals(baseline + 1, zaptec.writes.size());

            switch (scenario) {
            case "SUSPEND":
                sut.setControlSuspended(true);
                sut.setControlSuspended(false);
                break;
            case "EXTERNAL":
                sut.setExternalControlActive(true);
                sut.setExternalControlActive(false);
                break;
            default:
                throw new AssertionError(scenario);
            }

            // Still inside the original acceleration window.
            advance.accept(10);
            test.next(new TestCase());
            applyCurrent.accept(16);
            assertEquals(baseline + 1, zaptec.writes.size());

            // The normal 120-second interval must apply again.
            advance.accept(109);
            test.next(new TestCase());
            applyCurrent.accept(16);
            assertEquals(baseline + 1, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());
            applyCurrent.accept(16);
            assertEquals(baseline + 2, zaptec.writes.size());

            final var lastWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, lastWrite.get("availableCurrent").getAsInt());

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testPhaseSwitchTransitionPowerBudget() throws Exception {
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

            // No phase switch without sufficient transition power.
            for (int budget : new int[] {0, 4139}) {
                final int writesBefore = zaptec.writes.size();

                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(16)
                        .setPhaseSwitchPowerBudgetInWatt(budget)
                        .setPhaseSwitch(abilities.phaseSwitch())
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(!sut.isPhaseSwitchPending());

                for (int i = writesBefore; i < zaptec.writes.size(); i++) {
                    final var write = com.google.gson.JsonParser
                            .parseString(zaptec.writes.get(i))
                            .getAsJsonObject();

                    assertEquals(0, write.get("availableCurrent").getAsInt());
                    assertTrue(!write.has("threeToOnePhaseSwitchCurrent"));
                }

                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());
            }

            final int writesBeforeSwitch = zaptec.writes.size();

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .setPhaseSwitchPowerBudgetInWatt(4140)
                    .setPhaseSwitch(abilities.phaseSwitch())
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(writesBeforeSwitch + 1, zaptec.writes.size());
            assertTrue(sut.isPhaseSwitchPending());

            final var firstWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.get(writesBeforeSwitch))
                    .getAsJsonObject();

            assertEquals(6, firstWrite.get("availableCurrent").getAsInt());
            assertEquals(32, firstWrite
                    .get("threeToOnePhaseSwitchCurrent").getAsInt());

            // Budget disappears, remains insufficient, then returns.
            for (int budget : new int[] {4140, 0, 4139, 4140, 0, 4140}) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                final int writesBefore = zaptec.writes.size();

                // Deliberately request 16 A to verify the driver-side guard.
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(16)
                        .setPhaseSwitchPowerBudgetInWatt(budget)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());

                final int expectedCurrent = budget >= 4140 ? 6 : 0;

                final var lastWrite = com.google.gson.JsonParser
                        .parseString(zaptec.writes.getLast())
                        .getAsJsonObject();

                assertEquals(expectedCurrent,
                        lastWrite.get("availableCurrent").getAsInt());

                // No repeated phase switch command during the transition.
                for (int i = writesBefore; i < zaptec.writes.size(); i++) {
                    final var write = com.google.gson.JsonParser
                            .parseString(zaptec.writes.get(i))
                            .getAsJsonObject();

                    assertTrue(!write.has("threeToOnePhaseSwitchCurrent"));
                    assertEquals(expectedCurrent,
                            write.get("availableCurrent").getAsInt());
                }
            }

            assertEquals(SingleOrThreePhase.THREE_PHASE,
                    sut.getChargePointAbilities().applySetPoint().phase());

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

            clock.leap(10, ChronoUnit.SECONDS);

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

            // The acceleration window must still enforce its write interval.
            final int writesAfterConfirmation = zaptec.writes.size();

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(10)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(writesAfterConfirmation, zaptec.writes.size());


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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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
    void testSuspendedControlPreservesPhaseWatchdog() throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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

            for (int cycle = 0; cycle < 56; cycle++) {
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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

            // Suspend local control before the hard timeout.
            sut.setControlSuspended(true);

            assertTrue(sut.isPhaseSwitchPending());
            assertTrue(!sut.isPhaseAbortLatched());

            final int writesBeforeSuspension = zaptec.writes.size();

            // Regular actions must be blocked even with healthy REST.
            assertTrue(sut.isRestCommunicationHealthy());

            for (int amps : new int[] {16, 0}) {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(abilities)
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(writesBeforeSuspension, zaptec.writes.size());
            }

            // Lose charger communication while installation REST remains available.
            zaptec.failChargerPoll = true;

            // Establish the communication failure before the hard timeout.
            for (int cycle = 0; cycle < 3; cycle++) {
                clock.leap(10, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                test.next(new TestCase());

                assertTrue(!sut.isRestCommunicationHealthy());
                assertTrue(sut.isPhaseSwitchPending());
                assertTrue(!sut.isPhaseAbortLatched());
                assertEquals(writesBeforeSuspension, zaptec.writes.size());
            }

            // The watchdog must remain active during suspension.
            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(!sut.isRestCommunicationHealthy());
            assertTrue(sut.isPhaseAbortLatched());
            assertTrue(sut.isPhaseSwitchPending());
            assertEquals(writesBeforeSuspension + 1, zaptec.writes.size());

            final var stop = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stop.get("availableCurrent").getAsInt());

            sut.setControlSuspended(false);

            assertTrue(sut.isPhaseAbortLatched());
            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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

            // External ownership must not clear the hard timeout latch.
            assertTrue(sut.isPhaseAbortLatched());
            assertTrue(sut.isPhaseSwitchPending());

            final int writesBeforeOwnershipChange = zaptec.writes.size();

            sut.setExternalControlActive(true);

            assertTrue(sut.isControlQuiescent());
            assertTrue(!sut.isPhaseSwitchPending());
            assertTrue(sut.isPhaseAbortLatched());

            // Simulate local ownership being restored.
            sut.setExternalControlActive(false);

            assertTrue(sut.isPhaseAbortLatched());
            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

            // Even previously valid actions must remain blocked.
            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(abilities)
                    .setApplySetPointInAmpere(16)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(writesBeforeOwnershipChange, zaptec.writes.size());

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
    void testPhaseSwitchHardTimeoutWithoutTransitionBudget() throws Exception {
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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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

            // Transition budget is lost after the initial phase command.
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
                        .setPhaseSwitchPowerBudgetInWatt(0)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseSwitchPending());
                assertTrue(!sut.isPhaseAbortLatched());

                final var lastWrite = com.google.gson.JsonParser
                        .parseString(zaptec.writes.getLast())
                        .getAsJsonObject();

                assertEquals(0, lastWrite.get("availableCurrent").getAsInt());
            }

            // All writes after the initial switch must request zero current.
            for (int i = 1; i < zaptec.writes.size(); i++) {
                final var write = com.google.gson.JsonParser
                        .parseString(zaptec.writes.get(i))
                        .getAsJsonObject();

                assertEquals(0, write.get("availableCurrent").getAsInt());
                assertTrue(!write.has("threeToOnePhaseSwitchCurrent"));
            }

            // The original hard timeout must still expire at 600 seconds.
            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.isPhaseAbortLatched());
            assertTrue(sut.isPhaseSwitchPending());
            assertTrue(!sut.getChargePointAbilities().isReadyForCharging());

            final int writesAfterAbort = zaptec.writes.size();

            // Even a restored budget and a stale phase request must not
            // bypass the hard timeout latch.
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
                        .setPhaseSwitch(abilities.phaseSwitch())
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertTrue(sut.isPhaseAbortLatched());
                assertTrue(!sut.getChargePointAbilities().isReadyForCharging());
            }

            for (int i = writesAfterAbort; i < zaptec.writes.size(); i++) {
                final var write = com.google.gson.JsonParser
                        .parseString(zaptec.writes.get(i))
                        .getAsJsonObject();

                assertEquals(0, write.get("availableCurrent").getAsInt());
            }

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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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
    void testRestartAfterConfirmedZero() throws Exception {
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


            final java.util.function.IntConsumer applyCurrent = amps -> {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final java.util.function.IntConsumer advance = seconds -> {
                clock.leap(seconds, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };


            applyCurrent.accept(0);
            assertEquals(1, zaptec.writes.size());

            advance.accept(9);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(1, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(2, zaptec.writes.size());

            final var restart = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, restart.get("availableCurrent").getAsInt());

            applyCurrent.accept(10);
            assertEquals(2, zaptec.writes.size());

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testCurrentRetryBackoffAndRestart() throws Exception {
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


            final java.util.function.IntConsumer applyCurrent = amps -> {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            final java.util.function.IntConsumer advance = seconds -> {
                clock.leap(seconds, ChronoUnit.SECONDS);

                sut.handleEvent(new Event(
                        EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                        java.util.Map.of()));

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }
            };

            // Five consecutive failures exercise the capped backoff.
            zaptec.failNextWrites = 5;

            applyCurrent.accept(16);
            assertEquals(1, zaptec.writes.size());

            for (int delay : new int[] {10, 20, 40, 60, 60}) {
                final int before = zaptec.writes.size();

                advance.accept(delay - 1);
                test.next(new TestCase());

                applyCurrent.accept(16);
                assertEquals(before, zaptec.writes.size());

                advance.accept(1);
                test.next(new TestCase());

                // Use the current demand, not the failed command.
                applyCurrent.accept(12);
                assertEquals(before + 1, zaptec.writes.size());
            }

            assertEquals(0, zaptec.failNextWrites);
            assertEquals(6, zaptec.writes.size());

            // Successful retry restores normal throttling.
            applyCurrent.accept(16);
            assertEquals(6, zaptec.writes.size());

            advance.accept(119);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(6, zaptec.writes.size());

            // A new failure starts again with a 10-second backoff.
            advance.accept(1);
            test.next(new TestCase());

            zaptec.failNextWrites = 1;
            applyCurrent.accept(16);
            assertEquals(7, zaptec.writes.size());

            // Stop must not be blocked by positive retry backoff.
            applyCurrent.accept(0);
            assertEquals(8, zaptec.writes.size());

            final var stop = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0, stop.get("availableCurrent").getAsInt());

            // The simulator reports zero installation current.
            advance.accept(9);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(8, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(9, zaptec.writes.size());

            final var restart = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(16, restart.get("availableCurrent").getAsInt());

            // Subsequent updates are throttled normally again.
            applyCurrent.accept(10);
            assertEquals(9, zaptec.writes.size());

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
                    .setPhaseSwitchPowerBudgetInWatt(4140)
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
                        .setPhaseSwitchPowerBudgetInWatt(4140)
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
