package io.openems.edge.evse.chargepoint.openwb;

import static io.openems.common.channel.AccessMode.READ_WRITE;
import static io.openems.common.channel.AccessMode.WRITE_ONLY;
import static io.openems.common.channel.Unit.MILLIAMPERE;
import static io.openems.common.types.OpenemsType.BOOLEAN;
import static io.openems.common.types.OpenemsType.INTEGER;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.edge.common.channel.BooleanReadChannel;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.channel.IntegerReadChannel;
import io.openems.edge.common.channel.IntegerWriteChannel;
import io.openems.edge.common.component.OpenemsComponent;

public interface EvseChargePointOpenWb extends OpenemsComponent {

	public enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		PLUGGED(Doc.of(BOOLEAN) //
				.text("Vehicle is plugged")),

		CHARGING(Doc.of(BOOLEAN) //
				.text("Charging is active")),

		CONFIGURED_CURRENT(Doc.of(INTEGER) //
				.unit(MILLIAMPERE) //
				.text("Current configured by openWB")),

		DEBUG_SET_CHARGING_CURRENT(Doc.of(INTEGER) //
				.unit(MILLIAMPERE)),

		SET_CHARGING_CURRENT(Doc.of(INTEGER) //
				.unit(MILLIAMPERE) //
				.accessMode(WRITE_ONLY) //
				.onChannelSetNextWriteMirrorToDebugChannel(DEBUG_SET_CHARGING_CURRENT)),

		DEBUG_PHASE_TARGET(Doc.of(INTEGER)),

		PHASE_TARGET(Doc.of(INTEGER) //
				.accessMode(WRITE_ONLY) //
				.onChannelSetNextWriteMirrorToDebugChannel(DEBUG_PHASE_TARGET)),

		PHASE_TRIGGER(Doc.of(INTEGER) //
				.accessMode(WRITE_ONLY)),

		HEARTBEAT(Doc.of(INTEGER) //
				.accessMode(READ_WRITE) //
				.text("openWB Modbus heartbeat enable")) //
		;

		private final Doc doc;

		private ChannelId(Doc doc) {
			this.doc = doc;
		}

		@Override
		public Doc doc() {
			return this.doc;
		}
	}

	public default BooleanReadChannel getPluggedChannel() {
		return this.channel(ChannelId.PLUGGED);
	}

	public default boolean isPlugged() {
		return this.getPluggedChannel().value().orElse(false);
	}

	public default BooleanReadChannel getChargingChannel() {
		return this.channel(ChannelId.CHARGING);
	}

	public default boolean isCharging() {
		return this.getChargingChannel().value().orElse(false);
	}

	public default IntegerReadChannel getConfiguredCurrentChannel() {
		return this.channel(ChannelId.CONFIGURED_CURRENT);
	}

	public default IntegerWriteChannel getSetChargingCurrentChannel() {
		return this.channel(ChannelId.SET_CHARGING_CURRENT);
	}

	public default void setChargingCurrent(int milliAmpere) throws OpenemsNamedException {
		this.getSetChargingCurrentChannel().setNextWriteValue(milliAmpere);
	}

	public default IntegerWriteChannel getPhaseTargetChannel() {
		return this.channel(ChannelId.PHASE_TARGET);
	}

	public default void setPhaseTarget(int phases) throws OpenemsNamedException {
		this.getPhaseTargetChannel().setNextWriteValue(phases);
	}

	public default IntegerWriteChannel getPhaseTriggerChannel() {
		return this.channel(ChannelId.PHASE_TRIGGER);
	}

	public default void triggerPhaseSwitch() throws OpenemsNamedException {
		this.getPhaseTriggerChannel().setNextWriteValue(1);
	}

	public default IntegerWriteChannel getHeartbeatChannel() {
		return this.channel(ChannelId.HEARTBEAT);
	}

	public default void setHeartbeat(int value) throws OpenemsNamedException {
		this.getHeartbeatChannel().setNextWriteValue(value);
	}
}
