package io.openems.edge.controller.evse.single.statemachine;

import io.openems.edge.common.statemachine.StateHandler;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint;

public class ChargingHandler extends StateHandler<EvseSingleState, Context> {

	@Override
	public EvseSingleState runAndGetNextState(Context context) {
		if (!context.actions.abilities().isReadyForCharging() || !context.actions.abilities().isEvConnected()) {
			return EvseSingleState.UNDEFINED;
		}

		final boolean allocatedStart =
				context.actions.abilities().requiresAllocatedPowerForStart();

		if (allocatedStart
				&& (context.reachedSessionLimit || context.mode == Mode.ZERO)) {
			context.applyAdjustedActions(a -> a.setApplyZeroSetPoint()
					.setPhaseSwitch(null)
					.setPhaseSwitchPowerBudgetInWatt(0));
			return context.reachedSessionLimit
					? EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT
					: EvseSingleState.CHARGE_DISABLED;
		}

		final var history = context.history;
		if (history.getAppearsToBeFullyCharged()) {
			// -> Charging finished by EV
			if (allocatedStart) {
				if (context.actions.phaseSwitch() == null) {
					if (context.actions.applySetPoint() == null
							|| context.actions.applySetPoint().value() <= 0) {
						context.applyAdjustedActions(a -> a.setApplyZeroSetPoint());
					} else {
						context.applyActions();
					}
					return EvseSingleState.FINISHED_EV_STOP;
				}
				// Let the phase-switch handling below process the reservation.
			} else {
				context.applyMinSetPointActions();
				return EvseSingleState.FINISHED_EV_STOP;
			}
		}

		if (context.reachedSessionLimit) {
			// Session Energy Limit was reached
			return EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT;
		}

		if (context.actions.phaseSwitch() != null) {
			// For direct phase switches with reserved transition power,
			// let the PhaseSwitchHandler apply the budget-dependent current.
			// The regular set-point is zero because allocation is reserved.
			if (!(context.actions.phaseSwitch().ability() instanceof ManualWithoutZeroSetPoint ability
					&& !ability.requiresActiveCharging()
					&& ability.requiresTransitionPower()
					&& context.mode != Mode.ZERO)) {
				context.applyActions();
			}

			return switch (context.actions.phaseSwitch().direction()) {
			case TO_SINGLE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE;
			case TO_THREE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE;
			};
		}

		if (context.actions.applySetPoint() != null && context.actions.applySetPoint().value() == 0) {
			if (context.mode == Mode.SURPLUS) {
				context.history.setLastChargeStateChangeTriggeredBySurplus(context.clock.instant());
			}
			return context.mode == Mode.ZERO ? EvseSingleState.CHARGE_DISABLED : EvseSingleState.CHARGE_PAUSED;
		}

		// Apply Actions directly
		context.applyActions();

		return EvseSingleState.CHARGING;
	}
}
