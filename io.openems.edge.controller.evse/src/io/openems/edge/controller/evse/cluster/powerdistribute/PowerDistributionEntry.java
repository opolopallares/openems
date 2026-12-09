package io.openems.edge.controller.evse.cluster.powerdistribute;

import static com.google.common.base.MoreObjects.toStringHelper;

import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.evse.api.common.ApplySetPoint;

public class PowerDistributionEntry {

	public final PowerDistributionKey key;
	public final Status status;
	public final Mode mode;
	public final Integer activePower;
	public final ApplySetPoint.Ability.Watt applySetPoint;

	protected int setPointInWatt;

	// Suppress regular allocation while a phase transition is blocked.
	protected boolean phaseSwitchBlocksRegularAllocation;


	// Requested target-phase reservation for this distribution cycle.
	protected int phaseSwitchRequestedReservationInWatt;

	// Requested mode before applying regular charging hysteresis.
	protected Mode phaseSwitchReservationMode;

	protected Mode getPhaseSwitchReservationMode() {
		return this.phaseSwitchReservationMode != null
				? this.phaseSwitchReservationMode : this.mode;
	}

	// Requested physical power during the phase transition.
	protected int phaseSwitchRequestedPowerBudgetInWatt;

	// Actual reservation granted by the power distributor.
	protected int phaseSwitchReservedPowerInWatt;

	// Actual transition power permitted during phase switching.
	protected int phaseSwitchPowerBudgetInWatt;

	public PowerDistributionEntry(PowerDistributionKey key, Status status, Mode mode, Integer activePower,
			ApplySetPoint.Ability.Watt applySetPoint) {
		this.key = key;
		this.status = status;
		this.mode = mode;
		this.activePower = activePower;
		this.applySetPoint = applySetPoint;
	}

	public int getSetPointInWatt() {
		return this.setPointInWatt;
	}

	public void setSetPointInWatt(int setPointInWatt) {
		this.setPointInWatt = setPointInWatt;
	}

	/**
	 * Checks if the mode is surplus charging.
	 *
	 * @return true for surplus mode
	 */
	public boolean hasSurplus() {
		return switch (this.mode) {
		case FORCE, MINIMUM, ZERO -> false;
		case SURPLUS -> true;
		};
	}

	/**
	 * Checks if the mode is surplus or minimum charging.
	 *
	 * @return true for surplus or minimum mode
	 */
	public boolean hasSurplusOrMinimum() {
		return switch (this.mode) {
		case FORCE, ZERO -> false;
		case SURPLUS, MINIMUM -> true;
		};
	}

	@Override
	public final String toString() {
		return toStringHelper(PowerDistributionEntry.class) //
				.add("key", this.key) //
				.add("status", this.status) //
				.add("mode", this.mode) //
				.add("activePower", this.activePower) //
				.add("setPointInWatt", this.setPointInWatt) //
				.add("phaseSwitchBlocksRegularAllocation", this.phaseSwitchBlocksRegularAllocation) //
				.add("phaseSwitchRequestedReservationInWatt", this.phaseSwitchRequestedReservationInWatt) //
				.add("phaseSwitchRequestedPowerBudgetInWatt", this.phaseSwitchRequestedPowerBudgetInWatt) //
				.add("phaseSwitchReservedPowerInWatt", this.phaseSwitchReservedPowerInWatt) //
				.add("phaseSwitchPowerBudgetInWatt", this.phaseSwitchPowerBudgetInWatt) //
				.toString();
	}

	public enum Status {
		NOT_AVAILABLE, ACTIVE, CANNOT_ACCEPT_ENERGY,
		/* READ_ONLY */
	}
}
