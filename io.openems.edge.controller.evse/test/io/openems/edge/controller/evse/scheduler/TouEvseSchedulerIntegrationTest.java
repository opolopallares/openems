package io.openems.edge.controller.evse.scheduler;

import static io.openems.edge.controller.evse.TestUtils.createSingleCtrl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import io.openems.common.test.TestUtils;
import io.openems.edge.controller.ess.timeofusetariff.EnergyScheduler;
import io.openems.edge.controller.ess.timeofusetariff.StateMachine;
import io.openems.edge.controller.evse.cluster.DistributionStrategy;
import io.openems.edge.controller.evse.cluster.LogVerbosity;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.energy.api.simulation.EssChargePlan;
import io.openems.edge.energy.api.test.DummyEnergySchedulable;
import io.openems.edge.energy.api.test.EnergyScheduleTester;

class TouEvseSchedulerIntegrationTest {

    private static final String TOU_ID = "ctrlEssTimeOfUseTariff0";
    private static final String CLUSTER_ID = "ctrlEvseCluster0";
    private static final String EVSE_ID = "ctrlEvseSingle0";

    private record Result(
            int evEnergy,
            int essEnergy,
            int gridEnergy,
            boolean planPublished,
            boolean dependencyRegistered) {
    }

    private static Result simulate(
            boolean useTouBudget,
            boolean reverseOrder,
            Mode evseMode) {
        return simulate(useTouBudget, reverseOrder, evseMode,
                evseMode == Mode.SURPLUS ? 30 : 0);
    }

    private static Result simulate(
            boolean useTouBudget,
            boolean reverseOrder,
            Mode evseMode,
            int targetPeriod) {
        return simulate(useTouBudget, reverseOrder, evseMode,
                targetPeriod, StateMachine.BALANCING);
    }

    private static Result simulate(
            boolean useTouBudget,
            boolean reverseOrder,
            Mode evseMode,
            int targetPeriod,
            StateMachine touMode) {

        final var clock = TestUtils.createDummyClock();

        final var single = createSingleCtrl(clock)
                .setCtrlSingleId(EVSE_ID)
                .setMode(evseMode)
                .setChargePointAbilities(cp -> cp
                        .setIsEvConnected(true))
                .build();

        final var nativeConfig =
                EvseEnergyScheduler.ClusterEshConfig.from(
                        DistributionStrategy.EQUAL_POWER,
                        LogVerbosity.NONE,
                        ImmutableList.of(single.getParams()));

        final var clusterConfig =
                new EvseEnergyScheduler.ClusterEshConfig(
                        DistributionStrategy.EQUAL_POWER,
                        LogVerbosity.NONE,
                        nativeConfig.singleParams(),
                        useTouBudget, TOU_ID, 95);

        final var evse = new DummyEnergySchedulable<>(
                "Evse.Controller.Cluster", CLUSTER_ID,
                cmp -> EvseEnergyScheduler.buildEnergyScheduleHandler(
                        cmp, () -> clock, () -> clusterConfig))
                .getEnergyScheduleHandler();

        final var tou = new DummyEnergySchedulable<>(
                "Controller.Ess.TimeOfUseTariff", TOU_ID,
                cmp -> EnergyScheduler.buildEnergyScheduleHandler(
                        cmp,
                        () -> new EnergyScheduler.Config(
                                List.of(touMode),
                                null, null)))
                .getEnergyScheduleHandler();

        final var tester = reverseOrder
                ? EnergyScheduleTester.from(tou, evse)
                : EnergyScheduleTester.from(evse, tou);

        // Compare identical initial session conditions.
        // Do not accumulate charging energy in earlier periods.
        final var sp =
                tester.simulatePeriodIndexWithBeforeControllers(
                        targetPeriod, 0, 0);

        final var model = sp.ef();
        final var flow = model.solve();

        final boolean planPublished =
                model.getEssChargePlan(TOU_ID)
                        .map(p -> p.strategy()
                                == EssChargePlan.Strategy.BALANCING)
                        .orElse(false);

        return new Result(
                flow.getManagedConsumption(EVSE_ID),
                flow.getEss(),
                flow.getGrid(),
                planPublished,
                model.getSimulationPrerequisites(TOU_ID)
                        .contains(CLUSTER_ID));
    }

    @Test
    void testBalancingReservesBatteryPower() {
        final var result = simulate(true, false, Mode.SURPLUS);

        assertTrue(result.planPublished());
        assertTrue(result.dependencyRegistered());
        assertEquals(0, result.evEnergy());
        assertTrue(result.essEnergy() < 0);
        assertEquals(0, result.gridEnergy());
    }

    @Test
    void testLimitChargeWithoutLimitFallsBackToBalancing() {
        final var balancing = simulate(
                true, false, Mode.SURPLUS,
                30, StateMachine.BALANCING);

        final var limitCharge = simulate(
                true, false, Mode.SURPLUS,
                30, StateMachine.LIMIT_CHARGE);

        assertTrue(limitCharge.planPublished());
        assertTrue(limitCharge.dependencyRegistered());
        assertEquals(balancing, limitCharge);
    }

    @Test
    void testLimitChargeFallbackWithReverseHandlerOrder() {
        final var balancing = simulate(
                true, false, Mode.SURPLUS,
                30, StateMachine.BALANCING);

        final var limitCharge = simulate(
                true, true, Mode.SURPLUS,
                30, StateMachine.LIMIT_CHARGE);

        assertTrue(limitCharge.planPublished());
        assertEquals(balancing, limitCharge);
    }

    @Test
    void testReverseHandlerOrder() {
        assertEquals(
                simulate(true, false, Mode.SURPLUS),
                simulate(true, true, Mode.SURPLUS));
    }

    @Test
    void testNativeBudgetRemainsAvailable() {
        final var nativeResult =
                simulate(false, false, Mode.SURPLUS);

        final var coupledResult =
                simulate(true, false, Mode.SURPLUS);

        assertEquals(false, nativeResult.dependencyRegistered());
        assertTrue(nativeResult.evEnergy()
                > coupledResult.evEnergy());
    }

    @Test
    void testForceIsNotRestrictedByTouBudget() {
        final var nativeResult =
                simulate(false, false, Mode.FORCE);

        final var coupledResult =
                simulate(true, false, Mode.FORCE);

        assertTrue(nativeResult.evEnergy() > 0,
                () -> "Native: " + nativeResult);

        assertTrue(coupledResult.evEnergy() > 0,
                () -> "Coupled: " + coupledResult);

        assertEquals(nativeResult.evEnergy(),
                coupledResult.evEnergy(),
                () -> "Native: " + nativeResult
                        + "; Coupled: " + coupledResult);
    }


    @Test
    void testMinimumWithPvSurplus() {
        final var baseline =
                simulate(true, false, Mode.MINIMUM, 0);

        final var nativeResult =
                simulate(false, false, Mode.MINIMUM, 30);

        final var coupledResult =
                simulate(true, false, Mode.MINIMUM, 30);

        assertTrue(baseline.evEnergy() > 0);

        assertTrue(coupledResult.evEnergy()
                >= baseline.evEnergy(),
                () -> "Minimum not maintained: " + coupledResult);

        assertTrue(coupledResult.evEnergy()
                <= nativeResult.evEnergy(),
                () -> "Native: " + nativeResult
                        + "; Coupled: " + coupledResult);
    }

    @Test
    void testMinimumIsNotRestrictedByTouBudget() {
        final var nativeResult =
                simulate(false, false, Mode.MINIMUM);

        final var coupledResult =
                simulate(true, false, Mode.MINIMUM);

        assertTrue(nativeResult.evEnergy() > 0,
                () -> "Native: " + nativeResult);

        assertTrue(coupledResult.evEnergy() > 0,
                () -> "Coupled: " + coupledResult);

        assertEquals(nativeResult.evEnergy(),
                coupledResult.evEnergy(),
                () -> "Native: " + nativeResult
                        + "; Coupled: " + coupledResult);
    }
}
