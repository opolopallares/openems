package io.openems.edge.controller.evse.single.statemachine;

import static io.openems.common.test.TestUtils.createDummyClock;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.SINGLE_PHASE;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static io.openems.edge.controller.evse.TestUtils.generateSingleSut;
import static java.time.temporal.ChronoUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import io.openems.common.utils.FunctionUtils;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointAbilities;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection;
import io.openems.edge.evse.api.common.ApplySetPoint;

class ChargingHandlerTest {

	@Test
	void testDirectPhaseSwitchWithTransitionPower() {
		for (var direction : PhaseSwitchDirection.values()) {
			testPhaseSwitchEntry(direction,
					new PhaseSwitchAbility.ManualWithoutZeroSetPoint(false, true),
					true);
		}
	}

	@Test
	void testLegacyManualPhaseSwitch() {
		for (var direction : PhaseSwitchDirection.values()) {
			testPhaseSwitchEntry(direction,
					new PhaseSwitchAbility.ManualWithoutZeroSetPoint(false, false),
					false);
		}
	}

	@Test
	void testLegacyInternalPhaseSwitch() {
		for (var direction : PhaseSwitchDirection.values()) {
			testPhaseSwitchEntry(direction,
					new PhaseSwitchAbility.Internal(),
					false);
		}
	}

	private void testPhaseSwitchEntry(PhaseSwitchDirection direction,
			PhaseSwitchAbility ability, boolean deferred) {
		final var clock = createDummyClock();
		final var sut = generateSingleSut(clock, 0, FunctionUtils::doNothing);
		final var ctrl = sut.ctrlSingle();
		final var chargePoint = sut.chargePoint();

		final boolean toSingle = direction == PhaseSwitchDirection.TO_SINGLE_PHASE;
		final var source = toSingle ? THREE_PHASE : SINGLE_PHASE;
		final var target = toSingle ? SINGLE_PHASE : THREE_PHASE;

		final var phaseSwitch = new ApplyPhaseSwitch(direction, ability,
				new ApplySetPoint.Ability.Watt(target,
						toSingle ? 1380 : 4140,
						toSingle ? 3680 : 11040));

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(source, 6, 16))
				.setPhaseSwitch(phaseSwitch)
				.build());

		final var charging = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(10)
				.build();

		chargePoint.withActivePower(toSingle ? 6900 : 2300);
		ctrl.apply(Mode.FORCE, charging);
		clock.leap(16, SECONDS);
		ctrl.apply(Mode.FORCE, charging);
		ctrl.apply(Mode.FORCE, charging);

		assertEquals(EvseSingleState.CHARGING, ctrl.getParams().state());
		assertEquals(10, chargePoint.getLastChargePointActions().applySetPoint().value());

		final var request = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(4140)
				.setPhaseSwitch(phaseSwitch)
				.build();

		ctrl.apply(Mode.FORCE, request);

		assertEquals(toSingle
				? EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE
				: EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE,
				ctrl.getParams().state());

		final var sent = chargePoint.getLastChargePointActions();

		if (deferred) {
			// The previous charging current must remain untouched on entry.
			assertEquals(10, sent.applySetPoint().value());
			assertNull(sent.phaseSwitch());
		} else {
			// Legacy drivers retain their original entry behaviour.
			assertEquals(0, sent.applySetPoint().value());
			assertEquals(direction, sent.phaseSwitch().direction());
		}
	}

	@Test
	void testAllocatedPowerForInitialStart() {
		for (var mode : Mode.values()) {
			final var clock = createDummyClock();
			final var sut = generateSingleSut(clock, 0, FunctionUtils::doNothing);
			final var ctrl = sut.ctrlSingle();
			final var chargePoint = sut.chargePoint();

			chargePoint.withChargePointAbilities(ChargePointAbilities.create()
					.setIsEvConnected(true)
					.setIsReadyForCharging(true)
					.setRequiresAllocatedPowerForStart(true)
					.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
							SINGLE_PHASE, 6, 16))
					.build());

			chargePoint.withActivePower(0);

			final var zero = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(0)
					.build();

			for (int i = 0; i < 5; i++) {
				ctrl.apply(mode, zero);
			}

			assertEquals(mode == Mode.ZERO
					? EvseSingleState.CHARGE_DISABLED
					: EvseSingleState.CHARGE_PAUSED,
					ctrl.getParams().state());

			assertEquals(0,
					chargePoint.getLastChargePointActions().applySetPoint().value());
		}
	}

	@Test
	void testAllocatedPowerForPositiveStart() {
		final var clock = createDummyClock();
		final var sut = generateSingleSut(clock, 0, FunctionUtils::doNothing);
		final var ctrl = sut.ctrlSingle();
		final var chargePoint = sut.chargePoint();

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setRequiresAllocatedPowerForStart(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
						SINGLE_PHASE, 6, 16))
				.build());

		final var charging = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(10)
				.build();

		chargePoint.withActivePower(2300);

		ctrl.apply(Mode.FORCE, charging);
		clock.leap(16, SECONDS);
		ctrl.apply(Mode.FORCE, charging);
		ctrl.apply(Mode.FORCE, charging);

		assertEquals(EvseSingleState.CHARGING, ctrl.getParams().state());
		assertEquals(10,
				chargePoint.getLastChargePointActions().applySetPoint().value());

		final var stop = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.build();

		ctrl.apply(Mode.ZERO, stop);

		assertEquals(EvseSingleState.CHARGE_DISABLED, ctrl.getParams().state());
		assertEquals(0,
				chargePoint.getLastChargePointActions().applySetPoint().value());
	}

	@Test
	void testAllocatedPowerAfterEvStop() {
		for (boolean disableAfterStop : new boolean[] {true, false}) {
			final var clock = createDummyClock();
			final var sut = generateSingleSut(clock, 0, FunctionUtils::doNothing);
			final var ctrl = sut.ctrlSingle();
			final var chargePoint = sut.chargePoint();

			chargePoint.withChargePointAbilities(ChargePointAbilities.create()
					.setIsEvConnected(true)
					.setIsReadyForCharging(true)
					.setRequiresAllocatedPowerForStart(true)
					.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
							SINGLE_PHASE, 6, 16))
					.build());

			final var charging = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(10)
					.build();

			final var minimum = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(6)
					.build();

			final var zero = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(0)
					.build();

			// Establish normal charging.
			chargePoint.withActivePower(2300);
			ctrl.apply(Mode.SURPLUS, charging);
			clock.leap(16, SECONDS);
			ctrl.apply(Mode.SURPLUS, charging);
			ctrl.apply(Mode.SURPLUS, charging);

			assertEquals(EvseSingleState.CHARGING, ctrl.getParams().state());

			// The EV stops consuming power despite a positive set-point.
			chargePoint.withActivePower(0);

			for (int i = 0; i < 305; i++) {
				clock.leap(1, SECONDS);
				ctrl.apply(Mode.SURPLUS, minimum);
			}

			assertEquals(EvseSingleState.FINISHED_EV_STOP, ctrl.getParams().state());
			assertEquals(6,
					chargePoint.getLastChargePointActions().applySetPoint().value());

			// No allocated power means no charging offer.
			ctrl.apply(disableAfterStop ? Mode.ZERO : Mode.SURPLUS, zero);

			assertEquals(disableAfterStop
					? EvseSingleState.CHARGE_DISABLED
					: EvseSingleState.CHARGE_PAUSED,
					ctrl.getParams().state());

			assertEquals(0,
					chargePoint.getLastChargePointActions().applySetPoint().value());

			if (!disableAfterStop) {
				// Surplus becomes available again.
				ctrl.apply(Mode.SURPLUS, minimum);

				assertEquals(EvseSingleState.CHARGE_RESUMING, ctrl.getParams().state());

				chargePoint.withActivePower(1380);

				for (int i = 0; i < 35; i++) {
					clock.leap(1, SECONDS);
					ctrl.apply(Mode.SURPLUS, minimum);
				}

				assertEquals(EvseSingleState.CHARGING, ctrl.getParams().state());
				assertEquals(6,
						chargePoint.getLastChargePointActions().applySetPoint().value());
			}
		}
	}
}
