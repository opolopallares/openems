package io.openems.edge.batteryinverter.sofar.hyd;

import static io.openems.edge.bridge.modbus.api.ElementToChannelConverter.SCALE_FACTOR_1_AND_INVERT_IF_TRUE;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverter.SCALE_FACTOR_2;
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
import io.openems.edge.bridge.modbus.api.element.SignedWordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.WordOrder;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.meter.api.ElectricityMeter;

/**
 * Netz-Zaehler (Grid-Meter) auf Basis des Sofar-PCC-Registers.
 *
 * Liest 0x0488 "Total PCC active power" und meldet es als ElectricityMeter
 * vom Typ GRID. Erst dadurch kann OpenEMS den Hausverbrauch berechnen:
 *
 *   Consumption = Production + GridBuy + EssDischarge
 *
 * === NEU: Energiezaehler fuer evcc-Kompatibilitaet ===
 * evccs "openems"-Meter-Template ruft fuer usage=grid sowohl
 * _sum/GridActivePower (Leistung) als auch _sum/GridBuyActiveEnergy
 * (kumulierte Bezugsenergie) ab. Ohne einen gemappten Energiezaehler blieb
 * GridBuyActiveEnergy dauerhaft "null", was den evcc-Verbindungstest mit
 * "Request failed with status code 502" scheitern liess. Die Registers
 * 0x068E (Bezug total) und 0x0692 (Verkauf total) waren in der eigenen
 * Nature (SofarHydBatteryInverter) bereits vorhanden - hier zusaetzlich auf
 * die Standard-Channels ACTIVE_CONSUMPTION_ENERGY / ACTIVE_PRODUCTION_ENERGY
 * gemappt, damit _sum sie korrekt aggregiert und per REST ausliefert.
 *
 * === VORZEICHEN (Leistung) ===
 * Sofar PCC:  Einspeisung = positiv, Netzbezug = negativ
 * OpenEMS Grid-Meter: Netzbezug = positiv, Einspeisung = negativ
 * => invertieren (Default in der Config: invert = true)
 *
 * Der Zaehler nutzt DIESELBE Modbus-Bridge wie die Ess-Komponente. Die Bridge
 * serialisiert alle Anfragen, es gibt also keinen Konflikt auf dem RS485-Bus.
 */
@Designate(ocd = GridMeterConfig.class, factory = true)
@Component(//
		name = "Meter.Sofar.HYD.Grid", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class SofarHydGridMeterImpl extends AbstractOpenemsModbusComponent
		implements ElectricityMeter, ModbusComponent, OpenemsComponent {

	/** Total PCC active power, int16, Einheit 10 W (0.01 kW). */
	private static final int REG_ACTIVE_POWER_PCC = 0x0488;

	/** Energy Purchase Total (Netzbezug kumuliert), uint32, Einheit 0.1 kWh. */
	private static final int REG_ENERGY_PURCHASE_TOTAL = 0x068E;

	/** Energy Selling Total (Netzverkauf/Einspeisung kumuliert), uint32, Einheit 0.1 kWh. */
	private static final int REG_ENERGY_SELLING_TOTAL = 0x0692;

	private GridMeterConfig config;

	@Reference
	private ConfigurationAdmin cm;

	@Override
	@Reference(policy = STATIC, policyOption = GREEDY, cardinality = MANDATORY)
	protected void setModbus(BridgeModbus modbus) {
		super.setModbus(modbus);
	}

	public SofarHydGridMeterImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ModbusComponent.ChannelId.values(), //
				ElectricityMeter.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, GridMeterConfig config) throws OpenemsException {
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
				new FC3ReadRegistersTask(REG_ACTIVE_POWER_PCC, Priority.HIGH, //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER, //
								new SignedWordElement(REG_ACTIVE_POWER_PCC), //
								SCALE_FACTOR_1_AND_INVERT_IF_TRUE(this.config.invert())) //
				), //
				// NEU: Energiezaehler fuer evcc-Kompatibilitaet (siehe Klassenkommentar).
				// 0.1 kWh -> Wh ist *100 = SCALE_FACTOR_2.
				new FC3ReadRegistersTask(REG_ENERGY_PURCHASE_TOTAL, Priority.LOW, //
						m(ElectricityMeter.ChannelId.ACTIVE_CONSUMPTION_ENERGY, //
								new UnsignedDoublewordElement(REG_ENERGY_PURCHASE_TOTAL).wordOrder(WordOrder.MSWLSW), //
								SCALE_FACTOR_2) //
				), //
				new FC3ReadRegistersTask(REG_ENERGY_SELLING_TOTAL, Priority.LOW, //
						m(ElectricityMeter.ChannelId.ACTIVE_PRODUCTION_ENERGY, //
								new UnsignedDoublewordElement(REG_ENERGY_SELLING_TOTAL).wordOrder(WordOrder.MSWLSW), //
								SCALE_FACTOR_2) //
				));
	}

	@Override
	public String debugLog() {
		return "Grid:" + this.getActivePower().asString();
	}
}
