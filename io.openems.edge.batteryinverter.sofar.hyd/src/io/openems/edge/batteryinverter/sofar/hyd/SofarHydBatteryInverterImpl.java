package io.openems.edge.batteryinverter.sofar.hyd;

import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.DIRECT_1_TO_1;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_1;
import static io.openems.edge.bridge.modbus.api.ElementToChannelConverters.SCALE_FACTOR_2;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.metatype.annotations.Designate;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.common.exceptions.OpenemsRuntimeException;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.BridgeModbus;
import io.openems.edge.bridge.modbus.api.ElementToChannelConverter;
import io.openems.edge.bridge.modbus.api.ModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.DummyRegisterElement;
import io.openems.edge.bridge.modbus.api.element.SignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.SignedWordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedDoublewordElement;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.element.WordOrder;
import io.openems.edge.bridge.modbus.api.task.FC16WriteRegistersTask;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.common.channel.IntegerWriteChannel;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.sum.GridMode;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.ess.api.SymmetricEss;
import io.openems.edge.ess.power.api.Constraint;
import io.openems.edge.common.type.Phase.SingleOrAllPhase;
import io.openems.edge.ess.power.api.Power;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;

/**
 * Sofar HYD 10KTL-3PH (G3) - Monitoring + Steuerung (Passive Mode).
 *
 * Register aus offiziellem SOFAR HYD-3PH und G3 Modbus Protocol 2021-10-14.
 * BIG ENDIAN, 32-bit High-Word zuerst (WordOrder.MSWLSW).
 *
 * === NEU gegenueber der reinen Monitoring-Version ===
 * - implementiert SymmetricEss + ManagedSymmetricEss
 *   -> Dashboard-Widget (Batterie-Kreis, Energiefluss) funktioniert
 *   -> OpenEMS-Controller koennen die Batterie steuern
 * - applyPower() schreibt Min=Max=Sollwert in den Passive-Block
 * - readOnly-Schalter in der Config als Sicherheitsnetz
 * - FIX: Phasenspannung S/T lagen auf falschen Adressen
 *
 * === VORZEICHEN (wichtig) ===
 * - Sofar BATTERY_POWER (0x0606): Laden +, Entladen -
 * - OpenEMS SymmetricEss ActivePower: Entladen +, Laden -
 *   => Invertierung noetig.
 *
 * === VERIFY vor readOnly=false ===
 * 1. Reihenfolge MIN/MAX im Passive-Block (0x1189 vs 0x118B).
 *    Mit UNGLEICHEN Testwerten pruefen (z.B. Min=0, Max=500)!
 * 2. WordOrder der Passive-Register (MSWLSW vs LSWMSW).
 * 3. Phasenspannung S/T nach dem Adress-Fix (muessen ~230 V zeigen).
 */
@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Battery-Inverter.Sofar.HYD", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class SofarHydBatteryInverterImpl extends AbstractOpenemsModbusComponent
		implements SofarHydBatteryInverter, ManagedSymmetricEss, SymmetricEss, ModbusComponent, OpenemsComponent {

	// ===== Register-Adressen =====
	private static final int REG_SYSTEM_STATE = 0x0404;
	private static final int REG_FAULT_1 = 0x0405;
	private static final int REG_GRID_FREQUENCY = 0x0484;
	private static final int REG_ACTIVE_POWER_OUTPUT = 0x0485;
	private static final int REG_ACTIVE_POWER_PCC = 0x0488;
	private static final int REG_VOLTAGE_PHASE_R = 0x048D;

	// FIX: Phasenspannungen liegen im 11er-Raster (0x0B), NICHT im 24er-Raster.
	// Beleg: PCC-Stroeme liegen bei R=0x0492, S=0x049D, T=0x04A8 (je +11).
	// Alt (falsch): S=0x04A5 -> lieferte 0.6 V, T=0x04BD -> lieferte 99.9 V.
	private static final int REG_VOLTAGE_PHASE_S = 0x0498; // VERIFY am Geraet
	private static final int REG_VOLTAGE_PHASE_T = 0x04A3; // VERIFY am Geraet

	private static final int REG_PV_POWER_TOTAL = 0x05C4;
	private static final int REG_BATTERY_VOLTAGE = 0x0604;
	private static final int REG_BATTERY_POWER = 0x0606;
	private static final int REG_BATTERY_SOC = 0x0608;
	private static final int REG_ENERGY_BLOCK_START = 0x0684;
	private static final int REG_ENERGY_STORAGE_MODE = 0x1110;
	private static final int REG_PASSIVE_BLOCK_START = 0x1187;

	public static final int MODE_SELF_USE = 0;
	public static final int MODE_PASSIVE = 3;

	/** Schrittweite der Min/Max-Battery-Power-Register laut Protokoll. */
	private static final int POWER_PRECISION = 100;

	private Config config;

	@Reference
	private ConfigurationAdmin cm;

	@Reference(cardinality = ReferenceCardinality.OPTIONAL, policyOption = ReferencePolicyOption.GREEDY, policy = ReferencePolicy.DYNAMIC)
	private volatile Power power;

	@Reference(policy = ReferencePolicy.STATIC, policyOption = ReferencePolicyOption.GREEDY, cardinality = ReferenceCardinality.MANDATORY)
	protected void setModbus(BridgeModbus modbus) {
		super.setModbus(modbus);
	}

	public SofarHydBatteryInverterImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ModbusComponent.ChannelId.values(), //
				SymmetricEss.ChannelId.values(), //
				ManagedSymmetricEss.ChannelId.values(), //
				SofarHydBatteryInverter.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) throws OpenemsNamedException {
		this.config = config;
		super.activate(context, config.id(), config.alias(), config.enabled(), config.modbusUnitId(), this.cm, //
				"Modbus", config.modbus_id());

		// Statische Ess-Eigenschaften
		this._setCapacity(config.capacity());
		this._setMaxApparentPower(config.maxApparentPower());
		this.channel(SymmetricEss.ChannelId.GRID_MODE).setNextValue(GridMode.ON_GRID);

		// Passive Mode aktivieren - EINMALIG, nicht zyklisch (EEPROM-Register!).
		if (!config.readOnly()) {
			IntegerWriteChannel modeCh = this.channel(SofarHydBatteryInverter.ChannelId.ENERGY_STORAGE_MODE);
			modeCh.setNextWriteValue(MODE_PASSIVE);
		// Lade-/Entladegrenzen fuer den Power-Solver.
		// Ohne diese Werte haelt der Solver jede Anforderung auf 0 fest.
		this.channel(ManagedSymmetricEss.ChannelId.ALLOWED_CHARGE_POWER)
				.setNextValue(-config.maxBatteryPower());
		this.channel(ManagedSymmetricEss.ChannelId.ALLOWED_DISCHARGE_POWER)
				.setNextValue(config.maxBatteryPower());
		}
	}

	@Override
	@Deactivate
	protected void deactivate() {
		// Sauberer Rueckfall: WR zurueck in Self-Use, damit er nicht im Passive
		// Mode "verwaist" haengt, wenn OpenEMS die Komponente entlaedt.
		if (this.config != null && !this.config.readOnly()) {
			try {
				IntegerWriteChannel modeCh = this.channel(SofarHydBatteryInverter.ChannelId.ENERGY_STORAGE_MODE);
				modeCh.setNextWriteValue(MODE_SELF_USE);
			} catch (Exception e) {
				// deactivate darf nicht werfen
			}
		}
		super.deactivate();
	}

	@Override
	protected ModbusProtocol defineModbusProtocol() {
		var protocol = new ModbusProtocol(this);

		// ===== System-Status (0x0404-0x0405) =====
		protocol.addTask(new FC3ReadRegistersTask(REG_SYSTEM_STATE, Priority.HIGH, //
				m(SofarHydBatteryInverter.ChannelId.SYSTEM_STATE, //
						new UnsignedWordElement(REG_SYSTEM_STATE), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.FAULT_1, //
						new UnsignedWordElement(REG_FAULT_1), DIRECT_1_TO_1) //
		));

		// ===== Netz / WR-Ausgang (0x0484 ff) =====
		protocol.addTask(new FC3ReadRegistersTask(REG_GRID_FREQUENCY, Priority.HIGH, //
				m(SofarHydBatteryInverter.ChannelId.GRID_FREQUENCY, //
						new UnsignedWordElement(REG_GRID_FREQUENCY), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.ACTIVE_POWER_OUTPUT, //
						new SignedWordElement(REG_ACTIVE_POWER_OUTPUT), SCALE_FACTOR_1), //
				new DummyRegisterElement(0x0486, 0x0487), //
				m(SofarHydBatteryInverter.ChannelId.ACTIVE_POWER_PCC, //
						new SignedWordElement(REG_ACTIVE_POWER_PCC), SCALE_FACTOR_1), //
				new DummyRegisterElement(0x0489, 0x048C), //
				m(SofarHydBatteryInverter.ChannelId.VOLTAGE_PHASE_R, //
						new UnsignedWordElement(REG_VOLTAGE_PHASE_R), SCALE_FACTOR_2) //
		));

		// ===== Phasenspannungen S und T - FIX: 11er-Raster =====
		protocol.addTask(new FC3ReadRegistersTask(REG_VOLTAGE_PHASE_S, Priority.LOW, //
				m(SofarHydBatteryInverter.ChannelId.VOLTAGE_PHASE_S, //
						new UnsignedWordElement(REG_VOLTAGE_PHASE_S), SCALE_FACTOR_2) //
		));
		protocol.addTask(new FC3ReadRegistersTask(REG_VOLTAGE_PHASE_T, Priority.LOW, //
				m(SofarHydBatteryInverter.ChannelId.VOLTAGE_PHASE_T, //
						new UnsignedWordElement(REG_VOLTAGE_PHASE_T), SCALE_FACTOR_2) //
		));

		// ===== PV-Gesamtleistung =====
		protocol.addTask(new FC3ReadRegistersTask(REG_PV_POWER_TOTAL, Priority.HIGH, //
				m(SofarHydBatteryInverter.ChannelId.PV_POWER_TOTAL, //
						new UnsignedWordElement(REG_PV_POWER_TOTAL), SCALE_FACTOR_2) //
		));

		// ===== Batterie Pack 1 (0x0604-0x060A) =====
		// Batterieleistung und SoC werden hier in die EIGENE Nature gemappt und
		// weiter unten zusaetzlich in die SymmetricEss-Channels.
		protocol.addTask(new FC3ReadRegistersTask(REG_BATTERY_VOLTAGE, Priority.HIGH, //
				m(SofarHydBatteryInverter.ChannelId.BATTERY_VOLTAGE, //
						new UnsignedWordElement(0x0604), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.BATTERY_CURRENT, //
						new SignedWordElement(0x0605), SCALE_FACTOR_1), //

				// Sofar: Laden +, Entladen -.  OpenEMS: Entladen +, Laden -.
				// Beide Channels aus DEMSELBEN Register, einmal direkt (eigene
				// Nature, Sofar-Konvention) und einmal invertiert (SymmetricEss).
				m(SofarHydBatteryInverter.ChannelId.BATTERY_POWER, //
						new SignedWordElement(REG_BATTERY_POWER), SCALE_FACTOR_1), //

				m(SofarHydBatteryInverter.ChannelId.BATTERY_TEMPERATURE, //
						new SignedWordElement(0x0607), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.BATTERY_SOC, //
						new UnsignedWordElement(REG_BATTERY_SOC), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.BATTERY_SOH, //
						new UnsignedWordElement(0x0609), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.BATTERY_CYCLES, //
						new UnsignedWordElement(0x060A), DIRECT_1_TO_1) //
		));

		// ===== SymmetricEss: ActivePower + SoC =====
		// ActivePower = -BatteryPower (Vorzeichen drehen) und skalieren.
		// Rohwert 0.01 kW -> W bedeutet *10; invertiert also *(-10).
		protocol.addTask(new FC3ReadRegistersTask(REG_BATTERY_POWER, Priority.HIGH, //
				m(SymmetricEss.ChannelId.ACTIVE_POWER, //
						new SignedWordElement(REG_BATTERY_POWER), //
						new ElementToChannelConverter( //
								// Register -> Channel: invertieren und *10
								value -> {
									if (value == null) {
										return null;
									}
									return ((Number) value).intValue() * -10;
								}, //
								// Channel -> Register (wird hier nie genutzt)
								value -> value)), //
				new DummyRegisterElement(0x0607), //
				m(SymmetricEss.ChannelId.SOC, //
						new UnsignedWordElement(REG_BATTERY_SOC), DIRECT_1_TO_1) //
		));

		// ===== Energiezaehler (0x0684 ff) =====
		protocol.addTask(new FC3ReadRegistersTask(REG_ENERGY_BLOCK_START, Priority.LOW, //
				m(SofarHydBatteryInverter.ChannelId.PV_GENERATION_TODAY, //
						new UnsignedDoublewordElement(0x0684).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.PV_GENERATION_TOTAL, //
						new UnsignedDoublewordElement(0x0686).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.LOAD_CONSUMPTION_TODAY, //
						new UnsignedDoublewordElement(0x0688).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.LOAD_CONSUMPTION_TOTAL, //
						new UnsignedDoublewordElement(0x068A).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.ENERGY_PURCHASE_TODAY, //
						new UnsignedDoublewordElement(0x068C).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.ENERGY_PURCHASE_TOTAL, //
						new UnsignedDoublewordElement(0x068E).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.ENERGY_SELLING_TODAY, //
						new UnsignedDoublewordElement(0x0690).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.ENERGY_SELLING_TOTAL, //
						new UnsignedDoublewordElement(0x0692).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.BAT_CHARGE_TODAY, //
						new UnsignedDoublewordElement(0x0694).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.BAT_CHARGE_TOTAL, //
						new UnsignedDoublewordElement(0x0696).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				m(SofarHydBatteryInverter.ChannelId.BAT_DISCHARGE_TODAY, //
						new UnsignedDoublewordElement(0x0698).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_1), //
				m(SofarHydBatteryInverter.ChannelId.BAT_DISCHARGE_TOTAL, //
						new UnsignedDoublewordElement(0x069A).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2) //
		));

		// ===== SymmetricEss: Lade-/Entlade-Energiezaehler =====
		// Fuer das Dashboard/Historie. Sofar liefert Total in 0.1 kWh -> Wh (*100).
		protocol.addTask(new FC3ReadRegistersTask(0x0696, Priority.LOW, //
				m(SymmetricEss.ChannelId.ACTIVE_CHARGE_ENERGY, //
						new UnsignedDoublewordElement(0x0696).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2), //
				new DummyRegisterElement(0x0698, 0x0699), //
				m(SymmetricEss.ChannelId.ACTIVE_DISCHARGE_ENERGY, //
						new UnsignedDoublewordElement(0x069A).wordOrder(WordOrder.MSWLSW), SCALE_FACTOR_2) //
		));

		// ===== STEUERUNG (Schreiben) =====

		// Mode-Register (0x1110). Wird nur bei @Activate / @Deactivate gesetzt,
		// NICHT zyklisch - das Register geht vermutlich ins EEPROM.
		protocol.addTask(new FC16WriteRegistersTask(REG_ENERGY_STORAGE_MODE, //
				m(SofarHydBatteryInverter.ChannelId.ENERGY_STORAGE_MODE, //
						new UnsignedWordElement(REG_ENERGY_STORAGE_MODE), DIRECT_1_TO_1) //
		));

		// Passive-Block (0x1187-0x118C): alle drei int32 in EINEM FC16-Write.
		// Sofar committet die Werte durch genau diesen zusammenhaengenden Write.
		//
		// !!! VERIFY: Reihenfolge MIN/MAX !!!
		//   Bisherige Annahme (dieser Code): 0x1189 = MIN, 0x118B = MAX
		//   HA-Solax-Integration:            0x1189 = MAX, 0x118B = MIN
		//   -> Bei Min == Max (unser applyPower) spielt es keine Rolle.
		//   -> Beim Test mit UNGLEICHEN Werten verifizieren!
		protocol.addTask(new FC16WriteRegistersTask(REG_PASSIVE_BLOCK_START, //
				m(SofarHydBatteryInverter.ChannelId.PASSIVE_DESIRED_GRID_POWER, //
						new SignedDoublewordElement(0x1187).wordOrder(WordOrder.MSWLSW), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.PASSIVE_MIN_BATTERY_POWER, //
						new SignedDoublewordElement(0x1189).wordOrder(WordOrder.MSWLSW), DIRECT_1_TO_1), //
				m(SofarHydBatteryInverter.ChannelId.PASSIVE_MAX_BATTERY_POWER, //
						new SignedDoublewordElement(0x118B).wordOrder(WordOrder.MSWLSW), DIRECT_1_TO_1) //
		));

		return protocol;
	}

	// =========================================================================
	// ManagedSymmetricEss
	// =========================================================================

	@Override
	public Power getPower() {
		final var power = this.power;
		if (power == null) {
			throw new OpenemsRuntimeException("Ess.Power is not yet available");
		}
		return power;
	}

	@Override
	public int getPowerPrecision() {
		return POWER_PRECISION;
	}

	/**
	 * Zentraler Steuer-Callback. Wird von OpenEMS in jedem Cycle aufgerufen.
	 *
	 * @param activePower   OpenEMS-Konvention: positiv = ENTLADEN
	 * @param reactivePower vom Sofar Passive Mode nicht unterstuetzt
	 */
	@Override
	public void applyPower(int activePower, int reactivePower) throws OpenemsNamedException {
		if (this.config.readOnly()) {
			return; // Sicherheitsnetz: im Read-Only-Modus niemals schreiben
		}

		// 1) Vorzeichen drehen: OpenEMS(+ = entladen) -> Sofar(+ = laden)
		int sofarPower = -activePower;

		// 2) Auf Registerschrittweite runden
		sofarPower = Math.round(sofarPower / (float) POWER_PRECISION) * POWER_PRECISION;

		// 3) Min = Max = Sollwert -> die Batterie wird auf genau diesen Wert
		//    gezwungen (das erlaubte "Fenster" kollabiert auf einen Punkt).
		//    Desired Grid Power = 0: bei Min == Max ohne Wirkung auf die Batterie.
		IntegerWriteChannel gridCh = this.channel(SofarHydBatteryInverter.ChannelId.PASSIVE_DESIRED_GRID_POWER);
		IntegerWriteChannel minCh = this.channel(SofarHydBatteryInverter.ChannelId.PASSIVE_MIN_BATTERY_POWER);
		IntegerWriteChannel maxCh = this.channel(SofarHydBatteryInverter.ChannelId.PASSIVE_MAX_BATTERY_POWER);

		gridCh.setNextWriteValue(0);
		minCh.setNextWriteValue(sofarPower);
		maxCh.setNextWriteValue(sofarPower);
		// Der FC16WriteRegistersTask schreibt die drei Werte im naechsten Cycle
		// als EINEN zusammenhaengenden 6-Register-Block -> das ist der Commit.
		// Gleichzeitig faettert das den Passive-Watchdog des Wechselrichters.
	}

	@Override
	public Constraint[] getStaticConstraints() throws OpenemsNamedException {
		if (this.config.readOnly()) {
			return new Constraint[] { //
					this.createPowerConstraint("ReadOnly: keine Wirkleistung", //
							SingleOrAllPhase.ALL, Pwr.ACTIVE, Relationship.EQUALS, 0), //
					this.createPowerConstraint("ReadOnly: keine Blindleistung", //
							SingleOrAllPhase.ALL, Pwr.REACTIVE, Relationship.EQUALS, 0) //
			};
		}

		return new Constraint[] { //
				this.createPowerConstraint("Sofar: keine Blindleistung", //
						SingleOrAllPhase.ALL, Pwr.REACTIVE, Relationship.EQUALS, 0) //
		};
	}

	@Override
	public String debugLog() {
		return "State:" + this.channel(SofarHydBatteryInverter.ChannelId.SYSTEM_STATE).value().asOptionString() //
				+ "|SoC:" + this.getSoc().asString() //
				+ "|P:" + this.getActivePower().asString() //
				+ "|PV:" + this.getPvPowerTotal().asString() //
				+ "|PCC:" + this.getActivePowerPcc().asString() //
				+ (this.config != null && this.config.readOnly() ? "|RO" : "|RW");
	}
}
