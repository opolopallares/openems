package io.openems.edge.controller.evse.single.statemachine;

import io.openems.common.exceptions.OpenemsError;
import io.openems.edge.common.statemachine.StateHandler;
import io.openems.edge.controller.evse.single.ChargeSession;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint;

public class ChargeDisabledHandler extends StateHandler<EvseSingleState, Context> {

	@Override
	protected void onEntry(Context context) throws OpenemsError.OpenemsNamedException {
		super.onEntry(context);
		context.chargeSessionManager.getCurrentSession()
				.addEvent(new ChargeSession.ChargeSessionEvent.ChargePause(context.clock.instant()));
	}

	@Override
	public EvseSingleState runAndGetNextState(Context context) {
		if (!context.actions.abilities().isReadyForCharging() || !context.actions.abilities().isEvConnected()) {
			return EvseSingleState.UNDEFINED;
		}

		if (context.actions.abilities().requiresAllocatedPowerForStart()) {
			if (context.mode == Mode.ZERO || context.reachedSessionLimit) {
				context.applyAdjustedActions(a -> a
						.setCorrectApplySetPointByWatt(0)
						.setPhaseSwitch(null)
						.setPhaseSwitchPowerBudgetInWatt(0));
				return context.reachedSessionLimit
						? EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT
						: EvseSingleState.CHARGE_DISABLED;
			}

			if (context.actions.phaseSwitch() != null
					&& context.actions.phaseSwitch().ability()
							instanceof ManualWithoutZeroSetPoint ability
					&& ability.requiresTransitionPower()
					&& !ability.requiresActiveCharging()) {
				if (context.mode == Mode.SURPLUS) {
					context.history.setLastChargeStateChangeTriggeredBySurplus(
							context.clock.instant());
				}
				return switch (context.actions.phaseSwitch().direction()) {
				case TO_SINGLE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE;
				case TO_THREE_PHASE -> EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE;
				};
			}
		}

		if (context.actions.applySetPoint() != null && context.actions.applySetPoint().value() != 0) {
			return EvseSingleState.CHARGE_RESUMING;
		}

		if (context.mode != Mode.ZERO) {
			return EvseSingleState.CHARGE_PAUSED;
		}

		context.applyAdjustedActions(a -> a.setCorrectApplySetPointByWatt(0).setPhaseSwitch(null));
		return EvseSingleState.CHARGE_DISABLED;
	}
}
