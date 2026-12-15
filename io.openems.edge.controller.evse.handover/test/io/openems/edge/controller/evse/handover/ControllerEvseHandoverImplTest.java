package io.openems.edge.controller.evse.handover;

import static io.openems.common.test.TestUtils.createDummyClock;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import io.openems.edge.common.type.Phase.SingleOrAllPhase;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.sum.DummySum;
import io.openems.edge.common.test.ComponentTest;
import io.openems.edge.controller.evse.single.*;
import io.openems.edge.controller.evse.single.Types.History;
import io.openems.edge.controller.evse.test.DummyControllerEvseSingle;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointAbilities;
import io.openems.edge.evse.api.common.ApplySetPoint;
import io.openems.edge.evse.api.electricvehicle.Profile.ElectricVehicleAbilities;
import io.openems.edge.evse.chargepoint.zaptec.EvseChargePointZaptec;
import io.openems.edge.tibber.smartcharging.TibberCommandException;
import io.openems.edge.tibber.smartcharging.TibberSmartCharging;

class ControllerEvseHandoverImplTest {

    @TempDir
    Path stateDirectory;

    @Test
    void testConfigurationLifecycleRecovery() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "off", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);

        try {
            sut.run();
            time.addAndGet(300_000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            clearInvocations(zaptec, tibber, ess);

            test.modified(MyConfig.create()
                    .setEnabled(false)
                    .setMode(OwnershipMode.OPENEMS)
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            verify(zaptec, atLeastOnce()).setControlSuspended(true);
            verify(zaptec, atLeastOnce()).setExternalControlActive(true);

            sut.run();

            verify(zaptec, never()).setControlSuspended(false);

            time.addAndGet(600_000);

            test.modified(MyConfig.create()
                    .setEnabled(true)
                    .setMode(OwnershipMode.OPENEMS)
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            sut.run();

            assertEquals("RECOVERING",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            time.addAndGet(299_000);
            sut.run();

            verify(zaptec, never()).setControlSuspended(false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("HEALTHY",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            // REST recovery alone must not release local control.
            verify(zaptec, never()).setControlSuspended(false);

            updateTibberSnapshot(tibber, "off", false);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testConfigurationDependencyMismatch() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "off", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);

        try {
            sut.run();
            time.addAndGet(300_000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            clearInvocations(zaptec, tibber, ess);

            test.modified(MyConfig.create()
                    .setEnabled(true)
                    .setMode(OwnershipMode.OPENEMS)
                    .setZaptec_id("evseChargePointZaptec1")
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            sut.run();

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals("NONE",
                    sut.channel(ControllerEvseHandover.ChannelId.ACTIVE_OWNER)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setControlSuspended(true);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(false);

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            verify(manager, never()).getComponent("evseChargePointZaptec1");
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testStartupAndLocalOwnership() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "off", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);

        try {
            sut.run();

            verify(zaptec, never()).setExternalControlActive(false);

            time.addAndGet(299_000);
            sut.run();

            verify(zaptec, never()).setExternalControlActive(false);

            time.addAndGet(1000);
            sut.run();

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());


            // Mode change must preserve healthy REST communication.
            clearInvocations(zaptec, tibber, ess);

            test.modified(MyConfig.create()
                    .setEnabled(true)
                    .setMode(OwnershipMode.OPENEMS)
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            sut.run();

            assertEquals("HEALTHY",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(true);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Short REST outage while OpenEMS owns the charger.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(false);
            time.addAndGet(10_000);
            clearInvocations(ess);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);


            verify(zaptec).setControlSuspended(true);
            verify(zaptec, never()).setExternalControlActive(true);

            assertEquals("DEGRADED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            time.addAndGet(119_000);
            clearInvocations(ess);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);


            assertEquals(false,
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED)
                            .getNextValue().get());

            when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
            time.addAndGet(1000);
            clearInvocations(ess);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);


            assertEquals("RECOVERING",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            // Change mode halfway through REST recovery.
            time.addAndGet(150_000);

            test.modified(MyConfig.create()
                    .setEnabled(true)
                    .setMode(OwnershipMode.HYBRID)
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            clearInvocations(ess);
            sut.run();

            assertEquals("RECOVERING",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setControlSuspended(false);

            // The original recovery deadline must remain unchanged.
            time.addAndGet(149_000);
            clearInvocations(ess);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);


            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(true);
            verify(tibber, never()).setSmartChargingEnabled(true);

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            time.addAndGet(1000);
            clearInvocations(ess);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);


            assertEquals("HEALTHY",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(true);
            verify(tibber, never()).setSmartChargingEnabled(true);

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());


            // Battery discharge release delay after REST recovery.
            clearInvocations(ess, zaptec, tibber);

            time.addAndGet(119_000);
            sut.run();

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            clearInvocations(ess);

            time.addAndGet(1000);
            sut.run();

            verify(ess, never()).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            assertEquals(false,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(true);
            verify(tibber, never()).setSmartChargingEnabled(true);


            // Long REST outage with manually disabled Tibber.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(false);
            time.addAndGet(10_000);
            sut.run();

            verify(zaptec, never()).setExternalControlActive(true);

            time.addAndGet(119_000);
            sut.run();

            verify(zaptec, never()).setExternalControlActive(true);

            // Failure timeout reached.
            time.addAndGet(1000);
            sut.run();

            assertEquals("FAILED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setExternalControlActive(true);
            verify(zaptec, never()).setControlSuspended(false);

            assertEquals("RETURN",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            // Reconcile ownership after releasing local control.
            time.addAndGet(1000);
            sut.run();

            assertEquals("TIBBER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).prepareExternalControl();

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

        } finally {
            test.deactivate();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "on, SURPLUS",
            "off, SURPLUS",
            "suspended, SURPLUS",
            "on, FORCE",
            "off, FORCE",
            "suspended, FORCE",
            "on, MINIMUM",
            "off, MINIMUM",
            "suspended, MINIMUM",
            "on, ZERO",
            "off, ZERO",
            "suspended, ZERO"
    })
    void testPersistentZaptecRecoveryPriority(
            String externalStatus, Mode evseMode) throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.isTakeoverRecoveryPending()).thenReturn(true);
        when(zaptec.recoverTakeoverGuard(true)).thenReturn(false);
        when(zaptec.recoverTakeoverGuard(false)).thenReturn(false);

        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, externalStatus, false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        evseMode,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);


        final boolean externalOwnerActive =
                "on".equals(externalStatus);

        try {
            // Simulate startup with persistent Zaptec recovery.
            sut.run();

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).prepareTakeoverGuard();
            verify(zaptec, never()).completeTakeoverGuard();
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // REST recovery delay has not yet elapsed.
            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).prepareTakeoverGuard();
            verify(zaptec, never()).completeTakeoverGuard();

            clearInvocations(zaptec, tibber, ess);

            // REST communication is now available for recovery.
            time.addAndGet(1000);
            updateTibberSnapshot(tibber, externalStatus, false);
            sut.run();

            assertEquals("RETURN",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            // Recovery must use the actual external owner status.
            verify(zaptec).recoverTakeoverGuard(externalOwnerActive);
            verify(zaptec, never())
                    .recoverTakeoverGuard(!externalOwnerActive);

            verify(zaptec, never()).prepareTakeoverGuard();
            verify(zaptec, never()).completeTakeoverGuard();
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // ESS protection must precede recovery writes.
            var recoveryOrder = inOrder(ess, zaptec);

            recoveryOrder.verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            recoveryOrder.verify(zaptec)
                    .recoverTakeoverGuard(externalOwnerActive);

            verify(ess, times(1)).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            // Recovery remains pending across multiple cycles.
            clearInvocations(zaptec, tibber, ess);

            for (int i = 0; i < 3; i++) {
                time.addAndGet(1000);
                updateTibberSnapshot(tibber, externalStatus, false);
                sut.run();

                assertEquals(true,
                        sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                                .getNextValue().get());
            }

            verify(zaptec, times(3))
                    .recoverTakeoverGuard(externalOwnerActive);

            verify(zaptec, never()).prepareTakeoverGuard();
            verify(zaptec, never()).completeTakeoverGuard();
            verify(tibber, never()).disableForHandover();

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Simulate successful restoration and persistent cleanup.
            when(zaptec.recoverTakeoverGuard(externalOwnerActive))
                    .thenAnswer(invocation -> {
                        when(zaptec.isTakeoverRecoveryPending())
                                .thenReturn(false);
                        return true;
                    });

            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(1000);
            updateTibberSnapshot(tibber, externalStatus, false);
            sut.run();

            verify(zaptec).recoverTakeoverGuard(externalOwnerActive);
            verify(zaptec).resetTakeoverGuard();

            // Do not start a new takeover in the completion cycle.
            verify(zaptec, never()).prepareTakeoverGuard();
            verify(zaptec, never()).completeTakeoverGuard();
            verify(tibber, never()).disableForHandover();

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            // A new takeover must not bypass the retry cooldown.
            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(1000);
            updateTibberSnapshot(tibber, externalStatus, false);
            sut.run();

            verify(zaptec, never()).recoverTakeoverGuard(true);
            verify(zaptec, never()).recoverTakeoverGuard(false);
            verify(zaptec, never()).prepareTakeoverGuard();
            verify(tibber, never()).disableForHandover();

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testRestFailoverWithTibberRestoration() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // REST recovery complete, but charger guard
            // has not yet been confirmed.
            when(zaptec.prepareTakeoverGuard()).thenReturn(false);
            when(zaptec.completeTakeoverGuard()).thenReturn(false);

            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(1000);
            sut.run();

            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).completeTakeoverGuard();
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            // ESS must be protected before the first guard write.
            var guardOrder = inOrder(ess, zaptec);
            guardOrder.verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);
            guardOrder.verify(zaptec).prepareTakeoverGuard();

            // Simulate persisted and confirmed charger guard.
            when(zaptec.isTakeoverRecoveryPending()).thenReturn(true);
            when(zaptec.prepareTakeoverGuard()).thenReturn(true);

            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(1000);
            sut.run();

            var disableOrder = inOrder(ess, zaptec, tibber);
            disableOrder.verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);
            disableOrder.verify(zaptec).prepareTakeoverGuard();
            disableOrder.verify(tibber).disableForHandover();

            verify(tibber, times(1)).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);

            // API command completed, but status still reports "on".
            disable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            // Cooldown elapsed, but snapshot generation is unchanged.
            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(10_000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Tibber is passive, but Zaptec has not yet
            // completed installation zeroing and charger restoration.
            when(zaptec.completeTakeoverGuard()).thenReturn(false);
            updateTibberSnapshot(tibber, "off", false);

            clearInvocations(zaptec, tibber, ess);

            time.addAndGet(2000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals("NONE",
                    sut.channel(ControllerEvseHandover.ChannelId.ACTIVE_OWNER)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // ESS constraint must precede guard completion.
            var order = inOrder(ess, zaptec);
            order.verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);
            order.verify(zaptec).completeTakeoverGuard();

            // Exactly one ESS constraint per controller cycle.
            verify(ess, times(1)).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            // Another cycle without confirmation.
            time.addAndGet(1000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Confirmed restoration and cleared persistent state
            // permit local ownership.
            when(zaptec.completeTakeoverGuard()).thenReturn(true);
            when(zaptec.isTakeoverRecoveryPending()).thenReturn(false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);

            // REST communication fails.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(false);
            time.addAndGet(10_000);
            sut.run();

            time.addAndGet(119_000);
            sut.run();

            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(true);

            // Failure timeout reached.
            time.addAndGet(1000);
            sut.run();

            verify(zaptec, atLeastOnce()).setExternalControlActive(true);

            assertEquals("RETURN",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            // Request restoration of Tibber Smart Charging.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).setSmartChargingEnabled(true);

            assertEquals(
                    TibberOwnershipStore.State.RESTORING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);

            // Restoration command completed.
            restore.complete(null);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.RESTORING,
                    store.load());

            // Tibber confirms enabled status.
            updateTibberSnapshot(tibber, "on", false);

            time.addAndGet(2000);
            sut.run();

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            assertEquals("TIBBER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(tibber, times(1)).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).prepareExternalControl();


            // REST recovery after successful Tibber failover.
            clearInvocations(zaptec, tibber, ess);

            var secondDisable = new java.util.concurrent.CompletableFuture<
                    TibberSmartCharging.DisableResult>();

            when(tibber.disableForHandover()).thenReturn(secondDisable);
            when(zaptec.isRestCommunicationHealthy()).thenReturn(true);

            time.addAndGet(1000);
            sut.run();

            assertEquals("RECOVERING",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED)
                            .getNextValue().get());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            // Recovery timeout reached: new takeover permitted.
            time.addAndGet(1000);
            sut.run();

            assertEquals("HEALTHY",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals(false,
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED)
                            .getNextValue().get());

            verify(tibber).disableForHandover();

            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);

            // Disable command succeeds, status confirmation follows.
            secondDisable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            verify(zaptec, never()).setExternalControlActive(false);

            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(2000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "OPENEMS, false",
        "HYBRID, false",
        "OPENEMS, true",
        "HYBRID, true"
    })
    void testSuspendedTibberTakeover(
            OwnershipMode mode,
            boolean suspendDuringTakeover) throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber,
                suspendDuringTakeover ? "on" : "suspended", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(mode)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            sut.run();
            time.addAndGet(300_000);
            sut.run();

            if (suspendDuringTakeover) {
                verify(tibber).disableForHandover();

                assertEquals(TibberOwnershipStore.State.DISABLING,
                        store.load());

                disable.complete(
                        TibberSmartCharging.DisableResult.SUSPENDED);

                time.addAndGet(1000);
                sut.run();

                assertEquals(TibberOwnershipStore.State.NONE,
                        store.load());

                // Old snapshot must not authorize local control.
                time.addAndGet(2000);
                sut.run();

                verify(zaptec, never())
                        .setControlSuspended(false);

                updateTibberSnapshot(tibber, "suspended", false);

                time.addAndGet(1000);
                sut.run();
            }

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(TibberOwnershipStore.State.NONE,
                    store.load());

            verify(zaptec, atLeastOnce())
                    .setControlSuspended(false);

            verify(tibber, times(suspendDuringTakeover ? 1 : 0))
                    .disableForHandover();

            clearInvocations(zaptec, tibber, ess);

            // Local ownership remains stable.
            for (int i = 0; i < 10; i++) {
                time.addAndGet(5000);
                updateTibberSnapshot(tibber, "suspended", false);
                sut.run();

                assertEquals("OPENEMS",
                        sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                                .getNextValue().get());
            }

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(true);

            // Return control without changing Tibber suspension.
            when(zaptec.prepareExternalControl()).thenReturn(true);

            test.modified(MyConfig.create()
                    .setEnabled(true)
                    .setMode(OwnershipMode.TIBBER)
                    .setStateDirectory(stateDirectory.toString())
                    .build());

            sut.run();
            time.addAndGet(1000);
            sut.run();

            assertEquals("TIBBER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(TibberOwnershipStore.State.NONE,
                    store.load());

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"on", "suspended"})
    void testManualTibberActivationDuringRestOutage(String externalStatus) throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);

            // API command completed, but status still reports "on".
            disable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);

            // Tibber confirms disabled status.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(2000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);


            // Short REST outage: preserve local ownership.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(false);
            time.addAndGet(10_000);
            sut.run();

            assertEquals("DEGRADED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec).setControlSuspended(true);
            verify(zaptec, never()).setExternalControlActive(true);

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            // User manually activates Tibber during the outage.
            clearInvocations(zaptec, tibber, ess);

            updateTibberSnapshot(tibber, externalStatus, false);

            time.addAndGet(10_000);
            sut.run();

            assertEquals("DEGRADED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals(false,
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_REQUIRED)
                            .getNextValue().get());

            assertEquals("on".equals(externalStatus) ? "TIBBER" : "OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            if ("on".equals(externalStatus)) {
                verify(zaptec, atLeastOnce()).setExternalControlActive(true);
            } else {
                verify(zaptec, never()).setExternalControlActive(true);
            }
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).prepareExternalControl();

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            verify(ess).addPowerConstraintAndValidate(
                    "EVSE Handover: max discharge",
                    SingleOrAllPhase.ALL,
                    Pwr.ACTIVE,
                    Relationship.LESS_OR_EQUALS,
                    0);

            // Remain passive until the REST recovery is complete.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
            time.addAndGet(1000);
            sut.run();

            time.addAndGet(299_000);
            sut.run();

            assertEquals("RECOVERING",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals("on".equals(externalStatus) ? "TIBBER" : "OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testPendingDisableDuringRestFailover() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            // Change ownership mode while disable is still pending.
            clearInvocations(zaptec, tibber, ess);

            for (var mode : new OwnershipMode[] {
                    OwnershipMode.OPENEMS, OwnershipMode.HYBRID }) {

                test.modified(MyConfig.create()
                        .setEnabled(true)
                        .setMode(mode)
                        .setStateDirectory(stateDirectory.toString())
                        .build());

                sut.run();

                assertEquals("HEALTHY",
                        sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                                .getNextValue().get());

                assertEquals(
                        TibberOwnershipStore.State.DISABLING,
                        store.load());

                assertEquals(false, disable.isDone());

                verify(tibber, never()).disableForHandover();
                verify(tibber, never()).setSmartChargingEnabled(true);
                verify(zaptec, never()).setExternalControlActive(false);
                verify(zaptec, never()).setControlSuspended(false);
            }

            // REST fails while Tibber disable is still pending.
            clearInvocations(zaptec, tibber, ess);

            when(zaptec.isRestCommunicationHealthy()).thenReturn(false);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            // Reach Tibber command timeout before REST failover.
            time.addAndGet(119_000);
            sut.run();

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(false, disable.isDone());

            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).setExternalControlActive(false);

            // REST failure timeout also reached.
            time.addAndGet(1000);
            sut.run();

            assertEquals("FAILED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            // Even after a prolonged outage, no competing command.
            time.addAndGet(300_000);
            sut.run();

            assertEquals(false, disable.isDone());
            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(tibber, never()).disableForHandover();
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Original disable command eventually succeeds.
            disable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(tibber, never()).setSmartChargingEnabled(true);

            // Confirm the delayed disable through Tibber feedback.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(2000);
            sut.run();

            verify(tibber).setSmartChargingEnabled(true);

            assertEquals(
                    TibberOwnershipStore.State.RESTORING,
                    store.load());

            // Restoration succeeds.
            restore.complete(null);

            updateTibberSnapshot(tibber, "on", false);

            time.addAndGet(1000);
            sut.run();

            time.addAndGet(2000);
            sut.run();

            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            assertEquals("TIBBER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(tibber, times(1)).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            assertEquals(true,
                    sut.channel(ControllerEvseHandover.ChannelId.ESS_DISCHARGE_BLOCKED)
                            .getNextValue().get());

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testAmbiguousTibberDisable() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            clearInvocations(zaptec, tibber, ess);

            // HTTP timeout: server-side mutation outcome unknown.
            disable.completeExceptionally(
                    new java.util.concurrent.TimeoutException(
                            "Simulated Tibber HTTP timeout"));

            updateTibberSnapshot(tibber, null, true);

            time.addAndGet(1000);
            sut.run();

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Communication recovers, but Tibber is now off.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(15_000);
            sut.run();

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            // Ambiguity must not disappear merely with elapsed time.
            time.addAndGet(600_000);
            sut.run();

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);


            // User resolves ambiguous ownership by enabling Tibber.
            clearInvocations(zaptec, tibber, ess);

            var retryDisable = new java.util.concurrent.CompletableFuture<
                    TibberSmartCharging.DisableResult>();

            when(tibber.disableForHandover()).thenReturn(retryDisable);

            updateTibberSnapshot(tibber, "on", false);

            time.addAndGet(1000);
            sut.run();

            // Previous ambiguity resolved; a new takeover is permitted.
            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(tibber).disableForHandover();

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // New disable command completes successfully.
            retryDisable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            verify(zaptec, never()).setExternalControlActive(false);

            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(2000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            TibberCommandException.Outcome.class)
    void testTypedTibberDisableFailure(TibberCommandException.Outcome outcome) throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Remember the generation before the disable request.
            long preCommandGeneration =
                    tibber.getStatusSnapshot().generation();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            clearInvocations(zaptec, tibber, ess);

            disable.completeExceptionally(
                    new TibberCommandException(
                            outcome,
                            new java.util.concurrent.TimeoutException(
                                    "Simulated Tibber HTTP timeout")));

            updateTibberSnapshot(tibber, null, true);

            time.addAndGet(1000);
            sut.run();

            var expectedOwnership = switch (outcome) {
                case NOT_EXECUTED ->
                    TibberOwnershipStore.State.NONE;
                case OUTCOME_UNKNOWN ->
                    TibberOwnershipStore.State.DISABLING;
                case ACKNOWLEDGED ->
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS;
            };

            assertEquals(expectedOwnership, store.load());

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Cooldown elapsed, but communication is still unavailable.
            time.addAndGet(15_000);
            sut.run();

            assertEquals(expectedOwnership, store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);


            // A valid-looking off snapshot from the old generation
            // must not authorize local control.
            when(tibber.getStatusSnapshot()).thenReturn(
                    new TibberSmartCharging.StatusSnapshot(
                            preCommandGeneration,
                            false,
                            "off",
                            null,
                            false,
                            System.nanoTime()));

            time.addAndGet(1000);
            sut.run();

            assertEquals(expectedOwnership, store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // A newer but internally inconsistent snapshot
            // must not release the generation barrier.
            when(tibber.getStatusSnapshot()).thenReturn(
                    new TibberSmartCharging.StatusSnapshot(
                            preCommandGeneration + 2,
                            true,
                            "off",
                            null,
                            false,
                            System.nanoTime()));

            time.addAndGet(1000);
            sut.run();

            assertEquals(expectedOwnership, store.load());

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Communication recovers with a valid off status.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals(expectedOwnership, store.load());

            if (outcome == TibberCommandException.Outcome.OUTCOME_UNKNOWN) {
                assertEquals("FAULT",
                        sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                                .getNextValue().get());

                verify(zaptec, never()).setExternalControlActive(false);
                verify(zaptec, never()).setControlSuspended(false);
            } else {
                assertEquals("OPENEMS",
                        sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                                .getNextValue().get());

                verify(zaptec, atLeastOnce()).setExternalControlActive(false);
                verify(zaptec, atLeastOnce()).setControlSuspended(false);
            }

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            TibberCommandException.Outcome.class)
    void testTypedTibberDisableDuringRestFailover(TibberCommandException.Outcome outcome) throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            clearInvocations(zaptec, tibber, ess);

            disable.completeExceptionally(
                    new TibberCommandException(
                            outcome,
                            new java.util.concurrent.TimeoutException(
                                    "Simulated Tibber HTTP timeout")));

            updateTibberSnapshot(tibber, null, true);

            time.addAndGet(1000);
            sut.run();

            var expectedOwnership = switch (outcome) {
                case NOT_EXECUTED ->
                    TibberOwnershipStore.State.NONE;
                case OUTCOME_UNKNOWN ->
                    TibberOwnershipStore.State.DISABLING;
                case ACKNOWLEDGED ->
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS;
            };

            assertEquals(expectedOwnership, store.load());

            assertEquals("FAULT",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).setSmartChargingEnabled(true);

            // Zaptec REST communication fails as well.
            when(zaptec.isRestCommunicationHealthy())
                    .thenReturn(false);

            time.addAndGet(1000);
            sut.run();

            time.addAndGet(120_000);
            sut.run();

            assertEquals(expectedOwnership, store.load());

            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Tibber communication recovers independently of Zaptec.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("FAILED",
                    sut.channel(ControllerEvseHandover.ChannelId.REST_FAILOVER_STATE)
                            .getNextValue().get());

            if (outcome == TibberCommandException.Outcome.ACKNOWLEDGED) {
                verify(tibber).setSmartChargingEnabled(true);

                assertEquals(TibberOwnershipStore.State.RESTORING,
                        store.load());

                restore.complete(null);

                time.addAndGet(1000);
                sut.run();

                assertEquals(TibberOwnershipStore.State.RESTORING,
                        store.load());

                updateTibberSnapshot(tibber, "on", false);

                time.addAndGet(2000);
                sut.run();

                assertEquals(TibberOwnershipStore.State.NONE,
                        store.load());

                assertEquals("TIBBER",
                        sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                                .getNextValue().get());

                verify(tibber, times(1)).setSmartChargingEnabled(true);

            } else {
                assertEquals(expectedOwnership, store.load());

                assertEquals(
                        outcome == TibberCommandException.Outcome.OUTCOME_UNKNOWN
                                ? "FAULT" : "TIBBER",
                        sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                                .getNextValue().get());

                verify(tibber, never()).setSmartChargingEnabled(true);
            }

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).prepareExternalControl();
            verify(tibber, never()).disableForHandover();

        } finally {
            test.deactivate();
        }
    }


    @Test
    void testTibberComponentReplacementDuringDisable() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Advance the original component's generation.
            updateTibberSnapshot(tibber, "on", false);
            updateTibberSnapshot(tibber, "on", false);

            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Remember the generation before the disable request.
            long preCommandGeneration =
                    tibber.getStatusSnapshot().generation();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            clearInvocations(zaptec, tibber, ess);

            // Replace the Tibber component while its command is pending.
            var replacement = mock(
                    TibberSmartCharging.class, RETURNS_DEEP_STUBS);

            when(replacement.isEnabled()).thenReturn(true);
            var replacementIdentity = tibber.getOwnershipIdentity();

            when(replacement.getOwnershipIdentity())
                    .thenReturn(replacementIdentity);

            when(replacement.getStatusSnapshot()).thenReturn(
                    new TibberSmartCharging.StatusSnapshot(
                            1L, false, "off", null, false,
                            System.nanoTime()));

            when(manager.getComponent("tibberSmartCharging0"))
                    .thenReturn(replacement);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(replacement, never()).disableForHandover();
            verify(replacement, never()).setSmartChargingEnabled(true);

            // The old component's command completes successfully.
            disable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Cooldown elapsed, but replacement generation is unchanged.
            time.addAndGet(10_000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(replacement, never()).disableForHandover();
            verify(replacement, never()).setSmartChargingEnabled(true);

            // A new observation from the replacement component
            // releases the snapshot barrier.
            updateTibberSnapshot(replacement, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);
            verify(replacement, never()).disableForHandover();
            verify(replacement, never()).setSmartChargingEnabled(true);


            // Replace the component again during established local ownership.
            clearInvocations(zaptec, tibber, replacement, ess);

            var secondReplacement = mock(
                    TibberSmartCharging.class, RETURNS_DEEP_STUBS);

            when(secondReplacement.isEnabled()).thenReturn(true);
            when(secondReplacement.getOwnershipIdentity())
                    .thenReturn(replacementIdentity);

            updateTibberSnapshot(secondReplacement, "off", false);

            when(manager.getComponent("tibberSmartCharging0"))
                    .thenReturn(secondReplacement);

            time.addAndGet(1000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setControlSuspended(true);
            verify(zaptec, atLeastOnce()).setExternalControlActive(true);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(false);

            // The same generation must not restore local control.
            time.addAndGet(10_000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(false);

            // Fresh confirmation allows local ownership again.
            updateTibberSnapshot(secondReplacement, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(zaptec, atLeastOnce()).setExternalControlActive(false);

            verify(secondReplacement, never()).disableForHandover();
            verify(secondReplacement, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }

    @Test
    void testTibberLifecycleChangeDuringDisable() throws Exception {
        var clock = createDummyClock();
        var time = new AtomicLong(1000);

        var sut = new ControllerEvseHandoverImpl();
        sut.setMonotonicMillis(time::get);

        var zaptec = mock(EvseChargePointZaptec.class, RETURNS_DEEP_STUBS);
        var tibber = mock(TibberSmartCharging.class, RETURNS_DEEP_STUBS);
        var ess = mock(ManagedSymmetricEss.class, RETURNS_DEEP_STUBS);
        var manager = mock(ComponentManager.class);

        when(manager.getClock()).thenReturn(clock);

        when(zaptec.isEnabled()).thenReturn(true);
        when(zaptec.isRestCommunicationHealthy()).thenReturn(true);
        when(zaptec.isControlQuiescent()).thenReturn(true);
        when(zaptec.prepareTakeoverGuard()).thenReturn(true);
        when(zaptec.completeTakeoverGuard()).thenReturn(true);
        when(zaptec.getActivePower().get()).thenReturn(0);

        when(tibber.isEnabled()).thenReturn(true);
        when(tibber.getOwnershipIdentity()).thenReturn("7da496c2ec93a39aeb3b063489dad141c2d32d40d87e0acd8174e2f32cfdb020");
        updateTibberSnapshot(tibber, "on", false);

        when(ess.isEnabled()).thenReturn(true);
        when(ess.getActivePower().get()).thenReturn(0);

        var cpAbilities = ChargePointAbilities.create()
                .setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(
                        THREE_PHASE, 6000, 16000))
                .setIsReadyForCharging(true)
                .setIsEvConnected(true)
                .build();

        var evAbilities = ElectricVehicleAbilities.create()
                .setCapacity(64000)
                .setSinglePhaseLimitInMilliAmpere(6000, 32000)
                .setThreePhaseLimitInMilliAmpere(6000, 16000)
                .build();

        var combined = CombinedAbilities.createFrom(
                cpAbilities, evAbilities).build();

        var evse = new DummyControllerEvseSingle("ctrlEvseSingle0")
                .withParams(new Params(
                        "ctrlEvseSingle0",
                        "evseChargePointZaptec0",
                        Mode.SURPLUS,
                        0,
                        ChargeSession.create(clock),
                        null,
                        new History(),
                        EvseSingleState.CHARGING,
                        PhaseSwitching.DISABLE,
                        combined,
                        null));

        when(manager.getComponent("evseChargePointZaptec0"))
                .thenReturn(zaptec);
        when(manager.getComponent("tibberSmartCharging0"))
                .thenReturn(tibber);
        when(manager.getComponent("ctrlEvseSingle0"))
                .thenReturn(evse);
        when(manager.getComponent("batteryInverter0"))
                .thenReturn(ess);

        var config = MyConfig.create()
                .setEnabled(true)
                .setMode(OwnershipMode.HYBRID)
                .setStateDirectory(stateDirectory.toString())
                .build();

        var test = new ComponentTest(sut)
                .addReference("componentManager", manager)
                .addReference("sum", new DummySum().withGridActivePower(-5000))
                .activate(config);


        var store = new TibberOwnershipStore(
                stateDirectory.toString(),
                config.id(),
                tibber.getOwnershipIdentity());

        var disable = new java.util.concurrent.CompletableFuture<
                TibberSmartCharging.DisableResult>();

        var restore = new java.util.concurrent.CompletableFuture<Void>();

        when(tibber.disableForHandover()).thenReturn(disable);
        when(tibber.setSmartChargingEnabled(true)).thenReturn(restore);

        try {
            // Advance the original component's generation.
            updateTibberSnapshot(tibber, "on", false);
            updateTibberSnapshot(tibber, "on", false);

            // Startup recovery.
            sut.run();
            assertEquals(TibberOwnershipStore.State.NONE, store.load());

            time.addAndGet(299_000);
            sut.run();

            verify(tibber, never()).disableForHandover();

            // Remember the generation before the disable request.
            long preCommandGeneration =
                    tibber.getStatusSnapshot().generation();

            // Recovery complete: request Tibber disable.
            time.addAndGet(1000);
            sut.run();

            verify(tibber).disableForHandover();
            assertEquals(TibberOwnershipStore.State.DISABLING, store.load());

            verify(zaptec, never()).setExternalControlActive(false);


            clearInvocations(zaptec, tibber, ess);

            // Reactivate the same component while its command is pending.
            when(tibber.getStatusSnapshot()).thenReturn(
                    new TibberSmartCharging.StatusSnapshot(
                            preCommandGeneration + 3L,
                            false, "off", null, false,
                            System.nanoTime(), 2L));

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLING,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // The previous lifecycle's command completes successfully.
            disable.complete(
                    TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST);

            time.addAndGet(1000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);

            // Cooldown elapsed, but snapshot generation is unchanged.
            time.addAndGet(10_000);
            sut.run();

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, never()).setExternalControlActive(false);
            verify(zaptec, never()).setControlSuspended(false);
            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

            // A new observation from the current lifecycle
            // releases the snapshot barrier.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setExternalControlActive(false);
            verify(zaptec, atLeastOnce()).setControlSuspended(false);

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);


            // Reactivate the same instance during local ownership.
            clearInvocations(zaptec, tibber, ess);

            long previousGeneration =
                    tibber.getStatusSnapshot().generation();

            when(tibber.getStatusSnapshot()).thenReturn(
                    new TibberSmartCharging.StatusSnapshot(
                            previousGeneration + 3L,
                            false, "off", null, false,
                            System.nanoTime(), 4L));

            time.addAndGet(1000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setControlSuspended(true);
            verify(zaptec, atLeastOnce()).setExternalControlActive(true);
            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(false);

            // The same generation must not restore local control.
            time.addAndGet(10_000);
            sut.run();

            assertEquals("TAKEOVER",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            verify(zaptec, never()).setControlSuspended(false);
            verify(zaptec, never()).setExternalControlActive(false);

            // Fresh confirmation allows local ownership again.
            updateTibberSnapshot(tibber, "off", false);

            time.addAndGet(1000);
            sut.run();

            assertEquals("OPENEMS",
                    sut.channel(ControllerEvseHandover.ChannelId.HANDOVER_STATE)
                            .getNextValue().get());

            assertEquals(
                    TibberOwnershipStore.State.DISABLED_BY_OPENEMS,
                    store.load());

            verify(zaptec, atLeastOnce()).setControlSuspended(false);
            verify(zaptec, atLeastOnce()).setExternalControlActive(false);

            verify(tibber, never()).disableForHandover();
            verify(tibber, never()).setSmartChargingEnabled(true);

        } finally {
            test.deactivate();
        }
    }

    private static void updateTibberSnapshot(
            TibberSmartCharging tibber,
            String status,
            boolean communicationFailed) {

        var previous = tibber.getStatusSnapshot();

        long generation = previous == null
                ? 1L : previous.generation() + 1L;

        Boolean enabled = status == null
                ? null : !"off".equals(status);

        var snapshot = new TibberSmartCharging.StatusSnapshot(
                generation,
                enabled,
                status,
                null,
                communicationFailed,
                System.nanoTime(),
                previous == null ? 0L : previous.lifecycleEpoch());

        when(tibber.getStatusSnapshot()).thenReturn(snapshot);
    }

}
