package io.openems.edge.energy.api.simulation;

/**
 * Planned ESS charging strategy for one simulated period.
 *
 * <p>
 * Power values are expressed in watts and are non-negative.
 * This is advisory information, not an EnergyFlow constraint.
 *
 * A null limitChargePower represents an undefined charge limit.
 * Consumers must handle this explicitly.
 */
public record EssChargePlan(
        Strategy strategy,
        int maxChargePower,
        Integer limitChargePower) {

    public enum Strategy {
        BALANCING,
        DELAY_CHARGE,
        LIMIT_CHARGE,
        NATIVE
    }

    public EssChargePlan {
        java.util.Objects.requireNonNull(strategy);

        if (maxChargePower < 0) {
            throw new IllegalArgumentException(
                    "Negative maximum ESS charge power");
        }

        if (limitChargePower != null && limitChargePower < 0) {
            throw new IllegalArgumentException(
                    "Negative ESS charge power limit");
        }
    }
}
