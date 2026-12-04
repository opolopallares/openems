package io.openems.edge.batteryinverter.sofar.hyd;

import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_2;
import static org.osgi.service.component.annotations.ReferenceCardinality.MANDATORY;
import static org.osgi.service.component.annotations.ReferencePolicy.STATIC;
import static org.osgi.service.component.annotations.ReferencePolicyOption.GREEDY;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.exceptions.OpenemsException;
import io.openems.common.types.MeterType;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.BridgeModbus;
import io.openems.edge.bridge.modbus.api.ModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.element.WordOrder;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.meter.api.ElectricityMeter;

/**
 * PV-Erzeugungszaehler auf Basis der Sofar-PV-Gesamtleistung.
 *
 * Liest 0x05C4 "PV total power" und meldet es als ElectricityMeter vom Typ
 * PRODUCTION. Zusammen mit dem Grid-Meter kann OpenEMS damit den Hausverbrauch
 * korrekt berechnen:
 *
 *   Consumption = Production + GridBuy + EssDischarge
 *
 * Vorzeichen: PV-Erzeugung ist immer positiv, keine Invertierung noetig.
 *
 * Hinweis: Gemeldet wird die DC-seitige PV-Leistung. Die Bilanz ist dadurch um
 * die Wandlerverluste leicht ungenau - fuer die Dashboard-Darstellung
 * unerheblich.
 */
@Designate(ocd = PvMeterConfig.class, factory = true)
@Component(//
		name = "Meter.Sofar.HYD.PV", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class SofarHydPvMeterImpl extends AbstractOpenemsModbusComponent
		implements ElectricityMeter, ModbusComponent, OpenemsComponent {

	/** PV total power, uint16, Einheit 100 W (0.1 kW). */
	private static final int REG_PV_POWER_TOTAL = 0x05C4;

	/** PV generation total, uint32, Einheit 0.1 kWh. */
	private static final int REG_PV_GENERATION_TOTAL = 0x0686;

	private PvMeterConfig config;

	@Reference
	private ConfigurationAdmin cm;

	@Override
	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY)
	protected void setModbus(BridgeModbus modbus) {
		super.setModbus(modbus);
	}

	public SofarHydPvMeterImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ModbusComponent.ChannelId.values(), //
				ElectricityMeter.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, PvMeterConfig config) throws OpenemsException {
		this.config = config;
		super.activate(context, config.id(), config.alias(), config.enabled(), config.modbusUnitId(), this.cm, //
				"Modbus", config.modbus_id());
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public MeterType getMeterType() {
		return this.config.type();
	}

	@Override
	protected ModbusProtocol defineModbusProtocol() {
		return new ModbusProtocol(this, //
				new FC3ReadRegistersTask(REG_PV_POWER_TOTAL, Priority.HIGH, //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER, //
								new UnsignedWordElement(REG_PV_POWER_TOTAL), SCALE_FACTOR_2) //
				), //
				// Erzeugungszaehler fuer die Historie (0.1 kWh -> Wh = x100)
				new FC3ReadRegistersTask(REG_PV_GENERATION_TOTAL, Priority.LOW, //
						m(ElectricityMeter.ChannelId.ACTIVE_PRODUCTION_ENERGY, //
								new UnsignedDoublewordElement(REG_PV_GENERATION_TOTAL).wordOrder(WordOrder.MSWLSW), //
								SCALE_FACTOR_2) //
				));
	}

	@Override
	public String debugLog() {
		return "PV:" + this.getActivePower().asString();
	}
}
