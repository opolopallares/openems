package io.openems.edge.controller.evse.cluster.powerdistribute;

public record PowerDistributionResult(
		RunParams params,
		int setPointInWatt,
		int idealSetPointInWatt,
		int phaseSwitchReservedPowerInWatt,
		int phaseSwitchPowerBudgetInWatt) {

	public PowerDistributionResult(RunParams params,
			int setPointInWatt, int idealSetPointInWatt) {
		this(params, setPointInWatt, idealSetPointInWatt, 0, 0);
	}

}
