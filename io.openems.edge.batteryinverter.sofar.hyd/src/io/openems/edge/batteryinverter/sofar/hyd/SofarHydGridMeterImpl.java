package io.openems.edge.batteryinverter.sofar.hyd;

import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_1;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_1_AND_INVERT_IF_TRUE;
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
import io.openems.edge.bridge.modbus.api.element.DummyRegisterElement;
import io.openems.edge.bridge.modbus.api.element.SignedWordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.element.WordOrder;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.meter.api.ElectricityMeter;

/**
 * Netz-Zaehler (Grid-Meter) auf Basis des Sofar-PCC-Registers.
 *
 * === NEU: Phasenstroeme (0x0492/0x049D/0x04A8) ===
 * Verifiziert aus 5 unabhaengigen Quellen (drei evcc-eigene GitHub-
 * Discussions/Issues zum Sofar-Template, PV-Forum, jeweils uebereinstimmend):
 *   R phase PCC current: 0x0492, uint16, scale 0.01 A
 *   S phase PCC current: 0x049D, uint16, scale 0.01 A
 *   T phase PCC current: 0x04A8, uint16, scale 0.01 A
 * Zweck: evcc kann damit Phasenungleichgewicht am Netzanschluss beim
 * PV-Ueberschuss-Laden beruecksichtigen. Praktischer Nutzen fuer die eigene
 * Batteriesteuerung ist gering (Sofar arbeitet symmetrisch), aber die Werte
 * schaden nicht und sind evcc-seitig ohnehin vorgesehen.
 *
 * !!! VERIFY vor dem ersten Test !!!
 * - Channel-Namen CURRENT_L1/L2/L3 in ElectricityMeter.ChannelId pruefen:
 *     grep -n "CURRENT_L1\|CURRENT_L2\|CURRENT_L3" \
 *       /home/opolo/openems/io.openems.edge.meter.api/src/io/openems/edge/meter/api/ElectricityMeter.java
 * - Erwartete Einheit dieser Channels (vermutlich mA, wie bei den meisten
 *   OpenEMS-Metern) - falls A statt mA erwartet wird, muss der Converter
 *   angepasst werden (SCALE_FACTOR_1 => *10, passt fuer 0.01A-Rohwert -> mA;
 *   falls Channel jedoch direkt in A vorliegt, DIRECT_1_TO_1 verwenden und
 *   die 0.01-Skalierung stattdessen separat beruecksichtigen).
 * - Nach dem Deployen per curl gegen einen bekannten Lastwert plausibilisieren
 *   (z.B. 1000 W bei ~230 V => ca. 4.3 A je Phase bei symmetrischer Last).
 *
 * === VORZEICHEN (Leistung) ===
 * Sofar PCC:  Einspeisung = positiv, Netzbezug = negativ
 * OpenEMS Grid-Meter: Netzbezug = positiv, Einspeisung = negativ
 * => invertieren (Default in der Config: invert = true)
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
	/** Grid frequency, uint16, Einheit 0.01 Hz. */
	private static final int REG_GRID_FREQUENCY = 0x0484;

	private static final int REG_ACTIVE_POWER_PCC = 0x0488;

	/** Energy Purchase Total (Netzbezug kumuliert), uint32, Einheit 0.1 kWh. */
	private static final int REG_ENERGY_PURCHASE_TOTAL = 0x068E;

	/** Energy Selling Total (Netzverkauf/Einspeisung kumuliert), uint32, Einheit 0.1 kWh. */
	private static final int REG_ENERGY_SELLING_TOTAL = 0x0692;

	/** R/S/T phase PCC current, uint16, Einheit 0.01 A. Verifiziert aus 5 Quellen. */
	private static final int REG_CURRENT_PHASE_R = 0x0492;
	private static final int REG_CURRENT_PHASE_S = 0x049D;
	private static final int REG_CURRENT_PHASE_T = 0x04A8;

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
				new FC3ReadRegistersTask(REG_GRID_FREQUENCY, Priority.HIGH, //
						m(ElectricityMeter.ChannelId.FREQUENCY, //
								new UnsignedWordElement(REG_GRID_FREQUENCY), SCALE_FACTOR_1), //
						new DummyRegisterElement(0x0485, 0x0487), //
						m(ElectricityMeter.ChannelId.ACTIVE_POWER, //
								new SignedWordElement(REG_ACTIVE_POWER_PCC), //
								SCALE_FACTOR_1_AND_INVERT_IF_TRUE(this.config.invert())) //
				), //

				// Energiezaehler fuer evcc-Kompatibilitaet (0.1 kWh -> Wh = x100).
				new FC3ReadRegistersTask(REG_ENERGY_PURCHASE_TOTAL, Priority.LOW, //
						m(ElectricityMeter.ChannelId.ACTIVE_CONSUMPTION_ENERGY, //
								new UnsignedDoublewordElement(REG_ENERGY_PURCHASE_TOTAL).wordOrder(WordOrder.MSWLSW), //
								SCALE_FACTOR_2) //
				), //
				new FC3ReadRegistersTask(REG_ENERGY_SELLING_TOTAL, Priority.LOW, //
						m(ElectricityMeter.ChannelId.ACTIVE_PRODUCTION_ENERGY, //
								new UnsignedDoublewordElement(REG_ENERGY_SELLING_TOTAL).wordOrder(WordOrder.MSWLSW), //
								SCALE_FACTOR_2) //
				), //
				// NEU: Phasenstroeme. Rohwert 0.01A -> mA ist *10 (SCALE_FACTOR_1).
				// VERIFY: siehe Klassenkommentar - Channel-Namen und Ziel-Einheit pruefen!
				new FC3ReadRegistersTask(REG_CURRENT_PHASE_R, Priority.LOW, //
						m(ElectricityMeter.ChannelId.CURRENT_L1, //
								new UnsignedWordElement(REG_CURRENT_PHASE_R), SCALE_FACTOR_1) //
				), //
				new FC3ReadRegistersTask(REG_CURRENT_PHASE_S, Priority.LOW, //
						m(ElectricityMeter.ChannelId.CURRENT_L2, //
								new UnsignedWordElement(REG_CURRENT_PHASE_S), SCALE_FACTOR_1) //
				), //
				new FC3ReadRegistersTask(REG_CURRENT_PHASE_T, Priority.LOW, //
						m(ElectricityMeter.ChannelId.CURRENT_L3, //
								new UnsignedWordElement(REG_CURRENT_PHASE_T), SCALE_FACTOR_1) //
				));
	}

	@Override
	public String debugLog() {
		return "Grid:" + this.getActivePower().asString();
	}
}
