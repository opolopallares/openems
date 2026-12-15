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
                    "ValueAsString": "16",
                    "Timestamp": "2026-12-08T12:00:00"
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

                    // Passive recovery must stabilize installation zero.
                    clock.leap(20, ChronoUnit.SECONDS);
                    poll.run();
                    test.next(new TestCase());

                    assertTrue(!sut.recoverTakeoverGuard(false));
                    flush.run();

                    assertEquals(0, zaptec.chargerWrites.size());

                    clock.leap(20, ChronoUnit.SECONDS);
                    poll.run();
                    test.next(new TestCase());

                    assertTrue(!sut.recoverTakeoverGuard(false));
                    assertEquals(0, zaptec.chargerWrites.size());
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "NORMAL",
                "LATE_CURRENT",
                "REST_FAILURE",
                "CANCELLED",
                "GUARD_LOST",
                "UNLOCK_BEFORE_RESTORE",
                "UNLOCK_AFTER_RESTORE"
            })
    void testTakeoverGuardLifecycle(String scenario)
            throws Exception {

        final boolean unlockBefore =
                "UNLOCK_BEFORE_RESTORE".equals(scenario);
        final boolean unlockAfter =
                "UNLOCK_AFTER_RESTORE".equals(scenario);
        final boolean unlockInterrupted = unlockBefore || unlockAfter;

        final boolean interrupted =
                !"NORMAL".equals(scenario) && !unlockInterrupted;

        final boolean guardLost = "GUARD_LOST".equals(scenario);
        final int guardWrites = guardLost ? 2 : 1;

        final int expectedInstallationWrites =
                interrupted || unlockInterrupted ? 2 : 1;

        final int expectedRestorationWrites =
                guardWrites
                + (unlockInterrupted ? 1 : 0)
                + (unlockAfter ? 1 : 0)
                + 1;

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
            clock.leap(301, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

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

            assertTrue(sut.prepareTakeoverGuard());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            assertEquals(1, zaptec.chargerWrites.size());
            assertEquals(0, zaptec.writes.size());


            // Tibber is now passive, but its installation limit
            // still permits 16 A.
            assertTrue(!sut.completeTakeoverGuard());

            flush.run();

            assertEquals(1, zaptec.writes.size());
            assertEquals(1, zaptec.chargerWrites.size());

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
            assertEquals(1, zaptec.chargerWrites.size());

            // Installation now confirms zero on all phases.
            zaptec.installation = INSTALLATION;

            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());

            // Stabilization has started. The charger guard
            // must remain active.
            assertTrue(!sut.completeTakeoverGuard());
            flush.run();

            assertEquals(1, zaptec.chargerWrites.size());

            if (interrupted) {
                clock.leap(10, ChronoUnit.SECONDS);

                switch (scenario) {
                    case "LATE_CURRENT" -> {
                        zaptec.installation = INSTALLATION
                                .replace(
                                        "\"AvailableCurrent\": 0",
                                        "\"AvailableCurrent\": 16")
                                .replace(
                                        "\"AvailableCurrentPhase1\": 0",
                                        "\"AvailableCurrentPhase1\": 16")
                                .replace(
                                        "\"AvailableCurrentPhase2\": 0",
                                        "\"AvailableCurrentPhase2\": 16")
                                .replace(
                                        "\"AvailableCurrentPhase3\": 0",
                                        "\"AvailableCurrentPhase3\": 16");

                        poll.run();
                        test.next(new TestCase());

                        assertTrue(!sut.completeTakeoverGuard());
                    }

                    case "REST_FAILURE" -> {
                        zaptec.failInstallationPoll = true;

                        // Exceed the installation freshness timeout.
                        clock.leap(60, ChronoUnit.SECONDS);
                        poll.run();
                        test.next(new TestCase());

                        assertTrue(!sut.completeTakeoverGuard());

                        zaptec.failInstallationPoll = false;
                    }

                    case "CANCELLED" -> {
                        sut.cancelLocalControlPreparation();
                    }

                    case "GUARD_LOST" -> {
                        final var lockedChargerState = zaptec.chargerState;

                        zaptec.chargerState = originalChargerState
                                .replace(
                                        "\"ValueAsString\": \"20\"",
                                        "\"ValueAsString\": \"32\"")
                                .replace(
                                        "2026-12-08T12:00:00",
                                        "2026-12-08T12:00:40");

                        poll.run();
                        test.next(new TestCase());

                        assertTrue(!sut.completeTakeoverGuard());

                        // The controller requests guard preparation again.
                        assertTrue(!sut.prepareTakeoverGuard());
                        flush.run();

                        assertEquals(2, zaptec.chargerWrites.size());

                        final var relockWrite = com.google.gson.JsonParser
                                .parseString(zaptec.chargerWrites.getLast())
                                .getAsJsonObject();

                        assertEquals(0,
                                relockWrite.get("maxChargeCurrent").getAsInt());

                        // Preserve the original persistent limit.
                        final var saved = com.google.gson.JsonParser
                                .parseString(java.nio.file.Files.readString(
                                        recoveryFile))
                                .getAsJsonObject();

                        assertEquals(20000,
                                saved.get("originalCurrentMa").getAsInt());

                        // HTTP acknowledgement is insufficient.
                        assertTrue(!sut.prepareTakeoverGuard());
                        assertTrue(!sut.completeTakeoverGuard());

                        // Confirm the renewed guard with a newer observation.
                        zaptec.chargerState = lockedChargerState.replace(
                                "2026-12-08T12:00:30",
                                "2026-12-08T12:00:50");

                        clock.leap(10, ChronoUnit.SECONDS);
                        poll.run();
                        test.next(new TestCase());

                        assertTrue(sut.prepareTakeoverGuard());
                    }

                    default -> throw new AssertionError(scenario);
                }

                flush.run();

                // The charger-specific guard must remain active.
                assertEquals(guardWrites, zaptec.chargerWrites.size());
                assertTrue(sut.isTakeoverRecoveryPending());
                assertTrue(java.nio.file.Files.exists(recoveryFile));

                // Recover communication and re-establish zero.
                zaptec.installation = INSTALLATION;

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.completeTakeoverGuard());
                flush.run();

                // Require a fresh poll after the new zero write.
                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.completeTakeoverGuard());
                flush.run();

                assertEquals(guardWrites, zaptec.chargerWrites.size());
                assertEquals(2, zaptec.writes.size());
            }

            // Still within the stabilization interval.
            clock.leap(20, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());
            flush.run();

            assertEquals(guardWrites, zaptec.chargerWrites.size());

            // Elapsed time alone is insufficient.
            clock.leap(10, ChronoUnit.SECONDS);

            assertTrue(!sut.completeTakeoverGuard());
            flush.run();

            assertEquals(guardWrites, zaptec.chargerWrites.size());

            // Require a new poll started after the deadline.
            clock.leap(10, ChronoUnit.SECONDS);
            poll.run();
            test.next(new TestCase());

            assertTrue(!sut.completeTakeoverGuard());

            if (unlockInterrupted) {
                final var lockedChargerState = zaptec.chargerState;

                if (unlockAfter) {
                    // Restore the original limit before the interruption.
                    assertTrue(!sut.completeTakeoverGuard());
                    flush.run();

                    assertEquals(2, zaptec.chargerWrites.size());

                    zaptec.chargerState = originalChargerState.replace(
                            "2026-12-08T12:00:00",
                            "2026-12-08T12:00:40");
                }

                // Simulate a delayed external installation write.
                zaptec.installation = INSTALLATION
                        .replace("\"AvailableCurrent\": 0",
                                "\"AvailableCurrent\": 16")
                        .replace("\"AvailableCurrentPhase1\": 0",
                                "\"AvailableCurrentPhase1\": 16")
                        .replace("\"AvailableCurrentPhase2\": 0",
                                "\"AvailableCurrentPhase2\": 16")
                        .replace("\"AvailableCurrentPhase3\": 0",
                                "\"AvailableCurrentPhase3\": 16");

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                // Abort unlocking and re-establish the charger guard.
                assertTrue(!sut.completeTakeoverGuard());
                assertTrue(!sut.prepareTakeoverGuard());
                flush.run();

                final int relockWrites = unlockAfter ? 3 : 2;

                assertEquals(relockWrites, zaptec.chargerWrites.size());
                assertEquals(1, zaptec.writes.size());

                final var relockWrite = com.google.gson.JsonParser
                        .parseString(zaptec.chargerWrites.getLast())
                        .getAsJsonObject();

                assertEquals(0,
                        relockWrite.get("maxChargeCurrent").getAsInt());

                // Original persistent limit must remain unchanged.
                final var saved = com.google.gson.JsonParser
                        .parseString(java.nio.file.Files.readString(
                                recoveryFile))
                        .getAsJsonObject();

                assertEquals(20000,
                        saved.get("originalCurrentMa").getAsInt());

                assertTrue(sut.isTakeoverRecoveryPending());

                // HTTP acknowledgement alone is insufficient.
                assertTrue(!sut.prepareTakeoverGuard());
                assertTrue(!sut.completeTakeoverGuard());

                if (unlockAfter) {
                    // A changed charger limit requires a newer observation.
                    zaptec.chargerState = lockedChargerState.replace(
                            "2026-12-08T12:00:30",
                            "2026-12-08T12:00:50");
                } else {
                    // Already zero: observation timestamp stays unchanged.
                    zaptec.chargerState = lockedChargerState;
                }

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(sut.prepareTakeoverGuard());

                // Only now may installation zero be established again.
                assertTrue(!sut.completeTakeoverGuard());
                flush.run();

                assertEquals(2, zaptec.writes.size());
                assertEquals(relockWrites, zaptec.chargerWrites.size());

                zaptec.installation = INSTALLATION;

                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.completeTakeoverGuard());

                // A completely new stabilization interval is required.
                clock.leap(20, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.completeTakeoverGuard());
                flush.run();

                assertEquals(relockWrites, zaptec.chargerWrites.size());

                clock.leap(10, ChronoUnit.SECONDS);

                assertTrue(!sut.completeTakeoverGuard());
                flush.run();

                assertEquals(relockWrites, zaptec.chargerWrites.size());

                // Fresh poll after the new stabilization deadline.
                clock.leap(10, ChronoUnit.SECONDS);
                poll.run();
                test.next(new TestCase());

                assertTrue(!sut.completeTakeoverGuard());
                assertEquals(relockWrites, zaptec.chargerWrites.size());
            }

            // Restoration of the original charger limit may begin.
            assertTrue(!sut.completeTakeoverGuard());

            flush.run();

            assertEquals(expectedRestorationWrites,
                    zaptec.chargerWrites.size());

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

            assertEquals(expectedInstallationWrites, zaptec.writes.size());
            assertEquals(expectedRestorationWrites, zaptec.chargerWrites.size());

            // Repeated completion must not issue additional writes.
            assertTrue(sut.completeTakeoverGuard());

            flush.run();

            assertEquals(expectedInstallationWrites, zaptec.writes.size());
            assertEquals(expectedRestorationWrites, zaptec.chargerWrites.size());

            // Release local ownership and simulate a later
            // handover back to external control.
            sut.setExternalControlActive(false);
            sut.setControlSuspended(false);

            sut.setControlSuspended(true);
            sut.setExternalControlActive(true);

            // A second takeover must create a new persistent
            // guard and must not reuse the previous confirmation.
            assertTrue(!sut.prepareTakeoverGuard());

            assertTrue(sut.isTakeoverRecoveryPending());
            assertTrue(java.nio.file.Files.exists(recoveryFile));

            flush.run();

            assertEquals(expectedRestorationWrites + 1, zaptec.chargerWrites.size());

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
