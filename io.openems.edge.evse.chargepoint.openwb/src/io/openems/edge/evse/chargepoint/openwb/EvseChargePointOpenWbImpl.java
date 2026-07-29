package io.openems.edge.evse.chargepoint.openwb;

import static io.openems.common.types.OpenemsType.INTEGER;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverter.MULTIPLY;
import static io.openems.edge.common.channel.ChannelUtils.setValue;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.SINGLE_PHASE;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection.TO_SINGLE_PHASE;
import static io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection.TO_THREE_PHASE;
import static org.osgi.service.component.annotations.ConfigurationPolicy.REQUIRE;
import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.BridgeModbus;
import io.openems.edge.bridge.modbus.api.ElementToChannelConverter;
import io.openems.edge.bridge.modbus.api.ModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.SignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.SignedWordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.task.FC4ReadInputRegistersTask;
import io.openems.edge.bridge.modbus.api.task.FC6WriteRegisterTask;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.common.type.Phase.SingleOrThreePhase;
import io.openems.edge.common.type.TypeUtils;
import io.openems.edge.evse.api.chargepoint.EvseChargePoint;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointAbilities;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility;
import io.openems.edge.evse.api.common.ApplySetPoint;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.common.types.MeterType;
import io.openems.edge.meter.api.PhaseRotation;
import io.openems.edge.timedata.api.Timedata;
import io.openems.edge.timedata.api.TimedataProvider;

@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Evse.ChargePoint.OpenWb", //
		immediate = true, //
		configurationPolicy = REQUIRE)
@EventTopics({
		EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,
})
public class EvseChargePointOpenWbImpl extends AbstractOpenemsModbusComponent
		implements EvseChargePointOpenWb, ModbusComponent, OpenemsComponent, TimedataProvider,
		EvseChargePoint, EventHandler, ElectricityMeter {

	private final Logger log = LoggerFactory.getLogger(EvseChargePointOpenWbImpl.class);

	private Config config;

	private volatile SingleOrThreePhase activePhaseMode = THREE_PHASE;

	@Reference
	private ConfigurationAdmin cm;

	@Reference(policy = DYNAMIC, policyOption = GREEDY, cardinality = OPTIONAL)
	private volatile Timedata timedata;

	@Reference(//
			policy = STATIC, //
			policyOption = GREEDY, //
			cardinality = MANDATORY)
	protected void setModbus(BridgeModbus modbus) {
		super.setModbus(modbus);
	}

	public EvseChargePointOpenWbImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ModbusComponent.ChannelId.values(), //
				ElectricityMeter.ChannelId.values(), //
				EvseChargePoint.ChannelId.values(), //
				EvseChargePointOpenWb.ChannelId.values());

		ElectricityMeter.calculateSumCurrentFromPhases(this);
		ElectricityMeter.calculateSumActivePowerFromPhases(this);
		ElectricityMeter.calculateAverageVoltageFromPhases(this);
	}

	@Activate
	private void activate(ComponentContext context, Config config) throws OpenemsException {
		super.activate(//
				context, //
				config.id(), //
				config.alias(), //
				config.enabled(), //
				config.modbusUnitId(), //
				this.cm, //
				"Modbus", //
				config.modbus_id());

		this.applyConfig(config);
		this.applyHeartbeatConfig();
	}

	@Modified
	private void modified(ComponentContext context, Config config) throws OpenemsNamedException {
		if (super.modified(//
				context, //
				config.id(), //
				config.alias(), //
				config.enabled(), //
				config.modbusUnitId(), //
				this.cm, //
				"Modbus", //
				config.modbus_id())) {
			return;
		}

		this.applyConfig(config);
		this.applyHeartbeatConfig();
	}

	private void applyConfig(Config config) {
		if (config.minimumCurrent() < 1) {
			throw new IllegalArgumentException("minimumCurrent must be positive");
		}
		if (config.maximumCurrent() < config.minimumCurrent()) {
			throw new IllegalArgumentException("maximumCurrent must be greater than or equal to minimumCurrent");
		}

		this.config = config;
			this.activePhaseMode = config.wiring();
	}

	private void applyHeartbeatConfig() {
		if (this.config.readOnly()) {
			return;
		}

		try {
			this.setHeartbeat(this.config.enableHeartbeat() ? 1 : 0);
		} catch (OpenemsNamedException e) {
			this.logWarn(this.log, "Failed to configure openWB Modbus heartbeat: " + e.getMessage());
		}
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	protected ModbusProtocol defineModbusProtocol() {
		final var booleanConverter = new ElementToChannelConverter(value -> //
				TypeUtils.<Integer>getAsType(INTEGER, value) == 1);

		return new ModbusProtocol(this, //
				new FC4ReadInputRegistersTask(10100, Priority.HIGH, //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER,
								new SignedDoublewordElement(10100)), //
						m(ElectricityMeter.ChannelId.ACTIVE_CONSUMPTION_ENERGY,
								new SignedDoublewordElement(10102)), //

						m(ElectricityMeter.ChannelId.VOLTAGE_L1,
								new SignedWordElement(10104), MULTIPLY(10)), //
						m(ElectricityMeter.ChannelId.VOLTAGE_L2,
								new SignedWordElement(10105), MULTIPLY(10)), //
						m(ElectricityMeter.ChannelId.VOLTAGE_L3,
								new SignedWordElement(10106), MULTIPLY(10)), //

						m(ElectricityMeter.ChannelId.CURRENT_L1,
								new SignedWordElement(10107), MULTIPLY(10)), //
						m(ElectricityMeter.ChannelId.CURRENT_L2,
								new SignedWordElement(10108), MULTIPLY(10)), //
						m(ElectricityMeter.ChannelId.CURRENT_L3,
								new SignedWordElement(10109), MULTIPLY(10))),

				new FC4ReadInputRegistersTask(10114, Priority.HIGH, //
						m(EvseChargePointOpenWb.ChannelId.PLUGGED,
								new SignedWordElement(10114), booleanConverter), //
						m(EvseChargePointOpenWb.ChannelId.CHARGING,
								new SignedWordElement(10115), booleanConverter), //
						m(EvseChargePointOpenWb.ChannelId.CONFIGURED_CURRENT,
								new SignedWordElement(10116), MULTIPLY(1000))),

				new FC4ReadInputRegistersTask(10130, Priority.HIGH, //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER_L1,
								new SignedWordElement(10130)), //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER_L2,
								new SignedWordElement(10131)), //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER_L3,
								new SignedWordElement(10132))),
				new FC6WriteRegisterTask(10171, //
						m(EvseChargePointOpenWb.ChannelId.SET_CHARGING_CURRENT,
								new SignedWordElement(10171), MULTIPLY(10))), //

				/*
				 * Keep target before trigger in protocol order. This matches the proven
				 * EVCC/openWB sequence.
				 */
				new FC6WriteRegisterTask(10180, //
						m(EvseChargePointOpenWb.ChannelId.PHASE_TARGET,
								new SignedWordElement(10180))), //

				new FC6WriteRegisterTask(10181, //
						m(EvseChargePointOpenWb.ChannelId.PHASE_TRIGGER,
								new SignedWordElement(10181))), //

				new FC6WriteRegisterTask(10190, //
						m(EvseChargePointOpenWb.ChannelId.HEARTBEAT,
								new SignedWordElement(10190))) //
		);
	}

	@Override
	public void handleEvent(Event event) {
		if (!this.isEnabled()) {
			return;
		}

		switch (event.getTopic()) {
		case EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE -> {
			setValue(this, EvseChargePoint.ChannelId.IS_READY_FOR_CHARGING, this.isPlugged());
			this._setActiveConsumptionEnergy(0L);
		}
		}
	}

	private SingleOrThreePhase getActivePhaseMode() {
	/*
	 * Currents cannot reveal the physical phase-switch state while charging is
	 * stopped. Retain the last known or commanded state.
	 */
		if (this.isCharging()) {
			final int currentL2 = this.getCurrentL2().orElse(0);
			final int currentL3 = this.getCurrentL3().orElse(0);

			this.activePhaseMode = currentL2 > 500 || currentL3 > 500 //
					? THREE_PHASE //
					: SINGLE_PHASE;
	}

	return this.activePhaseMode;
}

	@Override
	public ChargePointAbilities getChargePointAbilities() {
		final var builder = ChargePointAbilities.create() //
				.setIsEvConnected(this.isPlugged()) //
				.setIsReadyForCharging(this.getIsReadyForCharging());

		if (this.config == null || this.config.readOnly()) {
			return builder.build();
		}

		final var activePhases = this.getActivePhaseMode();

		builder.setApplySetPoint(new ApplySetPoint.Ability.MilliAmpere(//
				activePhases, //
				this.config.minimumCurrent(), //
				this.config.maximumCurrent()));

		if (this.config.supportsPhaseSwitching() //
				&& this.config.wiring() == THREE_PHASE) {
			final var direction = activePhases == SINGLE_PHASE //
					? TO_THREE_PHASE //
					: TO_SINGLE_PHASE;

			builder.setPhaseSwitch(new ApplyPhaseSwitch(//
					direction, //
					new PhaseSwitchAbility.Manual()));
		}

		return builder.build();
	}

	@Override
	public void apply(ChargePointActions actions) {
		if (this.config.readOnly()) {
			return;
		}

		final var phaseSwitch = actions.phaseSwitch();

		try {
			if (phaseSwitch != null) {
				switch (phaseSwitch.direction()) {
				case TO_SINGLE_PHASE -> {
					this.setPhaseTarget(1);
					this.activePhaseMode = SINGLE_PHASE;
				}
				case TO_THREE_PHASE -> {
					this.setPhaseTarget(3);
					this.activePhaseMode = THREE_PHASE;
				}
				}
				this.triggerPhaseSwitch();
			}

			this.setChargingCurrent(actions.getApplySetPointInMilliAmpere().value());

		} catch (OpenemsNamedException e) {
			this.logWarn(this.log, "Failed to apply openWB charge-point actions: " + e.getMessage());
		}
	}

	@Override
	public boolean isReadOnly() {
		return this.config.readOnly();
	}

	@Override
	public MeterType getMeterType() {
		return MeterType.MANAGED_CONSUMPTION_METERED;
	}

	@Override
	public PhaseRotation getPhaseRotation() {
		return this.config.phaseRotation();
	}

	@Override
	public Timedata getTimedata() {
		return this.timedata;
	}

	@Override
	public String debugLog() {
		return new StringBuilder() //
				.append("L:").append(this.getActivePower().asString()) //
				.append("|Plug:").append(this.isPlugged()) //
				.append("|Charge:").append(this.isCharging()) //
				.append("|Phases:").append(this.getActivePhaseMode()) //
				.append("|SetCurrent:")
				.append(this.channel(EvseChargePointOpenWb.ChannelId.DEBUG_SET_CHARGING_CURRENT).value().asString()) //
				.append("|RW:").append(!this.config.readOnly()) //
				.toString();
	}
}
