package io.openems.edge.evse.chargepoint.zaptec;

import static io.openems.common.test.TestUtils.createDummyClock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
                    "ValueAsString": "16",
                    "Timestamp": "2026-12-08T12:00:00"
                },
                {
                    "StateId": 718,
                    "ValueAsString": "0",
                    "Timestamp": "2026-12-08T12:00:00"
                },
                {
                    "StateId": 513,
                    "ValueAsString": "0"
                }
            ]
            """;


    private static final class SimulatedServiceBus
            extends ZaptecServiceBusClient {

        private Status simulatedStatus = Status.DISABLED;
        private long generation;
        private long messages;

        private final java.util.function.Consumer<
                ZaptecMessageDecoder.Observation> consumer;

        SimulatedServiceBus(
                Credentials credentials,
                String chargerId,
                java.util.function.Consumer<
                        ZaptecMessageDecoder.Observation> consumer) {

            super(credentials, chargerId, consumer);
            this.consumer = consumer;
        }

        @Override
        synchronized void start() {
            this.simulatedStatus = Status.CONNECTING;
        }

        void connect() {
            this.generation++;
            this.simulatedStatus = Status.CONNECTED;
        }

        void disconnect() {
            this.simulatedStatus = Status.RECONNECTING;
        }

        @Override
        Status getStatus() {
            return this.simulatedStatus;
        }

        @Override
        long getConnectionGeneration() {
            return this.generation;
        }

        @Override
        long getReceivedMessages() {
            return this.messages;
        }

        void emit(int stateId, String value, String timestamp) {
            if (this.simulatedStatus != Status.CONNECTED) {
                throw new IllegalStateException(
                        "Simulated Service Bus not connected");
            }

            this.consumer.accept(
                    new ZaptecMessageDecoder.Observation(
                            "test-device",
                            4,
                            "test-charger",
                            stateId,
                            java.time.Instant.parse(timestamp),
                            value));

            this.messages++;
        }

        @Override
        public synchronized void close() {
            this.simulatedStatus = Status.STOPPED;
        }
    }

    private static final class AmqpTestChargePoint
            extends EvseChargePointZaptecImpl {

        SimulatedServiceBus bus;

        @Override
        void activate(
                org.osgi.service.component.ComponentContext context,
                Config config) {
            super.activate(context, config);
        }

        @Override
        protected void deactivate() {
            super.deactivate();
        }

        @Override
        ZaptecServiceBusClient createServiceBusClient(
                ZaptecServiceBusClient.Credentials credentials,
                String chargerId,
                java.util.function.Consumer<
                        ZaptecMessageDecoder.Observation> consumer) {

            this.bus = new SimulatedServiceBus(
                    credentials, chargerId, consumer);

            return this.bus;
        }
    }


    private static long countChargerGets(SimulatedZaptec zaptec) {
        return zaptec.requests.stream()
                .filter(url -> url.equals(
                        BASE + "/api/chargers/test-charger/state"))
                .count();
    }

    private static long countInstallationGets(SimulatedZaptec zaptec) {
        return zaptec.requests.stream()
                .filter(url -> url.equals(
                        BASE + "/api/installation/test-installation"))
                .count();
    }

    @Test
    void testServiceBusChargeEndReconciliation() throws Exception {

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new AmqpTestChargePoint();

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .setEnableServiceBus(true)
                        .setServiceBusHost("test.invalid")
                        .setServiceBusTopic("test-topic")
                        .setServiceBusSubscription("default")
                        .setServiceBusUsername("test-user")
                        .setServiceBusPassword("test-password")
                        .build());

        final java.util.function.IntConsumer advance = seconds -> {
            clock.leap(seconds, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        try {
            advance.accept(301);
            test.next(new TestCase());

            sut.bus.connect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            final long baseline = countChargerGets(zaptec);
            final long installationBaseline =
                    countInstallationGets(zaptec);

            // Charging with valid AMQP measurements.
            sut.bus.emit(710, "3", "2026-12-08T12:10:00Z");
            sut.bus.emit(513, "3000", "2026-12-08T12:10:01Z");
            sut.bus.emit(507, "4.3", "2026-12-08T12:10:01Z");
            sut.bus.emit(508, "4.3", "2026-12-08T12:10:01Z");
            sut.bus.emit(509, "4.3", "2026-12-08T12:10:01Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(3000,
                    sut.getActivePower().getOrError());

            assertEquals(4300, sut.getCurrentL1().getOrError());
            assertEquals(4300, sut.getCurrentL2().getOrError());
            assertEquals(4300, sut.getCurrentL3().getOrError());

            assertEquals(baseline, countChargerGets(zaptec));

            // REST still contains the previous power measurement.
            var states = com.google.gson.JsonParser
                    .parseString(CHARGER_STATE)
                    .getAsJsonArray();

            for (var element : states) {
                var state = element.getAsJsonObject();
                switch (state.get("StateId").getAsInt()) {
                    case 710 -> {
                        state.addProperty("ValueAsString", "2");
                        state.addProperty("Timestamp",
                                "2026-12-08T12:10:02Z");
                    }
                    case 513 -> {
                        state.addProperty("ValueAsString", "3000");
                        state.addProperty("Timestamp",
                                "2026-12-08T12:10:01Z");
                    }
                    default -> {
                    }
                }
            }

            zaptec.chargerState = states.toString();

            // Charging stops, but AMQP sends no zero-power event.
            sut.bus.emit(710, "2", "2026-12-08T12:10:02Z");

            advance.accept(1);
            test.next(new TestCase());

            assertEquals(0, sut.getActivePower().getOrError());

            assertEquals(0, sut.getCurrentL1().getOrError());
            assertEquals(0, sut.getCurrentL2().getOrError());
            assertEquals(0, sut.getCurrentL3().getOrError());

            assertEquals(baseline, countChargerGets(zaptec));

            // No REST refresh before the ten-second deadline.
            advance.accept(8);
            test.next(new TestCase());

            assertEquals(baseline, countChargerGets(zaptec));

            // Delayed reconciliation.
            advance.accept(1);
            test.next(new TestCase());

            assertEquals(baseline + 1,
                    countChargerGets(zaptec));

            // The old REST measurement must not revive charge power.
            advance.accept(10);
            test.next(new TestCase());

            assertEquals(0, sut.getActivePower().getOrError());

            // Late AMQP measurement predating the charging stop.
            sut.bus.emit(513, "2900", "2026-12-08T12:10:01.500Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(0, sut.getActivePower().getOrError());

            // Stable idle operation without repeated REST polling.
            for (int i = 0; i < 6; i++) {
                advance.accept(10);
                test.next(new TestCase());

                assertEquals(0,
                        sut.getActivePower().getOrError());
            }

            assertEquals(baseline + 1,
                    countChargerGets(zaptec));

            // A newer contradictory measurement requires
            // another delayed REST reconciliation.
            sut.bus.emit(513, "1500",
                    "2026-12-08T12:10:03Z");

            advance.accept(1);
            test.next(new TestCase());

            assertEquals(baseline + 1,
                    countChargerGets(zaptec));

            // A duplicate must not postpone the deadline.
            sut.bus.emit(513, "1500",
                    "2026-12-08T12:10:03Z");

            advance.accept(8);
            test.next(new TestCase());

            assertEquals(baseline + 1,
                    countChargerGets(zaptec));

            // REST now provides a newer zero-power measurement.
            for (var element : states) {
                var state = element.getAsJsonObject();

                if (state.get("StateId").getAsInt() == 513) {
                    state.addProperty("ValueAsString", "0");
                    state.addProperty("Timestamp",
                            "2026-12-08T12:10:04Z");
                }
            }

            zaptec.chargerState = states.toString();

            advance.accept(1);
            test.next(new TestCase());

            assertEquals(baseline + 2,
                    countChargerGets(zaptec));

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(0,
                    sut.getActivePower().getOrError());

            // Replaying the contradictory observation must
            // neither revive power nor request another GET.
            sut.bus.emit(513, "1500",
                    "2026-12-08T12:10:03Z");

            for (int i = 0; i < 6; i++) {
                advance.accept(10);
                test.next(new TestCase());

                assertEquals(0,
                        sut.getActivePower().getOrError());
            }

            assertEquals(baseline + 2,
                    countChargerGets(zaptec));

            assertEquals(installationBaseline,
                    countInstallationGets(zaptec));

            // Charging resumes before the delayed refresh.
            final long restartBaseline =
                    countChargerGets(zaptec);

            sut.bus.emit(710, "3",
                    "2026-12-08T12:11:00Z");
            sut.bus.emit(513, "3000",
                    "2026-12-08T12:11:01Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(3000,
                    sut.getActivePower().getOrError());

            sut.bus.emit(710, "2",
                    "2026-12-08T12:11:02Z");

            advance.accept(5);
            test.next(new TestCase());

            assertEquals(0,
                    sut.getActivePower().getOrError());

            assertEquals(restartBaseline,
                    countChargerGets(zaptec));

            sut.bus.emit(710, "3",
                    "2026-12-08T12:11:03Z");

            advance.accept(1);
            test.next(new TestCase());

            // Old measurements from the previous charging
            // period must not become visible again.
            assertEquals(0,
                    sut.getActivePower().getOrError());

            assertEquals(0, sut.getCurrentL1().getOrError());
            assertEquals(0, sut.getCurrentL2().getOrError());
            assertEquals(0, sut.getCurrentL3().getOrError());

            sut.bus.emit(513, "2500",
                    "2026-12-08T12:11:04Z");

            sut.bus.emit(507, "10.8",
                    "2026-12-08T12:11:04Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(2500,
                    sut.getActivePower().getOrError());

            assertEquals(10800, sut.getCurrentL1().getOrError());
            assertEquals(0, sut.getCurrentL2().getOrError());
            assertEquals(0, sut.getCurrentL3().getOrError());

            assertEquals(restartBaseline,
                    countChargerGets(zaptec),
                    "Charge restart must cancel delayed refresh");

            // Reconnect replaces a pending delayed refresh.
            sut.bus.emit(710, "2",
                    "2026-12-08T12:11:05Z");

            advance.accept(1);
            test.next(new TestCase());

            assertEquals(0,
                    sut.getActivePower().getOrError());

            sut.bus.disconnect();

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(countChargerGets(zaptec)
                    > restartBaseline);

            sut.bus.connect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            final long reconnectBaseline =
                    countChargerGets(zaptec);

            for (int i = 0; i < 6; i++) {
                advance.accept(10);
                test.next(new TestCase());

                assertEquals(0,
                        sut.getActivePower().getOrError());
            }

            assertEquals(reconnectBaseline,
                    countChargerGets(zaptec),
                    "Unexpected polling after reconnect");



            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(zaptec.writes.isEmpty());
            assertTrue(zaptec.chargerWrites.isEmpty());

        } finally {
            sut.deactivate();
        }
    }

    @Test
    void testServiceBusWarningTelemetry() throws Exception {

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new AmqpTestChargePoint();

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .setEnableServiceBus(true)
                        .setServiceBusHost("test.invalid")
                        .setServiceBusTopic("test-topic")
                        .setServiceBusSubscription("default")
                        .setServiceBusUsername("test-user")
                        .setServiceBusPassword("test-password")
                        .build());

        final java.util.function.IntConsumer advance = seconds -> {
            clock.leap(seconds, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        try {
            final var warningMask = sut.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_MASK);

            final var warningCodes = sut.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_CODES);

            final var warningCount = sut.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_COUNT);

            final var warningsActive = sut.channel(
                    EvseChargePointZaptec.ChannelId.WARNINGS_ACTIVE);

            final var warningsKnown = sut.channel(
                    EvseChargePointZaptec.ChannelId.WARNINGS_KNOWN);

            // 1. Missing warning observation is not a confirmed zero.
            advance.accept(301);
            test.next(new TestCase());

            assertFalse(Boolean.TRUE.equals(
                    warningsKnown.value().get()));

            assertNull(warningMask.value().get());

            // 2. Initial REST snapshot contains an active warning.
            var states = com.google.gson.JsonParser
                    .parseString(CHARGER_STATE)
                    .getAsJsonArray();

            var warning = new com.google.gson.JsonObject();
            warning.addProperty("StateId", 804);
            warning.addProperty("ValueAsString", "16");
            warning.addProperty("Timestamp",
                    "2026-12-08T12:05:00Z");

            states.add(warning);
            zaptec.chargerState = states.toString();

            sut.bus.connect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            assertEquals("16", warningMask.value().get());
            assertEquals("MAX_SESSION_RESTART",
                    warningCodes.value().get());

            assertEquals(1, warningCount.value().get());
            assertEquals(true, warningsKnown.value().get());
            assertEquals(true, warningsActive.value().get());

            final long chargerBaseline =
                    countChargerGets(zaptec);

            final long installationBaseline =
                    countInstallationGets(zaptec);

            // 3. Multiple simultaneous AMQP warnings.
            sut.bus.emit(804, "18",
                    "2026-12-08T12:06:00Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals("18", warningMask.value().get());
            assertEquals("TEMPERATURE,MAX_SESSION_RESTART",
                    warningCodes.value().get());

            assertEquals(2, warningCount.value().get());

            // 4. High warning bits must retain exact precision.
            sut.bus.emit(804, "72057594037927937",
                    "2026-12-08T12:06:10Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals("72057594037927937",
                    warningMask.value().get());

            assertEquals("HUMIDITY,MID_STORAGE_ERROR_GO_GO2",
                    warningCodes.value().get());

            // 5. Explicit zero clears all warnings.
            sut.bus.emit(804, "0",
                    "2026-12-08T12:06:20Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals("0", warningMask.value().get());
            assertEquals(0, warningCount.value().get());
            assertEquals(false, warningsActive.value().get());
            assertEquals(true, warningsKnown.value().get());

            // 6. Delayed older observation must be ignored.
            sut.bus.emit(804, "16",
                    "2026-12-08T12:06:15Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals("0", warningMask.value().get());
            assertEquals(false, warningsActive.value().get());

            // 7. Malformed diagnostics must not affect control.
            sut.bus.emit(804, "invalid",
                    "2026-12-08T12:06:30Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(false, warningsKnown.value().get());
            assertNull(warningMask.value().get());
            assertNull(warningsActive.value().get());

            assertTrue(sut.isRestCommunicationHealthy());

            // 8. Unknown bits must remain visible.
            sut.bus.emit(804, "16400",
                    "2026-12-08T12:06:40Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals("MAX_SESSION_RESTART,UNKNOWN_BIT_14",
                    warningCodes.value().get());

            assertEquals(2, warningCount.value().get());

            // Diagnostics must not trigger extra REST requests.
            assertEquals(chargerBaseline,
                    countChargerGets(zaptec));

            assertEquals(installationBaseline,
                    countInstallationGets(zaptec));

            // 9. Reconnect without warning data.
            zaptec.chargerState = CHARGER_STATE;

            sut.bus.disconnect();

            advance.accept(10);
            test.next(new TestCase());

            sut.bus.connect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(false, warningsKnown.value().get());
            assertNull(warningMask.value().get());

            // 10. Fresh warning data after reconnect.
            sut.bus.emit(804, "0",
                    "2026-12-08T12:10:00Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(true, warningsKnown.value().get());
            assertEquals(false, warningsActive.value().get());

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(zaptec.writes.isEmpty());
            assertTrue(zaptec.chargerWrites.isEmpty());

        } finally {
            sut.deactivate();
        }
    }

    @Test
    void testServiceBusPollingLifecycle() throws Exception {

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();
        zaptec.register(http);

        final var sut = new AmqpTestChargePoint();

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .setEnableServiceBus(true)
                        .setServiceBusHost("test.invalid")
                        .setServiceBusTopic("test-topic")
                        .setServiceBusSubscription("default")
                        .setServiceBusUsername("test-user")
                        .setServiceBusPassword("test-password")
                        .build());

        final java.util.function.IntConsumer advance = seconds -> {
            clock.leap(seconds, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        try {
            // 1. Connecting: REST remains available.
            assertEquals(
                    ZaptecServiceBusClient.Status.CONNECTING,
                    sut.bus.getStatus());

            advance.accept(301);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(countChargerGets(zaptec) > 0);
            assertTrue(countInstallationGets(zaptec) > 0);

            final long initialChargerGets =
                    countChargerGets(zaptec);

            final long initialInstallationGets =
                    countInstallationGets(zaptec);

            // 2. First AMQP connection requires fresh snapshots.
            sut.bus.connect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            assertTrue(countChargerGets(zaptec)
                    > initialChargerGets);

            assertTrue(countInstallationGets(zaptec)
                    > initialInstallationGets);

            final long synchronizedChargerGets =
                    countChargerGets(zaptec);

            final long synchronizedInstallationGets =
                    countInstallationGets(zaptec);

            // 3. Stable AMQP operation without cyclic REST GETs.
            for (int i = 0; i < 60; i++) {
                advance.accept(10);
                test.next(new TestCase());

                assertTrue(sut.isRestCommunicationHealthy());
            }

            assertEquals(synchronizedChargerGets,
                    countChargerGets(zaptec),
                    "Unexpected cyclic charger polling");

            assertEquals(synchronizedInstallationGets,
                    countInstallationGets(zaptec),
                    "Unexpected cyclic installation polling");

            // 4. Receive a live observation without REST polling.
            sut.bus.emit(
                    710, "3", "2026-12-08T12:20:00Z");

            advance.accept(10);
            test.next(new TestCase());

            assertEquals(1L, sut.bus.getReceivedMessages());

            assertEquals(synchronizedChargerGets,
                    countChargerGets(zaptec));

            assertEquals(synchronizedInstallationGets,
                    countInstallationGets(zaptec));

            // 5. Lost AMQP connection: resume REST polling.
            sut.bus.disconnect();

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            assertTrue(countChargerGets(zaptec)
                    > synchronizedChargerGets);

            assertTrue(countInstallationGets(zaptec)
                    > synchronizedInstallationGets);

            final long fallbackChargerGets =
                    countChargerGets(zaptec);

            final long fallbackInstallationGets =
                    countInstallationGets(zaptec);

            // 6. Reconnect requires another synchronization.
            sut.bus.connect();

            assertEquals(2L,
                    sut.bus.getConnectionGeneration());

            advance.accept(10);
            test.next(new TestCase());

            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());

            assertTrue(countChargerGets(zaptec)
                    > fallbackChargerGets);

            assertTrue(countInstallationGets(zaptec)
                    > fallbackInstallationGets);

            final long reconnectedChargerGets =
                    countChargerGets(zaptec);

            final long reconnectedInstallationGets =
                    countInstallationGets(zaptec);

            // 7. REST polling stops again after reconnect.
            for (int i = 0; i < 30; i++) {
                advance.accept(10);
                test.next(new TestCase());

                assertTrue(sut.isRestCommunicationHealthy());
            }

            assertEquals(reconnectedChargerGets,
                    countChargerGets(zaptec));

            assertEquals(reconnectedInstallationGets,
                    countInstallationGets(zaptec));

            // External ownership must never cause local writes.
            assertEquals(0, zaptec.writes.size());
            assertEquals(0, zaptec.chargerWrites.size());

            // 8. Ownership changes invalidate the installation
            // snapshot but must not immediately degrade communication.
            sut.setControlSuspended(true);
            sut.setExternalControlActive(false);

            assertTrue(sut.isRestCommunicationHealthy(),
                    "Initial refresh grace period missing");

            // Read the original deadline without changing it.
            final var deadlineField =
                    EvseChargePointZaptecImpl.class
                            .getDeclaredField(
                                    "installationRefreshDeadline");

            deadlineField.setAccessible(true);

            final long originalDeadline =
                    deadlineField.getLong(sut);

            final long remainingMs =
                    originalDeadline - clock.millis();

            assertTrue(remainingMs >= 30000L);

            // Advance halfway without delivering a REST snapshot.
            clock.leap(
                    remainingMs / 2,
                    ChronoUnit.MILLIS);

            sut.setExternalControlActive(true);

            assertTrue(sut.isRestCommunicationHealthy(),
                    "Repeated ownership change lost grace period");

            assertEquals(originalDeadline,
                    deadlineField.getLong(sut),
                    "Ownership change extended refresh deadline");

            // Cross the original deadline, still without REST.
            clock.leap(
                    originalDeadline - clock.millis() + 1,
                    ChronoUnit.MILLIS);

            assertTrue(!sut.isRestCommunicationHealthy(),
                    "Expired refresh deadline masked missing REST");

            // Further ownership changes must not restore health.
            sut.setExternalControlActive(false);
            sut.setExternalControlActive(true);

            assertTrue(!sut.isRestCommunicationHealthy(),
                    "Ownership change revived expired grace period");

            assertEquals(0L,
                    deadlineField.getLong(sut));

            // A successful REST refresh restores communication.
            advance.accept(10);
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy(),
                    "Successful REST refresh did not restore health");

            assertEquals(0, zaptec.writes.size());
            assertEquals(0, zaptec.chargerWrites.size());

        } finally {
            test.deactivate();
        }

        assertEquals(
                ZaptecServiceBusClient.Status.STOPPED,
                sut.bus.getStatus());
    }

    private static class SimulatedZaptec {

        String installation = INSTALLATION;
        String chargerState = CHARGER_STATE;

        int failNextWrites = 0;

        boolean failChargerPoll = false;
        boolean failInstallationPoll = false;

        final List<String> requests = new ArrayList<>();
        final List<String> writes = new ArrayList<>();
        final List<String> chargerWrites = new ArrayList<>();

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

                    case BASE + "/api/chargers/test-charger/update" -> {
                        chargerWrites.add(endpoint.body());
                        yield HttpResponse.ok("{}");
                    }

                    default -> throw new AssertionError(
                            "Unexpected HTTP request: " + endpoint.url());
                };
            });
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {"ACTIVE", "PASSIVE", "BECOMES_ACTIVE"})
    void testTakeoverRecoveryAfterRestart(
            String scenario) throws Exception {

        boolean externalOwnerActive =
                "ACTIVE".equals(scenario);

        final boolean becomesActive =
                "BECOMES_ACTIVE".equals(scenario);

        final int expectedInstallationWrites =
                externalOwnerActive ? 0 : 1;

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();

        // Simulate a charger guard left behind by a crashed process.
        zaptec.chargerState = CHARGER_STATE.replace(
                "\"ValueAsString\": \"16\"",
                "\"ValueAsString\": \"0\"");

        zaptec.installation = INSTALLATION
                .replace("\"AvailableCurrent\": 0",
                        "\"AvailableCurrent\": 16")
                .replace("\"AvailableCurrentPhase1\": 0",
                        "\"AvailableCurrentPhase1\": 16")
                .replace("\"AvailableCurrentPhase2\": 0",
                        "\"AvailableCurrentPhase2\": 16")
                .replace("\"AvailableCurrentPhase3\": 0",
                        "\"AvailableCurrentPhase3\": 16");

        final var directory = java.nio.file.Files
                .createTempDirectory("zaptec-recovery-test-");

        final var recoveryFile =
                directory.resolve("evseChargePoint0.json");

        final var store = new ZaptecTakeoverStore(
                directory.toString(),
                "evseChargePoint0",
                "test-charger",
                "test-installation");

        // Persist the original 20 A charger limit.
        store.save(20000);

        assertTrue(java.nio.file.Files.exists(recoveryFile));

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .setTakeoverStateDirectory(directory.toString())
                        .build());

        final Runnable flush = () -> {
            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        final Runnable poll = () -> {
            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            flush.run();
        };

        try {
            // Persistent state must be loaded at activation.
            assertTrue(sut.isTakeoverRecoveryPending());

            clock.leap(301, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(sut.isControlQuiescent());

            // Recovery must not be mistaken for a new takeover.
            assertTrue(!sut.prepareTakeoverGuard());
            assertTrue(!sut.completeTakeoverGuard());

            assertEquals(0, zaptec.chargerWrites.size());
            assertEquals(0, zaptec.writes.size());

            // Start owner-aware recovery.
            assertTrue(!sut.recoverTakeoverGuard(
                    externalOwnerActive));

            flush.run();

            if (externalOwnerActive) {
                // Tibber owns the installation current.
                // Do not write to the installation.
                assertEquals(0, zaptec.writes.size());

            } else {
                // Passive external owner: establish installation zero
                // before restoring the charger limit.
                assertEquals(1, zaptec.writes.size());
                assertEquals(0, zaptec.chargerWrites.size());

                assertTrue(!sut.recoverTakeoverGuard(false));

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.recoverTakeoverGuard(false));
                assertEquals(0, zaptec.chargerWrites.size());

                if (becomesActive) {
                    // Tibber resumes ownership before installation
                    // zero has been confirmed.
                    externalOwnerActive = true;

                    assertTrue(!sut.recoverTakeoverGuard(true));

                    flush.run();

                    assertEquals(1, zaptec.writes.size());
                    assertEquals(0, zaptec.chargerWrites.size());

                    // Installation deliberately remains at 16 A.

                } else {
                    zaptec.installation = INSTALLATION;

                    clock.leap(10, ChronoUnit.SECONDS);
                    poll.run();
                    test.next(new TestCase());

                    assertTrue(!sut.recoverTakeoverGuard(false));
                }
            }

            // Restore the original charger limit.
            assertTrue(!sut.recoverTakeoverGuard(
                    externalOwnerActive));

            flush.run();

            assertEquals(1, zaptec.chargerWrites.size());

            final var restoreWrite = com.google.gson.JsonParser
                    .parseString(zaptec.chargerWrites.getLast())
                    .getAsJsonObject();

            assertEquals(20,
                    restoreWrite.get("maxChargeCurrent").getAsInt());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            // HTTP acknowledgement alone is insufficient.
            assertTrue(!sut.recoverTakeoverGuard(
                    externalOwnerActive));

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.recoverTakeoverGuard(
                    externalOwnerActive));

            assertTrue(java.nio.file.Files.exists(recoveryFile));

            // Confirm the restored charger limit.
            zaptec.chargerState = CHARGER_STATE
                    .replace("\"ValueAsString\": \"16\"",
                            "\"ValueAsString\": \"20\"")
                    .replace(
                            "\"Timestamp\": \"2026-12-08T12:00:00\"",
                            "\"Timestamp\": \"2026-12-08T12:01:00\"");

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(sut.recoverTakeoverGuard(
                    externalOwnerActive));

            assertTrue(!sut.isTakeoverRecoveryPending());
            assertTrue(!java.nio.file.Files.exists(recoveryFile));

            assertEquals(1, zaptec.chargerWrites.size());

            // No installation writes after external ownership
            // becomes active.
            assertEquals(expectedInstallationWrites,
                    zaptec.writes.size());

            sut.resetTakeoverGuard();

            // Repeated recovery must be harmless.
            assertTrue(sut.recoverTakeoverGuard(
                    externalOwnerActive));

            flush.run();

            assertEquals(1, zaptec.chargerWrites.size());
            assertEquals(expectedInstallationWrites,
                    zaptec.writes.size());

        } finally {
            test.deactivate();

            java.nio.file.Files.deleteIfExists(recoveryFile);
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    @Test
    void testTakeoverGuardLifecycle()
            throws Exception {
        this.runTakeoverGuardLifecycle(false);
    }

    @Test
    void testTakeoverGuardLifecycleWithServiceBus()
            throws Exception {
        this.runTakeoverGuardLifecycle(true);
    }

    private void runTakeoverGuardLifecycle(boolean amqp)
            throws Exception {

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();

        // Deliberately use 20 A instead of a default value.
        zaptec.chargerState = CHARGER_STATE.replace(
                "\"ValueAsString\": \"16\"",
                "\"ValueAsString\": \"20\"");

        final var originalChargerState = zaptec.chargerState;

        zaptec.installation = INSTALLATION
                .replace("\"AvailableCurrent\": 0",
                        "\"AvailableCurrent\": 16")
                .replace("\"AvailableCurrentPhase1\": 0",
                        "\"AvailableCurrentPhase1\": 16")
                .replace("\"AvailableCurrentPhase2\": 0",
                        "\"AvailableCurrentPhase2\": 16")
                .replace("\"AvailableCurrentPhase3\": 0",
                        "\"AvailableCurrentPhase3\": 16");

        final var directory = java.nio.file.Files
                .createTempDirectory("zaptec-guard-test-");

        final var recoveryFile =
                directory.resolve("evseChargePoint0.json");

        zaptec.register(http);

        final var sut = new AmqpTestChargePoint();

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .setTakeoverStateDirectory(directory.toString())
                        .setEnableServiceBus(amqp)
                        .setServiceBusHost("test.invalid")
                        .setServiceBusTopic("test-topic")
                        .setServiceBusSubscription("default")
                        .setServiceBusUsername("test-user")
                        .setServiceBusPassword("test-password")
                        .build());

        final Runnable flush = () -> {
            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        final Runnable poll = () -> {
            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            flush.run();
        };

        try {
            clock.leap(301, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            if (amqp) {
                sut.bus.connect();

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());
            }

            sut.setControlSuspended(true);

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(sut.isControlQuiescent());

            assertTrue(!sut.isTakeoverRecoveryPending());
            assertTrue(!java.nio.file.Files.exists(recoveryFile));

            // Initiate guard. Persist the original limit
            // before executing the asynchronous HTTP request.
            assertTrue(!sut.prepareTakeoverGuard());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            final var persisted = com.google.gson.JsonParser
                    .parseString(java.nio.file.Files.readString(
                            recoveryFile))
                    .getAsJsonObject();

            assertEquals(20000,
                    persisted.get("originalCurrentMa").getAsInt());

            flush.run();

            assertEquals(1, zaptec.chargerWrites.size());
            assertEquals(0, zaptec.writes.size());

            final var guardWrite = com.google.gson.JsonParser
                    .parseString(zaptec.chargerWrites.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    guardWrite.get("maxChargeCurrent").getAsInt());

            // HTTP acknowledgement alone is insufficient.
            assertTrue(!sut.prepareTakeoverGuard());

            // Fresh poll still reports the original limit.
            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.prepareTakeoverGuard());

            // Zero current with an unchanged observation timestamp
            // must not confirm the guard.
            zaptec.chargerState = originalChargerState.replace(
                    "\"ValueAsString\": \"20\"",
                    "\"ValueAsString\": \"0\"");

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.prepareTakeoverGuard());

            // A newer observation confirms the charger guard.
            zaptec.chargerState = zaptec.chargerState.replace(
                    "\"Timestamp\": \"2026-12-08T12:00:00\"",
                    "\"Timestamp\": \"2026-12-08T12:00:30\"");

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            if (amqp) {
                // REST reports zero, but AMQP reports a newer
                // conflicting charger limit.
                sut.bus.emit(
                        510, "32",
                        "2026-12-08T12:00:31Z");

                assertTrue(!sut.prepareTakeoverGuard());

                assertTrue(sut.isTakeoverRecoveryPending());
                assertTrue(java.nio.file.Files.exists(recoveryFile));

                assertEquals(1, zaptec.chargerWrites.size());
                assertEquals(0, zaptec.writes.size());

                // Repeated polling of the older REST observation
                // must not resolve the conflict.
                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.prepareTakeoverGuard());

                // Only a newer matching observation may resolve it.
                zaptec.chargerState = zaptec.chargerState.replace(
                        "\"Timestamp\": \"2026-12-08T12:00:30\"",
                        "\"Timestamp\": \"2026-12-08T12:00:32\"");

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());
            }

            assertTrue(sut.prepareTakeoverGuard());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            final int guardWriteCount =
                    zaptec.chargerWrites.size();

            if (amqp) {
                assertTrue(guardWriteCount >= 1);
            } else {
                assertEquals(1, guardWriteCount);
            }

            for (var body : zaptec.chargerWrites) {
                final var command = com.google.gson.JsonParser
                        .parseString(body)
                        .getAsJsonObject();

                assertEquals(0,
                        command.get("maxChargeCurrent").getAsInt(),
                        "Guard retries must only request zero current");
            }

            assertEquals(0, zaptec.writes.size());


            // Tibber is now passive, but its installation limit
            // still permits 16 A.
            assertTrue(!sut.completeTakeoverGuard());

            flush.run();

            assertEquals(1, zaptec.writes.size());
            assertEquals(guardWriteCount, zaptec.chargerWrites.size());

            final var installationWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    installationWrite.get("availableCurrent").getAsInt());

            // HTTP acknowledgement must not release the guard.
            assertTrue(!sut.completeTakeoverGuard());

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());
            assertEquals(guardWriteCount, zaptec.chargerWrites.size());

            // Installation now confirms zero on all phases.
            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());

            // Restoration of the original charger limit may begin.
            assertTrue(!sut.completeTakeoverGuard());

            flush.run();

            assertEquals(guardWriteCount + 1, zaptec.chargerWrites.size());

            final var restoreWrite = com.google.gson.JsonParser
                    .parseString(zaptec.chargerWrites.getLast())
                    .getAsJsonObject();

            assertEquals(20,
                    restoreWrite.get("maxChargeCurrent").getAsInt());

            // Keep persistent recovery state until confirmation.
            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            assertTrue(!sut.completeTakeoverGuard());

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            // Confirm restoration with a newer observation.
            zaptec.chargerState = originalChargerState.replace(
                    "\"Timestamp\": \"2026-12-08T12:00:00\"",
                    "\"Timestamp\": \"2026-12-08T12:01:00\"");

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(sut.completeTakeoverGuard());

            assertTrue(!sut.isTakeoverRecoveryPending());
            assertTrue(!java.nio.file.Files.exists(recoveryFile));

            assertEquals(1, zaptec.writes.size());
            assertEquals(guardWriteCount + 1, zaptec.chargerWrites.size());

            // Repeated completion must not issue additional writes.
            assertTrue(sut.completeTakeoverGuard());

            flush.run();

            assertEquals(1, zaptec.writes.size());
            assertEquals(guardWriteCount + 1, zaptec.chargerWrites.size());

            // Release local ownership and simulate a later
            // handover back to external control.
            sut.setExternalControlActive(false);
            sut.setControlSuspended(false);

            sut.setControlSuspended(true);
            sut.setExternalControlActive(true);

            assertTrue(sut.isRestCommunicationHealthy());

            if (amqp) {
                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(sut.isRestCommunicationHealthy());
            }

            // A second takeover must create a new persistent
            // guard and must not reuse the previous confirmation.
            assertTrue(!sut.prepareTakeoverGuard());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            flush.run();

            assertEquals(guardWriteCount + 2, zaptec.chargerWrites.size());

            final var secondGuardWrite = com.google.gson.JsonParser
                    .parseString(zaptec.chargerWrites.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    secondGuardWrite.get("maxChargeCurrent").getAsInt());

            assertTrue(!sut.prepareTakeoverGuard());

        } finally {
            test.deactivate();

            java.nio.file.Files.deleteIfExists(recoveryFile);
            java.nio.file.Files.deleteIfExists(directory);
        }
    }

    @Test
    void testLocalControlPreparationRequiresFreshZeroCurrent()
            throws Exception {

        final var clock = createDummyClock();

        final var http = DummyBridgeHttpBundle.of(
                DummyBridgeHttpFactory.dummyBridgeHttpExecutor(
                        clock, false));

        final var zaptec = new SimulatedZaptec();

        // Simulate a current limit left behind by Tibber.
        zaptec.installation = INSTALLATION
                .replace("\"AvailableCurrent\": 0",
                        "\"AvailableCurrent\": 16")
                .replace("\"AvailableCurrentPhase1\": 0",
                        "\"AvailableCurrentPhase1\": 16")
                .replace("\"AvailableCurrentPhase2\": 0",
                        "\"AvailableCurrentPhase2\": 16")
                .replace("\"AvailableCurrentPhase3\": 0",
                        "\"AvailableCurrentPhase3\": 16");

        final var previousInstallation = zaptec.installation;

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
                        .setStartWithExternalControl(true)
                        .setPhaseSwitchEnabled(true)
                        .setMaxCurrent(16)
                        .build());

        final Runnable poll = () -> {
            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }
        };

        try {
            clock.leap(301, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            sut.setControlSuspended(true);

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(sut.isControlQuiescent());

            // Initiate local preparation.
            assertTrue(!sut.prepareLocalControl());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());

            final var stopWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    stopWrite.get("availableCurrent").getAsInt());

            // Local preparation must not change the phase mode.
            assertTrue(!stopWrite.has(
                    "threeToOnePhaseSwitchCurrent"));

            // HTTP acknowledgement is insufficient.
            assertTrue(!sut.prepareLocalControl());

            // A fresh poll still reports the old 16 A limit.
            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.prepareLocalControl());
            assertEquals(1, zaptec.writes.size());

            // A partial zero-current confirmation is insufficient.
            zaptec.installation = INSTALLATION.replace(
                    "\"AvailableCurrentPhase3\": 0",
                    "\"AvailableCurrentPhase3\": 16");

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.prepareLocalControl());

            // All phases now confirm zero current.
            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(sut.prepareLocalControl());
            assertEquals(1, zaptec.writes.size());

            // Cancel preparation. The old confirmation
            // must not authorize a subsequent takeover.
            sut.cancelLocalControlPreparation();

            assertTrue(!sut.prepareLocalControl());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());

            // The cached zero-current observation is stale
            // relative to the second preparation command.
            assertTrue(!sut.prepareLocalControl());

            zaptec.installation = previousInstallation;

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.prepareLocalControl());

            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(sut.prepareLocalControl());

        } finally {
            sut.cancelLocalControlPreparation();
            test.deactivate();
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
    void testLocalControlPreparationCancelledDuringPendingWrite() throws Exception {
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
                        .setStartWithExternalControl(true)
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

            sut.setControlSuspended(true);

            assertTrue(sut.isRestCommunicationHealthy());
            assertTrue(sut.isControlQuiescent());

            // Start local preparation without completing HTTP.
            assertTrue(!sut.prepareLocalControl());
            assertTrue(!sut.isControlQuiescent());

            // Tibber retains ownership. Cancel the preparation
            // while its zero-current request is still in flight.
            sut.cancelLocalControlPreparation();

            assertTrue(!sut.isControlQuiescent());

            // Complete the obsolete asynchronous request.
            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(1, zaptec.writes.size());
            assertTrue(sut.isControlQuiescent());

            // Even a fresh zero-current observation must not
            // authorize a cancelled takeover.
            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            // Normal local writes remain prohibited.
            for (int amps : new int[] {16, 0}) {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(1, zaptec.writes.size());
            }

            // A new takeover must issue its own zero-current
            // request, regardless of the previous response.
            assertTrue(!sut.prepareLocalControl());
            assertTrue(!sut.isControlQuiescent());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(2, zaptec.writes.size());
            assertTrue(sut.isControlQuiescent());

            final var secondWrite = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    secondWrite.get("availableCurrent").getAsInt());

            // HTTP acknowledgement alone is insufficient.
            assertTrue(!sut.prepareLocalControl());

            // Only a new installation poll may complete
            // the new preparation.
            clock.leap(10, ChronoUnit.SECONDS);

            sut.handleEvent(new Event(
                    EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
                    java.util.Map.of()));

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            test.next(new TestCase());

            assertTrue(sut.prepareLocalControl());
            assertEquals(2, zaptec.writes.size());

        } finally {
            sut.cancelLocalControlPreparation();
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

            // Reductions bypass throttling after phase confirmation.
            final int writesAfterConfirmation = zaptec.writes.size();

            sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                    .from(sut.getChargePointAbilities())
                    .setApplySetPointInAmpere(10)
                    .build());

            for (int i = 0; i < 10; i++) {
                http.runTasksImmediately();
            }

            assertEquals(writesAfterConfirmation + 1, zaptec.writes.size());

            final var reduction = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(10, reduction.get("availableCurrent").getAsInt());

            // Identical requests and increases must still respect
            // the accelerated write interval.
            for (int amps : new int[] {10, 16}) {
                sut.apply(io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions
                        .from(sut.getChargePointAbilities())
                        .setApplySetPointInAmpere(amps)
                        .build());

                for (int i = 0; i < 10; i++) {
                    http.runTasksImmediately();
                }

                assertEquals(writesAfterConfirmation + 1,
                        zaptec.writes.size());
            }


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
    void testPriorityCurrentReduction() throws Exception {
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


            // Start charging at 16 A.
            applyCurrent.accept(16);
            assertEquals(1, zaptec.writes.size());

            // Simulate the installation confirming 16 A.
            zaptec.installation = INSTALLATION
                    .replace("\"AvailableCurrent\": 0",
                            "\"AvailableCurrent\": 16")
                    .replace("\"AvailableCurrentPhase1\": 0",
                            "\"AvailableCurrentPhase1\": 16")
                    .replace("\"AvailableCurrentPhase2\": 0",
                            "\"AvailableCurrentPhase2\": 16")
                    .replace("\"AvailableCurrentPhase3\": 0",
                            "\"AvailableCurrentPhase3\": 16");

            advance.accept(10);
            test.next(new TestCase());

            // Reduce immediately, well before the 120 s interval.
            applyCurrent.accept(6);
            assertEquals(2, zaptec.writes.size());

            final var reduction = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(6,
                    reduction.get("availableCurrent").getAsInt());

            // The old REST observation still reports 16 A.
            // Do not repeatedly submit the accepted reduction.
            applyCurrent.accept(6);
            assertEquals(2, zaptec.writes.size());

            // Increasing again must respect normal throttling.
            applyCurrent.accept(16);
            assertEquals(2, zaptec.writes.size());

            // Confirm the reduced installation limit.
            zaptec.installation = INSTALLATION
                    .replace("\"AvailableCurrent\": 0",
                            "\"AvailableCurrent\": 6")
                    .replace("\"AvailableCurrentPhase1\": 0",
                            "\"AvailableCurrentPhase1\": 6")
                    .replace("\"AvailableCurrentPhase2\": 0",
                            "\"AvailableCurrentPhase2\": 6")
                    .replace("\"AvailableCurrentPhase3\": 0",
                            "\"AvailableCurrentPhase3\": 6");

            advance.accept(10);
            test.next(new TestCase());

            applyCurrent.accept(6);
            assertEquals(2, zaptec.writes.size());

            advance.accept(109);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(2, zaptec.writes.size());

            // Exactly 120 seconds since the reduction.
            advance.accept(1);
            test.next(new TestCase());

            applyCurrent.accept(16);
            assertEquals(3, zaptec.writes.size());

            // A failed priority reduction must respect retry backoff.
            zaptec.failNextWrites = 1;

            applyCurrent.accept(6);
            assertEquals(4, zaptec.writes.size());

            advance.accept(9);
            test.next(new TestCase());

            applyCurrent.accept(6);
            assertEquals(4, zaptec.writes.size());

            advance.accept(1);
            test.next(new TestCase());

            applyCurrent.accept(6);
            assertEquals(5, zaptec.writes.size());

            // Stop remains independent of normal throttling.
            applyCurrent.accept(0);
            assertEquals(6, zaptec.writes.size());

            final var stop = com.google.gson.JsonParser
                    .parseString(zaptec.writes.getLast())
                    .getAsJsonObject();

            assertEquals(0,
                    stop.get("availableCurrent").getAsInt());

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

            // Current reductions bypass normal throttling.
            applyCurrent.accept(10);
            assertEquals(3, zaptec.writes.size());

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

            // Reductions bypass normal throttling after restart.
            applyCurrent.accept(10);
            assertEquals(10, zaptec.writes.size());

            // Subsequent increases remain throttled.
            applyCurrent.accept(16);
            assertEquals(10, zaptec.writes.size());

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
