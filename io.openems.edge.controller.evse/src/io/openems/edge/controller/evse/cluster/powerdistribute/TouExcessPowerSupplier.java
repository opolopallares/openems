package io.openems.edge.controller.evse.cluster.powerdistribute;

import io.openems.edge.controller.evse.cluster.powerdistribute.EvsePowerDistributionManager.ExcessPowerSupplier;

/**
 * Calculates the real-time EVSE surplus budget while respecting the
 * scheduled ESS charging strategy.
 */
public final class TouExcessPowerSupplier implements ExcessPowerSupplier {

    public enum BatteryStrategy {
        BALANCING,
        DELAY_CHARGE,
        LIMIT_CHARGE,
        NATIVE
    }

    public record Budget(
            int nativeExcessPower,
            int batteryReservedPower,
            int touExcessPower,
            boolean valid) {
    }

    private final Integer gridActivePower;
    private final Integer essDischargePower;
    private final BatteryStrategy strategy;
    private final Integer allowedChargePower;
    private final Integer limitChargePower;
    private final Integer batterySoc;
    private final int batteryPrioritySoc;
    private final int limitChargeHeadroom;

    public TouExcessPowerSupplier(
            Integer gridActivePower,
            Integer essDischargePower,
            BatteryStrategy strategy,
            Integer allowedChargePower,
            Integer limitChargePower,
            Integer batterySoc,
            int batteryPrioritySoc,
            int limitChargeHeadroom) {

        this.gridActivePower = gridActivePower;
        this.essDischargePower = essDischargePower;
        this.strategy = strategy;
        this.allowedChargePower = allowedChargePower;
        this.limitChargePower = limitChargePower;
        this.batterySoc = batterySoc;
        this.batteryPrioritySoc = batteryPrioritySoc;
        this.limitChargeHeadroom = limitChargeHeadroom;
    }

    @Override
    public int getTotalExcessPower(int totalEvseChargePower) {
        return this.calculateBudget(totalEvseChargePower)
                .touExcessPower();
    }

    public Budget calculateBudget(int totalEvseChargePower) {
        if (this.gridActivePower == null
                || this.essDischargePower == null) {
            return new Budget(0, 0, 0, false);
        }

        final long rawExcessPower = (long) totalEvseChargePower
                - this.gridActivePower
                - this.essDischargePower;

        final int nativeExcessPower = nonNegativeInt(rawExcessPower);

        if (this.strategy == null) {
            return new Budget(nativeExcessPower, 0, 0, false);
        }

        if (this.strategy == BatteryStrategy.NATIVE) {
            return new Budget(nativeExcessPower, 0,
                    nativeExcessPower, true);
        }

        if (this.batteryPrioritySoc < 0
                || this.batteryPrioritySoc > 100
                || this.limitChargeHeadroom < 0) {
            return new Budget(nativeExcessPower, 0, 0, false);
        }

        if (this.strategy == BatteryStrategy.DELAY_CHARGE) {
            return new Budget(nativeExcessPower, 0,
                    nativeExcessPower, true);
        }

        if (this.batterySoc == null
                || this.batterySoc < 0
                || this.batterySoc > 100) {
            return new Budget(nativeExcessPower, 0, 0, false);
        }

        if (this.batterySoc >= this.batteryPrioritySoc) {
            return new Budget(nativeExcessPower, 0,
                    nativeExcessPower, true);
        }

        if (this.allowedChargePower == null
                || this.allowedChargePower > 0) {
            return new Budget(nativeExcessPower, 0, 0, false);
        }

        final int maxBatteryChargePower =
                nonNegativeInt(-(long) this.allowedChargePower);

        final int batteryReservedPower;

        switch (this.strategy) {
        case BALANCING:
            batteryReservedPower = maxBatteryChargePower;
            break;

        case LIMIT_CHARGE:
            if (this.limitChargePower == null
                    || this.limitChargePower < 0) {
                return new Budget(nativeExcessPower, 0, 0, false);
            }

            batteryReservedPower = (int) Math.min(
                    maxBatteryChargePower,
                    (long) this.limitChargePower
                            + this.limitChargeHeadroom);
            break;

        default:
            return new Budget(nativeExcessPower, 0, 0, false);
        }

        return new Budget(
                nativeExcessPower,
                batteryReservedPower,
                nonNegativeInt(rawExcessPower - batteryReservedPower),
                true);
    }

    private static int nonNegativeInt(long value) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }
}
