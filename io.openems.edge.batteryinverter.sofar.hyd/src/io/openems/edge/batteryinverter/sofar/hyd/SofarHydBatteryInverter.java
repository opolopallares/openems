package io.openems.edge.batteryinverter.sofar.hyd;

import io.openems.common.channel.AccessMode;
import io.openems.common.channel.PersistencePriority;
import io.openems.common.channel.Unit;
import io.openems.common.types.OpenemsType;
import io.openems.edge.bridge.modbus.api.ModbusComponent;
import io.openems.edge.common.channel.Channel;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.channel.IntegerReadChannel;
import io.openems.edge.common.channel.value.Value;
import io.openems.edge.common.component.OpenemsComponent;

/**
 * Nature-Interface fuer Sofar HYD 10KTL-3PH (G3-Serie).
 *
 * Vollstaendiges Monitoring-Modul. Register aus offiziellem
 * SOFAR HYD-3PH & G3 Modbus Protocol 2021-10-14.
 *
 * Konventionen (WICHTIG):
 * - BIG ENDIAN, 32-bit = High-Word zuerst
 * - Battery Power (0x0606): Sofar sagt Laden +, Entladen -.
 *   Fuer OpenEMS SymmetricEss (Entladen +) muss spaeter invertiert werden.
 */
public interface SofarHydBatteryInverter extends ModbusComponent, OpenemsComponent {

	public enum ChannelId implements io.openems.edge.common.channel.ChannelId {

		// ===== System / Status =====
		SYSTEM_STATE(Doc.of(SystemState.values()) //
				.persistencePriority(PersistencePriority.HIGH)), //
		FAULT_1(Doc.of(OpenemsType.INTEGER) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("Fehlertabelle 1 (Bitmaske)")), //

		// ===== Netz / Wechselrichter-Ausgang =====
		GRID_FREQUENCY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIHERTZ) // 0.01 Hz -> in mHz umgerechnet
				.persistencePriority(PersistencePriority.HIGH)), //
		ACTIVE_POWER_OUTPUT(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("Wirkleistung WR: Entladen +, Laden -")), //
		ACTIVE_POWER_PCC(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("Netzuebergabepunkt: Einspeisung +, Bezug -")), //
		VOLTAGE_PHASE_R(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIVOLT) //
				.persistencePriority(PersistencePriority.LOW)), //
		VOLTAGE_PHASE_S(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIVOLT) //
				.persistencePriority(PersistencePriority.LOW)), //
		VOLTAGE_PHASE_T(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIVOLT) //
				.persistencePriority(PersistencePriority.LOW)), //

		// ===== PV =====
		PV_POWER_TOTAL(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.persistencePriority(PersistencePriority.HIGH)), //

		// ===== Batterie (Pack 1) =====
		BATTERY_VOLTAGE(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIVOLT) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BATTERY_CURRENT(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.MILLIAMPERE) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("Laden +, Entladen -")), //
		BATTERY_POWER(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("Sofar-Konvention: Laden +, Entladen -")), //
		BATTERY_TEMPERATURE(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.DEGREE_CELSIUS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BATTERY_SOC(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.PERCENT) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BATTERY_SOH(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.PERCENT) //
				.persistencePriority(PersistencePriority.LOW)), //
		BATTERY_CYCLES(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.NONE) //
				.persistencePriority(PersistencePriority.LOW) //
				.text("Ladezyklen")), //

		// ===== Energiezaehler (kumulativ, 32-bit) =====
		PV_GENERATION_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		PV_GENERATION_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		LOAD_CONSUMPTION_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		LOAD_CONSUMPTION_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		ENERGY_PURCHASE_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		ENERGY_PURCHASE_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		ENERGY_SELLING_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		ENERGY_SELLING_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BAT_CHARGE_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BAT_CHARGE_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BAT_DISCHARGE_TODAY(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //
		BAT_DISCHARGE_TOTAL(Doc.of(OpenemsType.LONG) //
				.unit(Unit.WATT_HOURS) //
				.persistencePriority(PersistencePriority.HIGH)), //

		// ===== Steuerung (Schreiben, FC 0x10) - VORBEREITET, inaktiv bis RS485 =====
		ENERGY_STORAGE_MODE(Doc.of(OpenemsType.INTEGER) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH) //
				.text("0=Self Use, 3=Passive Mode")), //
		PASSIVE_DESIRED_GRID_POWER(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH)), //
		PASSIVE_MIN_BATTERY_POWER(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH)), //
		PASSIVE_MAX_BATTERY_POWER(Doc.of(OpenemsType.INTEGER) //
				.unit(Unit.WATT) //
				.accessMode(AccessMode.READ_WRITE) //
				.persistencePriority(PersistencePriority.HIGH)), //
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

	// ===== Bequeme Getter fuer die wichtigsten Werte =====

	public default Channel<Integer> getBatterySocChannel() {
		return this.channel(ChannelId.BATTERY_SOC);
	}

	public default Value<Integer> getBatterySoc() {
		return this.getBatterySocChannel().value();
	}

	public default Channel<Integer> getBatteryPowerChannel() {
		return this.channel(ChannelId.BATTERY_POWER);
	}

	public default Value<Integer> getBatteryPower() {
		return this.getBatteryPowerChannel().value();
	}

	public default Channel<Integer> getActivePowerPccChannel() {
		return this.channel(ChannelId.ACTIVE_POWER_PCC);
	}

	public default Value<Integer> getActivePowerPcc() {
		return this.getActivePowerPccChannel().value();
	}

	public default Channel<Integer> getPvPowerTotalChannel() {
		return this.channel(ChannelId.PV_POWER_TOTAL);
	}

	public default Value<Integer> getPvPowerTotal() {
		return this.getPvPowerTotalChannel().value();
	}
}
