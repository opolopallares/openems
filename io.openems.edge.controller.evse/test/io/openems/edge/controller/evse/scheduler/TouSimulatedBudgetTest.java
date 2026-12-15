package io.openems.edge.controller.evse.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;

import io.openems.common.jscalendar.JSCalendar;
import io.openems.edge.controller.evse.cluster.DistributionStrategy;
import io.openems.edge.controller.evse.cluster.LogVerbosity;
import io.openems.edge.energy.api.Environment;
import io.openems.edge.energy.api.simulation.EnergyFlow;
import io.openems.edge.energy.api.simulation.EssChargePlan;
import io.openems.edge.energy.api.simulation.EssChargePlan.Strategy;
import io.openems.edge.energy.api.simulation.GlobalOptimizationContext;
import io.openems.edge.energy.api.simulation.GlobalScheduleContext;
import io.openems.edge.energy.api.simulation.periods.Periods;
import io.openems.edge.energy.api.test.DummyGlobalOptimizationContext;

class TouSimulatedBudgetTest {

    private static final String TOU_ID = "ctrlEssTimeOfUseTariff0";

    private static int budget(
            boolean enabled,
            int initialEnergy,
            int production,
            Strategy strategy,
            Integer limitChargePower,
            int prioritySoc) {

        final var clock = DummyGlobalOptimizationContext.CLOCK;
        final var time = DummyGlobalOptimizationContext.TIME;

        final var periods = Periods.builder(Environment.TEST)
                .addPeriodIfValid(
                        time, null, production, 250, 300.0, null)
                .build();

        final var goc = new GlobalOptimizationContext(
                clock, Environment.TEST, time,
                ImmutableList.of(), ImmutableList.of(),
                new GlobalOptimizationContext.Grid(
                        16000, 20000, 19000,
                        JSCalendar.Tasks.empty()),
                new GlobalOptimizationContext.Ess(
                        initialEnergy, 20000, 5000, 5000),
                periods);

        final var gsc = GlobalScheduleContext.from(goc);
        final var period = goc.periods().get(0);
        final var ef = EnergyFlow.Model.from(gsc, period);

        if (strategy != null) {
            ef.setEssChargePlan(TOU_ID,
                    new EssChargePlan(
                            strategy, 5000, limitChargePower));
        }

        final var config =
                new EvseEnergyScheduler.ClusterEshConfig(
                        DistributionStrategy.EQUAL_POWER,
                        LogVerbosity.NONE,
                        ImmutableMap.of(),
                        enabled, TOU_ID, prioritySoc);

        return EvseEnergyScheduler.calculateSimulatedExcessPower(
                period, gsc, ef, config);
    }


    @Test
    void testHourlyBudget() {
        final var base =
                DummyGlobalOptimizationContext.fromHandlers();

        final var goc = new GlobalOptimizationContext(
                base.clock(), base.environment(),
                base.startTime(), base.eshs(),
                base.eshsWithDifferentModes(), base.grid(),
                new GlobalOptimizationContext.Ess(
                        16000, 20000, 5000, 5000),
                base.periods());

        final var gsc = GlobalScheduleContext.from(goc);

        final var period =
                new GlobalOptimizationContext.Period.Hour(
                        0, base.startTime(), null,
                        io.openems.edge.energy.api.simulation
                                .periods.PeriodData.builder().build(),
                        ImmutableList.of());

        // One-hour energies in Wh.
        final var ef = new EnergyFlow.Model(
                8000, 1000, 4000, 5000, 16000, 19000);

        final var config =
                new EvseEnergyScheduler.ClusterEshConfig(
                        DistributionStrategy.EQUAL_POWER,
                        LogVerbosity.NONE,
                        ImmutableMap.of(),
                        true, TOU_ID, 95);

        ef.setEssChargePlan(TOU_ID,
                new EssChargePlan(
                        Strategy.BALANCING, 5000, null));

        assertEquals(2000,
                EvseEnergyScheduler.calculateSimulatedExcessPower(
                        period, gsc, ef, config));

        ef.setEssChargePlan(TOU_ID,
                new EssChargePlan(
                        Strategy.LIMIT_CHARGE, 5000, 1500));

        assertEquals(5400,
                EvseEnergyScheduler.calculateSimulatedExcessPower(
                        period, gsc, ef, config));

        ef.setEssChargePlan(TOU_ID,
                new EssChargePlan(
                        Strategy.DELAY_CHARGE, 5000, null));

        assertEquals(7000,
                EvseEnergyScheduler.calculateSimulatedExcessPower(
                        period, gsc, ef, config));
    }

    @Test
    void testNativeBudget() {
        assertEquals(7000,
                budget(false, 16000, 2000,
                        Strategy.BALANCING, null, 95));
    }

    @Test
    void testNativeWithoutTouPlan() {
        assertEquals(7000,
                budget(false, 16000, 2000,
                        null, null, 95));
    }

    @Test
    void testBalancing() {
        assertEquals(2000,
                budget(true, 16000, 2000,
                        Strategy.BALANCING, null, 95));
    }

    @Test
    void testPriorityThreshold() {
        assertEquals(2000,
                budget(true, 18800, 2000,
                        Strategy.BALANCING, null, 95));

        assertEquals(2000,
                budget(true, 18899, 2000,
                        Strategy.BALANCING, null, 95));

        assertEquals(7000,
                budget(true, 18900, 2000,
                        Strategy.BALANCING, null, 95));

        assertEquals(7000,
                budget(true, 19000, 2000,
                        Strategy.BALANCING, null, 95));
    }

    @Test
    void testCustomPriorityThreshold() {
        assertEquals(7000,
                budget(true, 16000, 2000,
                        Strategy.BALANCING, null, 80));
    }

    @Test
    void testLimitCharge() {
        assertEquals(5400,
                budget(true, 16000, 2000,
                        Strategy.LIMIT_CHARGE, 1500, 95));
    }

    @Test
    void testLimitChargeAbovePrioritySoc() {
        assertEquals(7000,
                budget(true, 19000, 2000,
                        Strategy.LIMIT_CHARGE, 1500, 95));
    }

    @Test
    void testUndefinedLimitCharge() {
        assertEquals(0,
                budget(true, 16000, 2000,
                        Strategy.LIMIT_CHARGE, null, 95));
    }

    @Test
    void testUndefinedLimitAbovePrioritySoc() {
        assertEquals(7000,
                budget(true, 19000, 2000,
                        Strategy.LIMIT_CHARGE, null, 95));
    }

    @Test
    void testDelayCharge() {
        assertEquals(7000,
                budget(true, 16000, 2000,
                        Strategy.DELAY_CHARGE, null, 95));
    }

    @Test
    void testNativeTouStrategy() {
        assertEquals(7000,
                budget(true, 16000, 2000,
                        Strategy.NATIVE, null, 95));
    }

    @Test
    void testMissingTouPlan() {
        assertEquals(0,
                budget(true, 16000, 2000,
                        null, null, 95));
    }

    @Test
    void testInsufficientSurplus() {
        assertEquals(0,
                budget(true, 16000, 1000,
                        Strategy.BALANCING, null, 95));
    }

    @Test
    void testNoSurplus() {
        assertEquals(0,
                budget(true, 16000, 100,
                        Strategy.DELAY_CHARGE, null, 95));
    }
}
