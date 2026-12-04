package io.openems.edge.controller.ess.timeofusetariff;

import io.openems.common.channel.PersistencePriority;
import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.Channel;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.channel.value.Value;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.energy.api.EnergySchedulable;
import io.openems.edge.ess.controller.api.EssController;
import io.openems.edge.ess.controller.api.EssController.EmptyOptimizationContext;
import io.openems.edge.ess.controller.api.EssControllerEnergyScheduleHandler.EmptyScheduleContext;
import io.openems.edge.ess.controller.api.EssRunControl;

public interface TimeOfUseTariffController extends Controller, EnergySchedulable, EssRunControl, OpenemsComponent,
		EssController.WithSetPoint<EmptyOptimizationContext, EmptyScheduleContext> {

	public enum ChannelId implements io.openems.edge.common.channel.ChannelId {
		/**
		 * Current state of the Time of use tariff controller.
		 */
		STATE_MACHINE(Doc.of(StateMachine.values())//
				.persistencePriority(PersistencePriority.HIGH)//
				.text("Current state of the Controller")),

SCHEDULED_STATE(Doc.of(StateMachine.values())//
                .persistencePriority(PersistencePriority.HIGH)//
                .text("Scheduled state of the Controller before runtime post-processing")),

        LIMIT_CHARGE_POWER(Doc.of(OpenemsType.INTEGER)//
                .unit(Unit.WATT)//
                .persistencePriority(PersistencePriority.HIGH)//
                .text("Maximum ESS charge power calculated for scheduled LIMIT_CHARGE")),

        QUARTERLY_PRICES(Doc.of(OpenemsType.DOUBLE)//
                .unit(Unit.MONEY_PER_MEGAWATT_HOUR)//
				.text("Price for buying electricity from the grid in the current quarter-hour")//
				.persistencePriority(PersistencePriority.HIGH)), //

		/**
		 * Aggregated seconds when storage is being force charged from the grid.
		 */
		CHARGED_TIME(Doc.of(OpenemsType.LONG)//
				.unit(Unit.CUMULATED_SECONDS)//
				.persistencePriority(PersistencePriority.HIGH)), //

		/**
		 * Aggregated seconds when storage is blocked for discharge.
		 */
		DELAYED_TIME(Doc.of(OpenemsType.LONG)//
				.unit(Unit.CUMULATED_SECONDS)//
				.persistencePriority(PersistencePriority.HIGH)); //

		private final Doc doc;

		private ChannelId(Doc doc) {
			this.doc = doc;
		}

		@Override
		public Doc doc() {
			return this.doc;
		}
	}

	/**
	 * Gets the Channel for {@link ChannelId#QUARTERLY_PRICES}.
	 *
	 * @return the Channel
	 */
	public default Channel<Double> getQuarterlyPricesChannel() {
		return this.channel(ChannelId.QUARTERLY_PRICES);
	}

	/**
	 * Internal method to set the 'nextValue' on {@link ChannelId#QUARTERLY_PRICES}
	 * Channel.
	 *
	 * @param value the next value
	 */
	public default void _setQuarterlyPrices(Double value) {
		this.getQuarterlyPricesChannel().setNextValue(value);
	}

	/**
	 * Gets the Channel for {@link ChannelId#STATE_MACHINE}.
	 *
	 * @return the Channel
	 */
	public default Channel<StateMachine> getStateMachineChannel() {
		return this.channel(ChannelId.STATE_MACHINE);
	}

	/**
	 * Gets the {@link ChannelId#STATE_MACHINE}.
	 *
	 * @return the Channel {@link Value}
	 */
	public default StateMachine getStateMachine() {
		return this.getStateMachineChannel().value().asEnum();
	}

	/**
	 * Internal method to set the 'nextValue' on {@link ChannelId#STATE_MACHINE}
	 * Channel.
	 *
	 * @param value the next value
	 */
	public default void _setStateMachine(StateMachine value) {
		this.getStateMachineChannel().setNextValue(value);
	}

	/**
 * Gets the scheduled state before runtime post-processing.
 *
 * @return the scheduled {@link StateMachine}
 */
	public default StateMachine getScheduledState() {
		return this.getScheduledStateChannel().value().asEnum();
	}

	public default Channel<StateMachine> getScheduledStateChannel() {
		return this.channel(ChannelId.SCHEDULED_STATE);
	}

	public default void _setScheduledState(StateMachine value) {
		this.getScheduledStateChannel().setNextValue(value);
	}


	/**
	 * Gets the Channel for {@link ChannelId#LIMIT_CHARGE_POWER}.
	 *
	 * @return the Channel
	 */
	public default Channel<Integer> getLimitChargePowerChannel() {
		return this.channel(ChannelId.LIMIT_CHARGE_POWER);
	}

	/**
	 * Gets the calculated limit charge power.
	 *
	 * @return the Channel {@link Value}; positive power in W, zero for
	 *         DELAY_CHARGE, undefined for other scheduled states
	 */
	public default Value<Integer> getLimitChargePower() {
		return this.getLimitChargePowerChannel().value();
	}

	/**
	 * Internal method to set the 'nextValue' on
	 * {@link ChannelId#LIMIT_CHARGE_POWER}.
	 *
	 * @param value calculated limit charge power in W
	 */
	public default void _setLimitChargePower(Integer value) {
		this.getLimitChargePowerChannel().setNextValue(value);
	}
}
