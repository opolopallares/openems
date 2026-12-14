package io.openems.edge.controller.evse.cluster.powerdistribute;

import static io.openems.common.test.TestUtils.createDummyClock;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.SINGLE_PHASE;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.List;

import org.junit.Test;

import io.openems.edge.controller.evse.TestUtils;
import io.openems.edge.controller.evse.cluster.DistributionStrategy;
import io.openems.edge.controller.evse.cluster.LogVerbosity;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.controller.evse.single.PhaseSwitching;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection;
import io.openems.edge.evse.api.common.ApplySetPoint;

public class TransitionPowerManagerTest {

	@Test
	public void testPendingTargetPhaseReservation() {
		final var clock = createDummyClock();

		for (var phase : List.of(THREE_PHASE, SINGLE_PHASE)) {
			final var opposite = phase == THREE_PHASE
					? SINGLE_PHASE : THREE_PHASE;

			final var direction = phase == THREE_PHASE
					? PhaseSwitchDirection.TO_SINGLE_PHASE
					: PhaseSwitchDirection.TO_THREE_PHASE;

			final var ctrl = TestUtils.createSingleCtrl(clock)
					.setMode(Mode.SURPLUS)
					.setActivePower(0)
					.setState(EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE)
					.setPhaseSwitching(PhaseSwitching.AUTOMATIC)
					.setChargePointAbilities(cp -> cp
							.setIsEvConnected(true)
							.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
									phase, 6, 16))
							.setPhaseSwitch(new ApplyPhaseSwitch(
									direction,
									new ApplyPhaseSwitch.PhaseSwitchAbility
											.ManualWithoutZeroSetPoint(false, true),
									new ApplySetPoint.Ability.Watt(
											opposite,
											opposite == SINGLE_PHASE ? 1380 : 4140,
											opposite == SINGLE_PHASE ? 3680 : 11040),
									false)))
					.setElectricVehicleAbilities(ev -> ev
							.setCanInterrupt(true))
					.build();

			for (int surplus : new int[] {1380, 0, 1379, 1380, 6000}) {
				final var manager = new EvsePowerDistributionManager(
						List.of(RunParams.map(ctrl.getParams())),
						DistributionStrategy.EQUAL_POWER,
						null,
						LogVerbosity.NONE,
						new EvsePowerDistributionManager
								.StaticExcessPowerSupplier(surplus),
						clock);

				final var result = manager.runPowerDistribution().getFirst();

				assertEquals(0, result.setPointInWatt());
				assertEquals(surplus >= 1380 ? 1380 : 0,
						result.phaseSwitchReservedPowerInWatt());
				assertEquals(surplus >= 1380 ? 4140 : 0,
						result.phaseSwitchPowerBudgetInWatt());

				final var actions = manager.run(List.of(ctrl))
						.getFirst().actions();

				assertEquals(0, actions.applySetPoint().value());
				assertEquals(surplus >= 1380 ? 4140 : 0,
						actions.phaseSwitchPowerBudgetInWatt());
				assertNull(actions.phaseSwitch());
			}
		}
	}

	@Test
	public void testPendingTransitionPowerLimitAndRecovery() {
		final var clock = createDummyClock();

		for (var phase : List.of(THREE_PHASE, SINGLE_PHASE)) {
			final var opposite = phase == THREE_PHASE
					? SINGLE_PHASE : THREE_PHASE;

			final var direction = phase == THREE_PHASE
					? PhaseSwitchDirection.TO_SINGLE_PHASE
					: PhaseSwitchDirection.TO_THREE_PHASE;

			// surplus, maxPower, capability available, expected budget
			for (int[] scenario : new int[][] {
					{1380, 4139, 1, 0},
					{1380, 4140, 1, 4140},
					{1379, 4140, 1, 0},
					{1380, 4140, 1, 4140},
					{6000, 4140, 0, 0},
					{1380, 4140, 1, 4140},
					{6000, 0, 1, 0},
					{1380, 4140, 1, 4140}
			}) {
				final int surplus = scenario[0];
				final int maxPower = scenario[1];
				final boolean capabilityAvailable = scenario[2] == 1;
				final int expectedBudget = scenario[3];

				final var ctrl = TestUtils.createSingleCtrl(clock)
						.setMode(Mode.SURPLUS)
						.setActivePower(0)
						.setState(EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE)
						.setPhaseSwitching(PhaseSwitching.AUTOMATIC)
						.setPendingPhaseSwitchRequiresTransitionPower(true)
						.setChargePointAbilities(cp -> cp
							.setIsEvConnected(true)
							.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
									phase, 6, 16))
							.setPhaseSwitch(!capabilityAvailable ? null : new ApplyPhaseSwitch(
									direction,
									new ApplyPhaseSwitch.PhaseSwitchAbility
											.ManualWithoutZeroSetPoint(false, true),
									new ApplySetPoint.Ability.Watt(
											opposite,
											opposite == SINGLE_PHASE ? 1380 : 4140,
											opposite == SINGLE_PHASE ? 3680 : 11040),
									false)))
						.setElectricVehicleAbilities(ev -> ev
							.setCanInterrupt(true))
						.build();

				final var manager = new EvsePowerDistributionManager(
						List.of(new RunParams(ctrl.getParams(), Mode.SURPLUS,
								new RunParams.Options(maxPower))),
						DistributionStrategy.EQUAL_POWER,
						null,
						LogVerbosity.NONE,
						new EvsePowerDistributionManager
								.StaticExcessPowerSupplier(surplus),
						clock);

				final var result = manager.runPowerDistribution().getFirst();

				assertEquals(0, result.setPointInWatt());
				assertEquals(expectedBudget > 0 ? 1380 : 0,
						result.phaseSwitchReservedPowerInWatt());
				assertEquals(expectedBudget,
						result.phaseSwitchPowerBudgetInWatt());

				final var actions = manager.run(List.of(ctrl))
						.getFirst().actions();

				assertEquals(0, actions.applySetPoint().value());
				assertEquals(expectedBudget,
						actions.phaseSwitchPowerBudgetInWatt());
				assertNull(actions.phaseSwitch());
			}
		}
	}

	@Test
	public void testPendingTransitionCapabilityLoss() {
		final var clock = createDummyClock();

		for (boolean requiresBudget : new boolean[] {true, false}) {
			final var ctrl = TestUtils.createSingleCtrl(clock)
					.setMode(Mode.FORCE)
					.setActivePower(0)
					.setState(EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE)
					.setPhaseSwitching(PhaseSwitching.AUTOMATIC)
					.setPendingPhaseSwitchRequiresTransitionPower(requiresBudget)
					.setChargePointAbilities(cp -> cp
							.setIsEvConnected(true)
							.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
									THREE_PHASE, 6, 16)))
					.build();

			final var manager = new EvsePowerDistributionManager(
					List.of(RunParams.map(ctrl.getParams())),
					DistributionStrategy.EQUAL_POWER,
					null,
					LogVerbosity.NONE,
					new EvsePowerDistributionManager.StaticExcessPowerSupplier(0),
					clock);

			final var result = manager.runPowerDistribution().getFirst();

			assertEquals(requiresBudget ? 0 : 11040,
					result.setPointInWatt());
			assertEquals(0, result.phaseSwitchReservedPowerInWatt());
			assertEquals(0, result.phaseSwitchPowerBudgetInWatt());
			assertEquals(11040, result.idealSetPointInWatt());
		}
	}

	@Test
	public void testBlockedTransitionDoesNotConsumeAvailablePower() {
		final var clock = createDummyClock();

		final var blocked = TestUtils.createSingleCtrl(clock)
				.setCtrlSingleId("blocked")
				.setChargePointId("blockedCp")
				.setMode(Mode.FORCE)
				.setActivePower(0)
				.setState(EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE)
				.setPhaseSwitching(PhaseSwitching.AUTOMATIC)
				.setPendingPhaseSwitchRequiresTransitionPower(true)
				.setChargePointAbilities(cp -> cp
						.setIsEvConnected(true)
						.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
								THREE_PHASE, 6, 16)))
				.build();

		final var other = TestUtils.createSingleCtrl(clock)
				.setCtrlSingleId("other")
				.setChargePointId("otherCp")
				.setMode(Mode.SURPLUS)
				.setActivePower(0)
				.setChargePointAbilities(cp -> cp
						.setIsEvConnected(true)
						.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
								SINGLE_PHASE, 6, 16)))
				.build();

		for (var strategy : List.of(
				DistributionStrategy.EQUAL_POWER,
				DistributionStrategy.BY_PRIORITY)) {

			final var manager = new EvsePowerDistributionManager(
					RunParams.map(List.of(blocked.getParams(), other.getParams())),
					strategy,
					null,
					LogVerbosity.NONE,
					new EvsePowerDistributionManager.StaticExcessPowerSupplier(3680),
					clock);

			final var results = manager.runPowerDistribution();

			assertEquals(0, results.get(0).setPointInWatt());
			assertEquals(0, results.get(0).phaseSwitchReservedPowerInWatt());
			assertEquals(0, results.get(0).phaseSwitchPowerBudgetInWatt());
			assertEquals(3680, results.get(1).setPointInWatt());
		}
	}

	@Test
	public void testPendingTransitionSessionLimitReached() {
		final var clock = createDummyClock();

		final var ctrl = TestUtils.createSingleCtrl(clock)
				.setMode(Mode.FORCE)
				.setActivePower(0)
				.setSessionEnergy(5000)
				.setSessionEnergyLimit(5000)
				.setState(EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE)
				.setPhaseSwitching(PhaseSwitching.AUTOMATIC)
				.setPendingPhaseSwitchRequiresTransitionPower(true)
				.setChargePointAbilities(cp -> cp
						.setIsEvConnected(true)
						.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
								THREE_PHASE, 6, 16))
						.setPhaseSwitch(new ApplyPhaseSwitch(
								PhaseSwitchDirection.TO_SINGLE_PHASE,
								new ApplyPhaseSwitch.PhaseSwitchAbility
										.ManualWithoutZeroSetPoint(false, true),
								new ApplySetPoint.Ability.Watt(
										SINGLE_PHASE, 1380, 3680),
								false)))
				.build();

		final var manager = new EvsePowerDistributionManager(
				List.of(RunParams.map(ctrl.getParams())),
				DistributionStrategy.EQUAL_POWER,
				null,
				LogVerbosity.NONE,
				new EvsePowerDistributionManager.StaticExcessPowerSupplier(6000),
				clock);

		final var result = manager.runPowerDistribution().getFirst();

		assertEquals(0, result.setPointInWatt());
		assertEquals(0, result.phaseSwitchReservedPowerInWatt());
		assertEquals(0, result.phaseSwitchPowerBudgetInWatt());
	}


	@Test
	public void testRejectedTransitionRespectsPhasePolicy() {
		final var clock = createDummyClock();

		for (var state : List.of(
				EvseSingleState.EV_CONNECTED,
				EvseSingleState.CHARGE_DISABLED,
				EvseSingleState.CHARGE_PAUSED,
				EvseSingleState.CHARGING)) {

			for (var policy : List.of(
					PhaseSwitching.AUTOMATIC,
					PhaseSwitching.FORCE_THREE_PHASE,
					PhaseSwitching.FORCE_SINGLE_PHASE,
					PhaseSwitching.DISABLE)) {

				for (boolean requiresBudget : new boolean[] {true, false}) {
					final var ctrl = TestUtils.createSingleCtrl(clock)
							.setMode(Mode.FORCE)
							.setActivePower(0)
							.setState(state)
							.setPhaseSwitching(policy)
							.setChargePointAbilities(cp -> cp
									.setIsEvConnected(true)
									.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
											SINGLE_PHASE, 6, 16))
									.setPhaseSwitch(new ApplyPhaseSwitch(
											PhaseSwitchDirection.TO_THREE_PHASE,
											new ApplyPhaseSwitch.PhaseSwitchAbility
													.ManualWithoutZeroSetPoint(false, requiresBudget),
											new ApplySetPoint.Ability.Watt(
													THREE_PHASE, 4140, 11040),
											true)))
							.setElectricVehicleAbilities(ev -> ev
									.setCanInterrupt(true))
							.build();

					final var manager = new EvsePowerDistributionManager(
							List.of(new RunParams(ctrl.getParams(), Mode.FORCE,
									new RunParams.Options(3680))),
							DistributionStrategy.EQUAL_POWER,
							null,
							LogVerbosity.NONE,
							new EvsePowerDistributionManager.StaticExcessPowerSupplier(0),
							clock);

					final boolean blocked = requiresBudget
							&& (policy == PhaseSwitching.FORCE_THREE_PHASE
									|| (policy == PhaseSwitching.AUTOMATIC
											&& state != EvseSingleState.CHARGING));

					final var result = manager.runPowerDistribution().getFirst();

					assertEquals(blocked ? 0 : 3680,
							result.setPointInWatt());
					assertEquals(0, result.phaseSwitchReservedPowerInWatt());
					assertEquals(0, result.phaseSwitchPowerBudgetInWatt());
					assertEquals(3680, result.idealSetPointInWatt());

					if (requiresBudget) {
						final var actions = manager.run(List.of(ctrl))
								.getFirst().actions();

						assertEquals(blocked ? 0 : 16,
								actions.applySetPoint().value());
						assertEquals(0, actions.phaseSwitchPowerBudgetInWatt());
						assertNull(actions.phaseSwitch());
					}
				}
			}
		}
	}


	@Test
	public void testRejectedSinglePhaseStartLeavesSurplusForOtherEvse() {
		final var clock = createDummyClock();

		for (var policy : List.of(
				PhaseSwitching.AUTOMATIC,
				PhaseSwitching.FORCE_SINGLE_PHASE)) {

			final var blocked = TestUtils.createSingleCtrl(clock)
					.setCtrlSingleId("blocked")
					.setChargePointId("blockedCp")
					.setMode(Mode.MINIMUM)
					.setActivePower(0)
					.setState(EvseSingleState.CHARGE_PAUSED)
					.setPhaseSwitching(policy)
					.setChargePointAbilities(cp -> cp
							.setIsEvConnected(true)
							.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
									THREE_PHASE, 6, 16))
							.setPhaseSwitch(new ApplyPhaseSwitch(
									PhaseSwitchDirection.TO_SINGLE_PHASE,
									new ApplyPhaseSwitch.PhaseSwitchAbility
											.ManualWithoutZeroSetPoint(false, true),
									new ApplySetPoint.Ability.Watt(
											SINGLE_PHASE, 1380, 3680),
									true)))
					.setElectricVehicleAbilities(ev -> ev
							.setCanInterrupt(true))
					.build();

			final var other = TestUtils.createSingleCtrl(clock)
					.setCtrlSingleId("other")
					.setChargePointId("otherCp")
					.setMode(Mode.SURPLUS)
					.setActivePower(0)
					.setChargePointAbilities(cp -> cp
							.setIsEvConnected(true)
							.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
									SINGLE_PHASE, 6, 16)))
					.build();

			for (var strategy : List.of(
					DistributionStrategy.EQUAL_POWER,
					DistributionStrategy.BY_PRIORITY)) {

				for (int maxPower : new int[] {4139, 4140}) {
					final var manager = new EvsePowerDistributionManager(
							List.of(
									new RunParams(blocked.getParams(), Mode.MINIMUM,
											new RunParams.Options(maxPower)),
									RunParams.map(other.getParams())),
							strategy,
							null,
							LogVerbosity.NONE,
							new EvsePowerDistributionManager
									.StaticExcessPowerSupplier(3680),
							clock);

					final boolean allowed = maxPower >= 4140;
					final var results = manager.runPowerDistribution();

					assertEquals(0, results.get(0).setPointInWatt());
					assertEquals(allowed ? 1380 : 0,
							results.get(0).phaseSwitchReservedPowerInWatt());
					assertEquals(allowed ? 4140 : 0,
							results.get(0).phaseSwitchPowerBudgetInWatt());

					assertEquals(allowed ? 2300 : 3680,
							results.get(1).setPointInWatt());
				}
			}
		}
	}


	@Test
	public void testFullyChargedPowerAllocation() {
		final var clock = createDummyClock();

		for (boolean allocatedStart : new boolean[] {true, false}) {
			for (var mode : Mode.values()) {
				for (int surplus : new int[] {0, 1379, 1380, 6000}) {
					final var history = new io.openems.edge.controller.evse.single.Types.History();
					final var now = clock.instant();

					for (int i = 0; i <= 300; i++) {
						history.addEntry(now.minusSeconds(300 - i),
								0, 1380, 1380, true);
					}

					assertEquals(true, history.getAppearsToBeFullyCharged());

					final var ctrl = TestUtils.createSingleCtrl(clock)
							.setMode(mode)
							.setActivePower(0)
							.setHistory(history)
							.setState(EvseSingleState.FINISHED_EV_STOP)
							.setPhaseSwitching(PhaseSwitching.DISABLE)
							.setChargePointAbilities(cp -> cp
									.setIsEvConnected(true)
									.setRequiresAllocatedPowerForStart(allocatedStart)
									.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
											SINGLE_PHASE, 6, 16)))
							.build();

					final var manager = new EvsePowerDistributionManager(
							List.of(RunParams.map(ctrl.getParams())),
							DistributionStrategy.EQUAL_POWER,
							null,
							LogVerbosity.NONE,
							new EvsePowerDistributionManager
									.StaticExcessPowerSupplier(surplus),
							clock);

					final int expected = !allocatedStart ? 0 : switch (mode) {
					case ZERO -> 0;
					case FORCE, MINIMUM -> 1380;
					case SURPLUS -> surplus >= 1380 ? 1380 : 0;
					};

					final var result = manager.runPowerDistribution().getFirst();

					assertEquals(expected, result.setPointInWatt());
					assertEquals(0, result.phaseSwitchPowerBudgetInWatt());
				}
			}
		}
	}

	@Test
	public void testFullyChargedEvLeavesRemainingSurplusForOtherEvse() {
		final var clock = createDummyClock();
		final var history = new io.openems.edge.controller.evse.single.Types.History();
		final var now = clock.instant();

		for (int i = 0; i <= 300; i++) {
			history.addEntry(now.minusSeconds(300 - i),
					0, 1380, 1380, true);
		}

		final var finished = TestUtils.createSingleCtrl(clock)
				.setCtrlSingleId("finished")
				.setChargePointId("finishedCp")
				.setMode(Mode.SURPLUS)
				.setActivePower(0)
				.setHistory(history)
				.setState(EvseSingleState.FINISHED_EV_STOP)
				.setChargePointAbilities(cp -> cp
						.setIsEvConnected(true)
						.setRequiresAllocatedPowerForStart(true)
						.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
								SINGLE_PHASE, 6, 16)))
				.build();

		final var other = TestUtils.createSingleCtrl(clock)
				.setCtrlSingleId("other")
				.setChargePointId("otherCp")
				.setMode(Mode.SURPLUS)
				.setActivePower(0)
				.setChargePointAbilities(cp -> cp
						.setIsEvConnected(true)
						.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
								SINGLE_PHASE, 6, 16)))
				.build();

		for (var strategy : DistributionStrategy.values()) {
			final var manager = new EvsePowerDistributionManager(
					RunParams.map(List.of(finished.getParams(), other.getParams())),
					strategy,
					null,
					LogVerbosity.NONE,
					new EvsePowerDistributionManager
							.StaticExcessPowerSupplier(5060),
					clock);

			final var results = manager.runPowerDistribution();

			assertEquals(1380, results.get(0).setPointInWatt());
			assertEquals(3680, results.get(1).setPointInWatt());
		}
	}

	@Test
	public void testPhaseReservationRespectsSurplusStartDelay() {
		final var clock = createDummyClock();

		for (var state : List.of(
				EvseSingleState.EV_CONNECTED,
				EvseSingleState.CHARGE_DISABLED,
				EvseSingleState.CHARGE_PAUSED)) {

			for (var policy : List.of(
					PhaseSwitching.AUTOMATIC,
					PhaseSwitching.FORCE_SINGLE_PHASE,
					PhaseSwitching.FORCE_THREE_PHASE)) {

				for (var mode : Mode.values()) {
					for (int seconds : new int[] {0, 10, 25}) {
						final var history =
								new io.openems.edge.controller.evse.single.Types.History();

						final boolean toThree =
								policy == PhaseSwitching.FORCE_THREE_PHASE
								|| (policy == PhaseSwitching.AUTOMATIC
										&& mode == Mode.FORCE);

						final var source = toThree ? SINGLE_PHASE : THREE_PHASE;
						final var target = toThree ? THREE_PHASE : SINGLE_PHASE;
						final int targetMin = toThree ? 4140 : 1380;

						for (int i = 0; i < seconds; i++) {
							history.addEntry(
									clock.instant().minusSeconds(seconds - i),
									0, 0, 6000, true);
						}

						final var ctrl = TestUtils.createSingleCtrl(clock)
								.setMode(mode)
								.setActivePower(0)
								.setHistory(history)
								.setState(state)
								.setPhaseSwitching(policy)
								.setChargePointAbilities(cp -> cp
										.setIsEvConnected(true)
										.setRequiresAllocatedPowerForStart(true)
										.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
												source, 6, 16))
										.setPhaseSwitch(new ApplyPhaseSwitch(
												toThree
														? PhaseSwitchDirection.TO_THREE_PHASE
														: PhaseSwitchDirection.TO_SINGLE_PHASE,
												new ApplyPhaseSwitch.PhaseSwitchAbility
														.ManualWithoutZeroSetPoint(false, true),
												new ApplySetPoint.Ability.Watt(
														target, targetMin,
														toThree ? 11040 : 3680))))
								.setElectricVehicleAbilities(ev -> ev
										.setCanInterrupt(true))
								.build();

						final var manager = new EvsePowerDistributionManager(
								List.of(RunParams.map(ctrl.getParams())),
								DistributionStrategy.EQUAL_POWER,
								null,
								LogVerbosity.NONE,
								new EvsePowerDistributionManager
										.StaticExcessPowerSupplier(6000),
								clock);

						final boolean allowed = switch (mode) {
						case ZERO -> false;
						case MINIMUM, FORCE -> true;
						case SURPLUS -> seconds >= 20;
						};

						final var result = manager.runPowerDistribution().getFirst();

						final String scenario = state + "/" + policy
								+ "/" + mode + "/" + seconds + "s";

						assertEquals(scenario, 0, result.setPointInWatt());
						assertEquals(scenario, allowed ? targetMin : 0,
								result.phaseSwitchReservedPowerInWatt());
						assertEquals(scenario, allowed ? 4140 : 0,
								result.phaseSwitchPowerBudgetInWatt());

						final var actions = manager.run(List.of(ctrl))
								.getFirst().actions();

						assertEquals(scenario, allowed ? 4140 : 0,
								actions.phaseSwitchPowerBudgetInWatt());

						if (allowed) {
							assertEquals(scenario,
									toThree ? PhaseSwitchDirection.TO_THREE_PHASE
											: PhaseSwitchDirection.TO_SINGLE_PHASE,
									actions.phaseSwitch().direction());
						} else {
							assertNull(scenario, actions.phaseSwitch());
						}
					}
				}
			}
		}
	}
}
