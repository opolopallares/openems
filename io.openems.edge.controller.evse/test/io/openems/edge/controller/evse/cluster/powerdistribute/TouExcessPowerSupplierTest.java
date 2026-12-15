package io.openems.edge.controller.evse.cluster.powerdistribute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import io.openems.edge.controller.evse.cluster.powerdistribute.TouExcessPowerSupplier.BatteryStrategy;
import io.openems.edge.controller.evse.cluster.powerdistribute.TouExcessPowerSupplier.Budget;

class TouExcessPowerSupplierTest {

    private static Budget calculate(
            BatteryStrategy strategy,
            Integer allowedChargePower,
            Integer limitChargePower,
            Integer soc) {

        return new TouExcessPowerSupplier(
                -1000, -5000, strategy,
                allowedChargePower, limitChargePower,
                soc, 95, 100)
                .calculateBudget(0);
    }

    @Test
    void testBalancing() {
        assertEquals(new Budget(6000, 5000, 1000, true),
                calculate(BatteryStrategy.BALANCING,
                        -5000, null, 80));
    }

    @Test
    void testReducedBatteryChargeCapability() {
        assertEquals(new Budget(6000, 2000, 4000, true),
                calculate(BatteryStrategy.BALANCING,
                        -2000, null, 80));
    }

    @Test
    void testBatteryCannotCharge() {
        assertEquals(new Budget(6000, 0, 6000, true),
                calculate(BatteryStrategy.BALANCING,
                        0, null, 80));
    }

    @Test
    void testDelayCharge() {
        assertEquals(new Budget(6000, 0, 6000, true),
                calculate(BatteryStrategy.DELAY_CHARGE,
                        -5000, null, 50));
    }

    @Test
    void testLimitCharge() {
        assertEquals(new Budget(6000, 1600, 4400, true),
                calculate(BatteryStrategy.LIMIT_CHARGE,
                        -5000, 1500, 50));
    }

    @Test
    void testLimitChargeCappedByAllowedPower() {
        assertEquals(new Budget(6000, 1000, 5000, true),
                calculate(BatteryStrategy.LIMIT_CHARGE,
                        -1000, 1500, 50));
    }

    @Test
    void testPrioritySocBoundary() {
        for (var strategy : new BatteryStrategy[] {
                BatteryStrategy.BALANCING,
                BatteryStrategy.LIMIT_CHARGE }) {

            var below = calculate(strategy, -5000, 1500, 94);
            assertTrue(below.batteryReservedPower() > 0);

            for (int soc : new int[] { 95, 96, 100 }) {
                assertEquals(new Budget(6000, 0, 6000, true),
                        calculate(strategy, -5000, 1500, soc));
            }
        }
    }

    @Test
    void testNativeStrategy() {
        assertEquals(new Budget(6000, 0, 6000, true),
                calculate(BatteryStrategy.NATIVE,
                        null, null, null));
    }

    @Test
    void testExistingEvChargePower() {
        var supplier = new TouExcessPowerSupplier(
                0, -1500, BatteryStrategy.LIMIT_CHARGE,
                -5000, 1400, 80, 95, 100);

        assertEquals(new Budget(6000, 1500, 4500, true),
                supplier.calculateBudget(4500));

        assertEquals(4500, supplier.getTotalExcessPower(4500));
    }

    @Test
    void testBatteryDischargeIsNotSurplus() {
        var supplier = new TouExcessPowerSupplier(
                0, 3000, BatteryStrategy.DELAY_CHARGE,
                -5000, null, 80, 95, 100);

        assertEquals(0, supplier.getTotalExcessPower(3000));
    }

    @Test
    void testInsufficientSurplus() {
        var supplier = new TouExcessPowerSupplier(
                0, -2000, BatteryStrategy.BALANCING,
                -5000, null, 80, 95, 100);

        assertEquals(new Budget(2000, 5000, 0, true),
                supplier.calculateBudget(0));
    }

    @Test
    void testGridImport() {
        var supplier = new TouExcessPowerSupplier(
                2000, 0, BatteryStrategy.DELAY_CHARGE,
                -5000, null, 80, 95, 100);

        assertEquals(0, supplier.getTotalExcessPower(0));
    }

    @Test
    void testMissingLimitChargePower() {
        var budget = calculate(BatteryStrategy.LIMIT_CHARGE,
                -5000, null, 80);

        assertFalse(budget.valid());
        assertEquals(0, budget.touExcessPower());
    }

    @Test
    void testMissingAllowedChargePower() {
        var budget = calculate(BatteryStrategy.BALANCING,
                null, null, 80);

        assertFalse(budget.valid());
        assertEquals(0, budget.touExcessPower());
    }

    @Test
    void testInvalidAllowedChargePower() {
        var budget = calculate(BatteryStrategy.BALANCING,
                5000, null, 80);

        assertFalse(budget.valid());
        assertEquals(0, budget.touExcessPower());
    }

    @Test
    void testMissingSoc() {
        var budget = calculate(BatteryStrategy.BALANCING,
                -5000, null, null);

        assertFalse(budget.valid());
        assertEquals(0, budget.touExcessPower());
    }

    @Test
    void testMissingMeasurements() {
        for (var supplier : new TouExcessPowerSupplier[] {
                new TouExcessPowerSupplier(
                        null, -5000, BatteryStrategy.BALANCING,
                        -5000, null, 80, 95, 100),
                new TouExcessPowerSupplier(
                        -1000, null, BatteryStrategy.BALANCING,
                        -5000, null, 80, 95, 100) }) {

            var budget = supplier.calculateBudget(0);
            assertFalse(budget.valid());
            assertEquals(0, budget.touExcessPower());
        }
    }

    @Test
    void testMissingStrategy() {
        var budget = calculate(null, -5000, null, 80);

        assertFalse(budget.valid());
        assertEquals(0, budget.touExcessPower());
    }

    @Test
    void testOverflowProtection() {
        var supplier = new TouExcessPowerSupplier(
                Integer.MIN_VALUE, Integer.MIN_VALUE,
                BatteryStrategy.LIMIT_CHARGE,
                -5000, Integer.MAX_VALUE, 80, 95, 100);

        var budget = supplier.calculateBudget(Integer.MAX_VALUE);

        assertTrue(budget.valid());
        assertEquals(5000, budget.batteryReservedPower());
        assertEquals(Integer.MAX_VALUE, budget.touExcessPower());
    }
}
