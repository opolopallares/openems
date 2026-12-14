package io.openems.edge.controller.evse.single.statemachine;

import io.openems.edge.common.statemachine.StateHandler;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;

public class NotReadyHandler extends StateHandler<EvseSingleState, Context> {

	@Override
	public EvseSingleState runAndGetNextState(Context context) {
		if (!context.actions.abilities().isEvConnected()) {
			return EvseSingleState.EV_NOT_CONNECTED;
		}

		if (context.actions.abilities().isReadyForCharging()) {
			return EvseSingleState.UNDEFINED;
		}

		if (context.actions.abilities().requiresAllocatedPowerForStart()) {
			if (context.mode == Mode.ZERO
					|| context.reachedSessionLimit
					|| context.actions.applySetPoint() == null
					|| context.actions.applySetPoint().value() <= 0) {
				context.applyAdjustedActions(a -> a
						.setCorrectApplySetPointByWatt(0)
						.setPhaseSwitch(null)
						.setPhaseSwitchPowerBudgetInWatt(0));
			} else {
				context.applyAdjustedActions(a -> a
						.setPhaseSwitch(null)
						.setPhaseSwitchPowerBudgetInWatt(0));
			}
		} else {
			context.applyMinSetPointActions();
		}
		return EvseSingleState.NOT_READY;
	}
}
