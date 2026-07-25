package io.openems.edge.batteryinverter.sofar.hyd;

import io.openems.common.types.OptionsEnum;

/**
 * Sofar SystemState (Register 0x0404).
 */
public enum SystemState implements OptionsEnum {
	UNDEFINED(-1, "Undefined"), //
	WAITING(0, "Warten"), //
	CHECK(1, "Selbsttest"), //
	NORMAL(2, "Normalbetrieb"), //
	EPS(3, "Notstrom (EPS)"), //
	FAULT_RECOVERABLE(4, "Behebbarer Fehler"), //
	FAULT_PERMANENT(5, "Permanenter Fehler"), //
	UPGRADE(6, "Firmware-Update"), //
	SELF_CHARGE(7, "Selbstladung"); //

	private final int value;
	private final String name;

	private SystemState(int value, String name) {
		this.value = value;
		this.name = name;
	}

	@Override
	public int getValue() {
		return this.value;
	}

	@Override
	public String getName() {
		return this.name;
	}

	@Override
	public OptionsEnum getUndefined() {
		return UNDEFINED;
	}
}
