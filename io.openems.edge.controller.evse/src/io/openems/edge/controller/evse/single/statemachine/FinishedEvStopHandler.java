package io.openems.edge.controller.evse.single.statemachine;

import static io.openems.edge.controller.evse.single.Types.History.allActivePowersAreZero;
import static io.openems.edge.controller.evse.single.Utils.CHARGE_THRESHOLD_IN_WATT;

import io.openems.edge.common.statemachine.StateHandler;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;

public class FinishedEvStopHandler extends StateHandler<EvseSingleState, Context> {

	@Override
	public EvseSingleState runAndGetNextState(Context context) {
		if (context.actions.abilities().requiresAllocatedPowerForStart()) {
			if (!context.actions.abilities().isEvConnected()
					|| !context.actions.abilities().isReadyForCharging()) {
				return EvseSingleState.UNDEFINED;
			}

			if (context.reachedSessionLimit || context.mode == Mode.ZERO) {
				context.applyAdjustedActions(a -> a.setApplyZeroSetPoint()
						.setPhaseSwitch(null)
						.setPhaseSwitchPowerBudgetInWatt(0));
				return context.reachedSessionLimit
						? EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT
						: EvseSingleState.CHARGE_DISABLED;
			}

			if (context.actions.phaseSwitch() != null) {
				return switch (context.actions.phaseSwitch().direction()) {
				case TO_SINGLE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE;
				case TO_THREE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE;
				};
			}

			if (context.actions.applySetPoint() == null
					|| context.actions.applySetPoint().value() <= 0) {
				context.applyAdjustedActions(a -> a.setApplyZeroSetPoint());
				return EvseSingleState.CHARGE_PAUSED;
			}

			// The cluster has allocated power for resuming charging.
			context.applyActions();

			final var activePower = context.chargePoint.getActivePower();
			if (activePower.isDefined()
					&& activePower.get() > CHARGE_THRESHOLD_IN_WATT) {
				return EvseSingleState.CHARGING;
			}

			return EvseSingleState.FINISHED_EV_STOP;
		}

		// Legacy charge points: allow charge with minimum power
		context.applyMinSetPointActions();

		final var history = context.history;
		if (!allActivePowersAreZero(history.streamAll())) { // Non-Zero Active Powers were measured
			// -> EV is again charging
			return EvseSingleState.CHARGING;
		}

		return EvseSingleState.FINISHED_EV_STOP;
	}
}
