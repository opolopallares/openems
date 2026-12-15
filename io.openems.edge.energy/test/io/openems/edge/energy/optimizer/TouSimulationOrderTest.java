package io.openems.edge.energy.optimizer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

import io.openems.edge.energy.api.simulation.EnergyFlow;
import io.openems.edge.energy.api.simulation.EssChargePlan;

public class TouSimulationOrderTest {

    private static EnergyFlow.Model model() {
        // Quarter-hour energies in Wh:
        // PV 8000 W, household 1000 W,
        // ESS maximum charge/discharge 5000 W.
        return new EnergyFlow.Model(
                2000, 250, 1250, 1250, 5000, 5000);
    }

    @Test
    public void testNativeOrder() {
        final var ef = model();

        assertEquals(List.of(0, 1, 2),
                Simulator.resolveSimulationOrder(
                        List.of("tou",
                                "evse",
                                "other"), ef));
    }

    @Test
    public void testTouAfterEvse() {
        final var ef = model();
        ef.requireSimulationBefore("evse", "tou");

        assertEquals(List.of(0, 2, 1, 3),
                Simulator.resolveSimulationOrder(
                        List.of("a",
                                "tou",
                                "evse",
                                "b"), ef));
    }

    @Test
    public void testAlreadyCorrectOrder() {
        final var ef = model();
        ef.requireSimulationBefore("evse", "tou");

        assertEquals(List.of(0, 1),
                Simulator.resolveSimulationOrder(
                        List.of("evse",
                                "tou"), ef));
    }

    @Test
    public void testMissingController() {
        final var ef = model();
        ef.requireSimulationBefore("missing", "tou");

        assertEquals(List.of(0, 1),
                Simulator.resolveSimulationOrder(
                        List.of("tou",
                                "other"), ef));
    }

    @Test
    public void testCyclicDependency() {
        final var ef = model();
        ef.requireSimulationBefore("evse", "tou");
        ef.requireSimulationBefore("tou", "evse");

        try {
            Simulator.resolveSimulationOrder(
                    List.of("tou", "evse"), ef);
            fail("Expected cyclic dependency to be rejected");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Cyclic"));
        }
    }

    @Test
    public void testPeriodIsolation() {
        final var first = model();
        final var second = model();

        first.requireSimulationBefore("evse", "tou");

        first.setEssChargePlan("tou",
                new EssChargePlan(
                        EssChargePlan.Strategy.LIMIT_CHARGE,
                        5000, 1500));

        assertTrue(first.getEssChargePlan("tou").isPresent());
        assertTrue(second.getEssChargePlan("tou").isEmpty());
        assertTrue(second.getSimulationPrerequisites("tou").isEmpty());
    }

    @Test
    public void testBalancingBelowPrioritySoc() {
        final var ef = model();

        // EV receives 2000 W, ESS receives 5000 W.
        assertEquals(500, ef.addManagedConsumption("evse", 500));

        ef.commitEss(-ef.getSurplus());

        final var result = ef.solve();

        assertEquals(-1250, result.getEss());
        assertEquals(0, result.getGrid());
    }

    @Test
    public void testBalancingAbovePrioritySoc() {
        final var ef = model();

        // EV receives the entire 7000 W surplus.
        assertEquals(1750, ef.addManagedConsumption("evse", 1750));

        ef.commitEss(-ef.getSurplus());

        final var result = ef.solve();

        assertEquals(0, result.getEss());
        assertEquals(0, result.getGrid());
    }

    @Test
    public void testLimitCharge() {
        final var ef = model();

        // EV 5400 W, ESS 1500 W, export 100 W.
        assertEquals(1350, ef.addManagedConsumption("evse", 1350));

        ef.commitEss(-Math.min(375, ef.getSurplus()));

        final var result = ef.solve();

        assertEquals(-375, result.getEss());
        assertEquals(-25, result.getGrid());
    }

    @Test
    public void testEvNotCharging() {
        final var ef = model();

        ef.commitEss(-ef.getSurplus());

        final var result = ef.solve();

        assertEquals(-1250, result.getEss());
        assertEquals(-500, result.getGrid());
    }
}
