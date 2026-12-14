package io.openems.edge.controller.evse.single.statemachine;

import static io.openems.common.test.TestUtils.createDummyClock;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.SINGLE_PHASE;
import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static io.openems.edge.controller.evse.TestUtils.generateSingleSut;
import static java.time.temporal.ChronoUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import io.openems.edge.controller.evse.single.ControllerEvseSingle;
import io.openems.edge.controller.evse.single.ControllerEvseSingleImpl;
import io.openems.edge.controller.evse.single.LogVerbosity;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointAbilities;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection;
import io.openems.edge.evse.api.common.ApplySetPoint;

class PhaseSwitchHandlerTest {

	@Test
	void testInternalToThreePhase() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BiConsumer<Integer, PhaseSwitchDirection> test = (setPoint, phaseSwitch) -> {
			var cpa = chargePoint.getLastChargePointActions();
			if (setPoint == null && phaseSwitch == null) {
				assertNull(cpa);
			} else {
				assertEquals(setPoint, Integer.valueOf(cpa.applySetPoint().value()));
				assertEquals(phaseSwitch, cpa.phaseSwitch() != null ? cpa.phaseSwitch().direction() : null);
			}
		};

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.build();
		ctrl.apply(mode, actions);

		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal())) //
				.build();
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		test.accept(6900, PhaseSwitchDirection.TO_THREE_PHASE);

		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase");
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);// extra needed because of new Entry state
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-0s");
		clock.leap(29, SECONDS);
		chargePoint.withActivePower(1380);
		ctrl.apply(mode, actions);
		test.accept(6900, PhaseSwitchDirection.TO_THREE_PHASE); // setpoint sent to chargepoint is 6900
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-29s");
		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(THREE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(4140) //
				.build();
		ctrl.apply(mode, actions);
		test.accept(6900, PhaseSwitchDirection.TO_THREE_PHASE); // setpoint sent to chargepoint is 6900
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-29s");
	}

	@Test
	void testInternalToThreePhaseKeepsSwitchWithOneShotAction() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());

		var actionsWithSwitch = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal())) //
				.build();
		ctrl.apply(mode, actionsWithSwitch);
		ctrl.apply(mode, actionsWithSwitch);

		var actionsWithoutSwitch = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.build();
		ctrl.apply(mode, actionsWithoutSwitch);
		ctrl.apply(mode, actionsWithoutSwitch);

		clock.leap(29, SECONDS);
		chargePoint.withActivePower(1380);
		ctrl.apply(mode, actionsWithoutSwitch);

		var cpa = chargePoint.getLastChargePointActions();
		assertEquals(Integer.valueOf(6900), Integer.valueOf(cpa.applySetPoint().value()));
		assertEquals(PhaseSwitchDirection.TO_THREE_PHASE,
				cpa.phaseSwitch() != null ? cpa.phaseSwitch().direction() : null);

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(THREE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_SINGLE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		var actionsAfterSwitch = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(4140) //
				.build();
		ctrl.apply(mode, actionsAfterSwitch);

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actionsAfterSwitch);
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
	}

	@Test
	void testInternalToThreePhaseRequiresAbilityChangeAndActivePower() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal())) //
				.build();

		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-0s");
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);// extra needed because of new Entry state
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-0s");

		clock.leap(29, SECONDS);
		chargePoint.withActivePower(0);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Zero|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-29s");

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(THREE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_SINGLE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(4140) //
				.build();

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Zero|Charging");

		chargePoint.withActivePower(1380);
		ctrl.apply(mode, actions);

		chargePoint.withActivePower(1380);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|EvNotConnected");
	}

	@Test
	void testInternalToSinglePhase() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BiConsumer<Integer, PhaseSwitchDirection> test = (setPoint, phaseSwitch) -> {
			var cpa = chargePoint.getLastChargePointActions();
			if (setPoint == null && phaseSwitch == null) {
				assertNull(cpa);
			} else {
				assertEquals(setPoint, Integer.valueOf(cpa.applySetPoint().value()));
				assertEquals(phaseSwitch, cpa.phaseSwitch() != null ? cpa.phaseSwitch().direction() : null);
			}
		};

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(THREE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_SINGLE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(4140) //
				.build();
		ctrl.apply(mode, actions);

		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(4140) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_SINGLE_PHASE, //
						new PhaseSwitchAbility.Internal())) //
				.build();

		ctrl.apply(mode, actions);

		ctrl.apply(mode, actions);
		test.accept(2300, PhaseSwitchDirection.TO_SINGLE_PHASE); //

		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToSinglePhase");
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions); //
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToSinglePhase-PhaseSwitchInternal-DeadTime-0s");

		clock.leap(29, SECONDS);
		chargePoint.withActivePower(4140);
		ctrl.apply(mode, actions);
		test.accept(2300, PhaseSwitchDirection.TO_SINGLE_PHASE); //
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToSinglePhase-PhaseSwitchInternal-DeadTime-29s");

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(1380) //
				.build();
		ctrl.apply(mode, actions);
		test.accept(2300, null); //
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToSinglePhase-PhaseSwitchInternal-DeadTime-29s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
	}

	@Test
	void testToThreePhase() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BiConsumer<Integer, PhaseSwitchDirection> test = (setPoint, phaseSwitch) -> {
			var cpa = chargePoint.getLastChargePointActions();
			if (setPoint == null && phaseSwitch == null) {
				assertNull(cpa);
			} else {
				assertEquals(setPoint, Integer.valueOf(cpa.applySetPoint().value()));
				assertEquals(phaseSwitch, cpa.phaseSwitch() != null ? cpa.phaseSwitch().direction() : null);
			}
		};

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(SINGLE_PHASE, 6, 16)) //
				.setPhaseSwitchManual(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.build();
		ctrl.apply(mode, actions);

		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.setPhaseSwitchManual(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build();

		ctrl.apply(mode, actions);
		test.accept(6, PhaseSwitchDirection.TO_THREE_PHASE);

		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase");
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-DeadTime-0s");
		ctrl.apply(mode, actions);

		clock.leap(29, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(0, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-DeadTime-29s");

		clock.leap(1, SECONDS);
		chargePoint.withActivePower(null);
		ctrl.apply(mode, actions);
		test.accept(0, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-PredicateFalse-30s");

		clock.leap(1, SECONDS);
		chargePoint.withActivePower(100); //
		ctrl.apply(mode, actions);
		test.accept(0, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-PredicateFalse-31s");

		clock.leap(1, SECONDS);
		chargePoint.withActivePower(99); //
		ctrl.apply(mode, actions);
		test.accept(0, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-PredicateTrue-32s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(0, PhaseSwitchDirection.TO_THREE_PHASE); //
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchManual-DeadTime-1s");

		clock.leap(28, SECONDS);
		chargePoint.withActivePower(0); //
		ctrl.apply(mode, actions);
		test.accept(0, PhaseSwitchDirection.TO_THREE_PHASE);
		assertDebugLog(ctrl, "Mode:Zero|PhaseSwitchToThreePhase-PhaseSwitchManual-DeadTime-29s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(0, PhaseSwitchDirection.TO_THREE_PHASE);
		assertDebugLog(ctrl, "Mode:Zero|PhaseSwitchToThreePhase-PhaseSwitchManual-PredicateFalse-30s");

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(THREE_PHASE, 6, 32)) //
				.build());
		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.build();

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(0, PhaseSwitchDirection.TO_THREE_PHASE);
		assertDebugLog(ctrl, "Mode:Zero|PhaseSwitchToThreePhase-PhaseSwitchManual-PredicateTrue-31s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(6, null); // Restart charging
		assertDebugLog(ctrl, "Mode:Zero|PhaseSwitchToThreePhase-StartCharge-DeadTime-1s");

		clock.leap(29, SECONDS);
		chargePoint.withActivePower(1); // Non-Zero
		ctrl.apply(mode, actions);
		test.accept(6, null); // Restart charging
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
	}

	@Test
	void testToThreePhaseWithoutZeroSetPoint() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BiConsumer<Integer, PhaseSwitchDirection> test = (setPoint, phaseSwitch) -> {
			var cpa = chargePoint.getLastChargePointActions();
			if (setPoint == null && phaseSwitch == null) {
				assertNull(cpa);
			} else {
				assertEquals(setPoint, Integer.valueOf(cpa.applySetPoint().value()));
				assertEquals(phaseSwitch, cpa.phaseSwitch() != null ? cpa.phaseSwitch().direction() : null);
			}
		};

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(SINGLE_PHASE, 6, 16)) //
				.setPhaseSwitchManualWithoutZeroSetPoint(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.setPhaseSwitchManualWithoutZeroSetPoint(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build();

		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-EnsureCharge-DeadTime-0s");
		test.accept(6, null);

		clock.leap(29, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(6, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-EnsureCharge-DeadTime-29s");

		clock.leap(1, SECONDS);
		chargePoint.withActivePower(101);
		ctrl.apply(mode, actions);
		test.accept(6, null);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-EnsureCharge-PredicateTrue-30s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		test.accept(25, PhaseSwitchDirection.TO_THREE_PHASE);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchManualWithoutZero-PredicateFalse-1s");

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(THREE_PHASE, 6, 32)) //
				.build());
		actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.build();
		ctrl.apply(mode, actions);
		test.accept(25, null);
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
	}

	@Test
	void testInternalTimeout() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BooleanSupplier phaseSwitchFailed = () -> (boolean) ctrl
				.channel(ControllerEvseSingle.ChannelId.PHASE_SWITCH_FAILED).getNextValue().get();

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680)) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal()))
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInWatt(2300) //
				.setPhaseSwitch(new ApplyPhaseSwitch(PhaseSwitchDirection.TO_THREE_PHASE, //
						new PhaseSwitchAbility.Internal())) //
				.build();

		chargePoint.withActivePower(1380);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-0s");

		clock.leap(29, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-DeadTime-29s");
		assertFalse(phaseSwitchFailed.getAsBoolean());

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		// Phase has not switched yet -> PREDICATE_FALSE
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-PredicateFalse-30s");

		clock.leap(569, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-PhaseSwitchInternal-PredicateFalse-599s");
		assertFalse(phaseSwitchFailed.getAsBoolean());

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
		assertTrue(phaseSwitchFailed.getAsBoolean());
	}

	@Test
	void testTimeout() throws IllegalArgumentException {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0, config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();
		final BooleanSupplier phaseSwitchFailed = () -> (boolean) ctrl
				.channel(ControllerEvseSingle.ChannelId.PHASE_SWITCH_FAILED).getNextValue().get();

		chargePoint.withChargePointAbilities(ChargePointAbilities.create() //
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(SINGLE_PHASE, 6, 16)) //
				.setPhaseSwitchManual(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build());
		var actions = ChargePointActions.from(chargePoint.getChargePointAbilities()) //
				.setApplySetPointInAmpere(25) //
				.setPhaseSwitchManual(PhaseSwitchDirection.TO_THREE_PHASE) //
				.build();

		chargePoint.withActivePower(1234);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-DeadTime-0s");

		clock.leap(29, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-DeadTime-29s");

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-PredicateFalse-30s");

		clock.leap(569, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|PhaseSwitchToThreePhase-StopCharge-PredicateFalse-599s");
		assertFalse(phaseSwitchFailed.getAsBoolean());

		clock.leap(1, SECONDS);
		ctrl.apply(mode, actions);
		assertDebugLog(ctrl, "Mode:Minimum|Charging");
		assertTrue(phaseSwitchFailed.getAsBoolean());
	}


	@Test
	void testDirectPhaseSwitchFromStandstill() {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0,
				config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();

		final var phaseSwitch = new ApplyPhaseSwitch(
				PhaseSwitchDirection.TO_SINGLE_PHASE,
				new PhaseSwitchAbility.ManualWithoutZeroSetPoint(false),
				new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680));

		chargePoint.withActivePower(0);
		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(THREE_PHASE, 6, 16))
				.setPhaseSwitch(phaseSwitch)
				.build());

		var idle = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.build();

		for (int i = 0; i < 5; i++) {
			ctrl.apply(mode, idle);
		}

		chargePoint.withActivePower(4140);
		clock.leap(16, SECONDS);
		ctrl.apply(mode, idle);
		chargePoint.withActivePower(0);
		ctrl.apply(mode, idle);

		var request = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitch(phaseSwitch)
				.build();

		for (int i = 0; i < 5; i++) {
			ctrl.apply(mode, request);
		}

		var sent = chargePoint.getLastChargePointActions();
		assertEquals(6, sent.applySetPoint().value());
		assertEquals(PhaseSwitchDirection.TO_SINGLE_PHASE,
				sent.phaseSwitch().direction());

		chargePoint.withPhaseSwitchPending(true);
		clock.leap(10, SECONDS);

		ctrl.apply(mode, idle);

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(SINGLE_PHASE, 6, 16))
				.build());

		var normal = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(16)
				.build();

		clock.leap(10, SECONDS);
		ctrl.apply(mode, normal);

		assertTrue(ctrl.debugLog().contains("PhaseSwitchToSinglePhase"));
		assertEquals(6, chargePoint.getLastChargePointActions().applySetPoint().value());

		chargePoint.withPhaseSwitchPending(false);
		chargePoint.withActivePower(1380);
		clock.leap(5, SECONDS);

		ctrl.apply(mode, normal);
		ctrl.apply(mode, normal);

		assertDebugLog(ctrl, "Mode:Minimum|Charging");
		assertEquals(16, chargePoint.getLastChargePointActions().applySetPoint().value());
		assertNull(chargePoint.getLastChargePointActions().phaseSwitch());
	}

	@Test
	void testDirectPhaseSwitchWithTransitionPowerBudget() {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0,
				config -> config.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var mode = ctrl.getParams().mode();
		final var chargePoint = singleSut.chargePoint();

		final var phaseSwitch = new ApplyPhaseSwitch(
				PhaseSwitchDirection.TO_SINGLE_PHASE,
				new PhaseSwitchAbility.ManualWithoutZeroSetPoint(false, true),
				new ApplySetPoint.Ability.Watt(SINGLE_PHASE, 1380, 3680));

		chargePoint.withActivePower(0);
		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(THREE_PHASE, 6, 16))
				.setPhaseSwitch(phaseSwitch)
				.build());

		var idle = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.build();

		for (int i = 0; i < 5; i++) {
			ctrl.apply(mode, idle);
		}

		chargePoint.withActivePower(4140);
		clock.leap(16, SECONDS);
		ctrl.apply(mode, idle);
		chargePoint.withActivePower(0);
		ctrl.apply(mode, idle);

		assertFalse(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());

		var request = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(4140)
				.setPhaseSwitch(phaseSwitch)
				.build();

		for (int i = 0; i < 5; i++) {
			ctrl.apply(mode, request);
		}

		var sent = chargePoint.getLastChargePointActions();
		assertEquals(6, sent.applySetPoint().value());
		assertEquals(PhaseSwitchDirection.TO_SINGLE_PHASE,
				sent.phaseSwitch().direction());

		assertEquals(4140, sent.phaseSwitchPowerBudgetInWatt());
		assertTrue(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());

		chargePoint.withPhaseSwitchPending(true);

		// Fresh allocation on every cycle, including loss and recovery.
		for (int budget : new int[] {4140, 0, 4139, 4140, 0, 4140}) {
			clock.leap(10, SECONDS);

			var pendingActions = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(0)
					.setPhaseSwitchPowerBudgetInWatt(budget)
					.build();

			ctrl.apply(mode, pendingActions);

			var actual = chargePoint.getLastChargePointActions();

			assertEquals(budget >= 4140 ? 6 : 0,
					actual.applySetPoint().value());
			assertEquals(budget, actual.phaseSwitchPowerBudgetInWatt());
			assertNull(actual.phaseSwitch());
			assertTrue(ctrl.debugLog().contains("PhaseSwitchToSinglePhase"));
			assertTrue(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());
		}

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(SINGLE_PHASE, 6, 16))
				.build());

		// Physical target phase reached, but not yet confirmed by the driver.
		for (int budget : new int[] {0, 4140, 0, 4140}) {
			clock.leap(10, SECONDS);

			var pendingActions = ChargePointActions.from(chargePoint.getChargePointAbilities())
					.setApplySetPointInAmpere(0)
					.setPhaseSwitchPowerBudgetInWatt(budget)
					.build();

			ctrl.apply(mode, pendingActions);

			var actual = chargePoint.getLastChargePointActions();

			assertEquals(budget > 0 ? 6 : 0,
					actual.applySetPoint().value());
			assertNull(actual.phaseSwitch());
			assertTrue(ctrl.debugLog().contains("PhaseSwitchToSinglePhase"));
			assertTrue(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());
		}

		var normal = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(16)
				.build();

		chargePoint.withPhaseSwitchPending(false);
		chargePoint.withActivePower(1380);
		clock.leap(5, SECONDS);

		// The confirmation cycle still carries the reserved allocation.
		var confirmation = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(4140)
				.build();

		var beforeConfirmation = chargePoint.getLastChargePointActions();
		assertEquals(6, beforeConfirmation.applySetPoint().value());

		ctrl.apply(mode, confirmation);

		assertDebugLog(ctrl, "Mode:Minimum|Charging");
		assertFalse(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());

		// No new command may be sent during the confirmation cycle.
		assertSame(beforeConfirmation, chargePoint.getLastChargePointActions());
		assertEquals(6, chargePoint.getLastChargePointActions().applySetPoint().value());

		// Regular allocation resumes in the next cycle.
		ctrl.apply(mode, normal);

		assertDebugLog(ctrl, "Mode:Minimum|Charging");
		assertEquals(16, chargePoint.getLastChargePointActions().applySetPoint().value());
		assertNull(chargePoint.getLastChargePointActions().phaseSwitch());
	}

	@org.junit.jupiter.params.ParameterizedTest
	@org.junit.jupiter.params.provider.CsvSource({
			"TO_SINGLE_PHASE, 4140, true, NORMAL",
			"TO_SINGLE_PHASE, 1380, true, NORMAL",
			"TO_SINGLE_PHASE, 1379, false, NORMAL",
			"TO_THREE_PHASE, 4140, true, NORMAL",
			"TO_THREE_PHASE, 4139, false, NORMAL",
			"TO_THREE_PHASE, 0, false, NORMAL",
			"TO_SINGLE_PHASE, 4140, false, ZERO",
			"TO_THREE_PHASE, 4140, false, ZERO",
			"TO_SINGLE_PHASE, 4140, false, SESSION_LIMIT",
			"TO_THREE_PHASE, 4140, false, SESSION_LIMIT",
			"TO_SINGLE_PHASE, 4140, false, LEGACY",
			"TO_THREE_PHASE, 4140, false, LEGACY"
	})
	void testDirectPhaseSwitchConfirmation(
			PhaseSwitchDirection direction, int budget, boolean keepCurrent,
			String scenario) throws Exception {
		final var clock = createDummyClock();
		final var singleSut = generateSingleSut(clock, 0,
				config -> config
						.setManualEnergySessionLimit(1500)
						.setLogVerbosity(LogVerbosity.DEBUG_LOG));
		final var ctrl = singleSut.ctrlSingle();
		final var chargePoint = singleSut.chargePoint();
		final var mode = io.openems.edge.controller.evse.single.Mode.FORCE;

		final boolean toSingle = direction == PhaseSwitchDirection.TO_SINGLE_PHASE;
		final var source = toSingle ? THREE_PHASE : SINGLE_PHASE;
		final var target = toSingle ? SINGLE_PHASE : THREE_PHASE;

		final var phaseSwitch = new ApplyPhaseSwitch(
				direction,
				new PhaseSwitchAbility.ManualWithoutZeroSetPoint(
						false, !"LEGACY".equals(scenario)),
				new ApplySetPoint.Ability.Watt(target,
						toSingle ? 1380 : 4140,
						toSingle ? 3680 : 11040));

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(source, 6, 16))
				.setPhaseSwitch(phaseSwitch)
				.build());

		var normal = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(10)
				.build();

		chargePoint.withActivePower(toSingle ? 6900 : 2300);
		ctrl.apply(mode, normal);
		clock.leap(16, SECONDS);
		ctrl.apply(mode, normal);
		ctrl.apply(mode, normal);

		assertDebugLog(ctrl, "Mode:Force|Charging");

		var request = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(4140)
				.setPhaseSwitch(phaseSwitch)
				.build();

		for (int i = 0; i < 5; i++) {
			ctrl.apply(mode, request);
		}

		assertEquals(6, chargePoint.getLastChargePointActions().applySetPoint().value());
		assertEquals(!"LEGACY".equals(scenario),
				ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());

		chargePoint.withPhaseSwitchPending(true);

		var pending = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(4140)
				.build();

		ctrl.apply(mode, pending);

		var beforeConfirmation = chargePoint.getLastChargePointActions();
		assertEquals(6, beforeConfirmation.applySetPoint().value());
		assertNull(beforeConfirmation.phaseSwitch());

		chargePoint.withChargePointAbilities(ChargePointAbilities.create()
				.setIsEvConnected(true)
				.setIsReadyForCharging(true)
				.setApplySetPoint(new ApplySetPoint.Ability.Ampere(target, 6, 16))
				.build());

		chargePoint.withPhaseSwitchPending(false);
		chargePoint.withActivePower(toSingle ? 1380 : 4140);

		var confirmation = ChargePointActions.from(chargePoint.getChargePointAbilities())
				.setApplySetPointInAmpere(0)
				.setPhaseSwitchPowerBudgetInWatt(budget)
				.build();

		if ("SESSION_LIMIT".equals(scenario)) {
			singleSut.test().next(
					new io.openems.edge.common.test.AbstractComponentTest.TestCase()
							.input(ctrl.id(), ControllerEvseSingle.ChannelId.SESSION_ENERGY, 1500));
		}

		if ("ZERO".equals(scenario)) {
			ctrl.apply(io.openems.edge.controller.evse.single.Mode.ZERO, confirmation);
		} else {
			ctrl.apply(mode, confirmation);
		}

		final var expectedState = switch (scenario) {
		case "ZERO" -> io.openems.edge.controller.evse.single.EvseSingleState.CHARGE_DISABLED;
		case "SESSION_LIMIT" -> io.openems.edge.controller.evse.single.EvseSingleState.FINISHED_ENERGY_SESSION_LIMIT;
		default -> io.openems.edge.controller.evse.single.EvseSingleState.CHARGING;
		};

		assertEquals(expectedState, ctrl.getParams().state());
		assertFalse(ctrl.getParams().pendingPhaseSwitchRequiresTransitionPower());

		var actual = chargePoint.getLastChargePointActions();

		if (keepCurrent) {
			assertSame(beforeConfirmation, actual);
			assertEquals(6, actual.applySetPoint().value());
		} else {
			org.junit.jupiter.api.Assertions.assertNotSame(beforeConfirmation, actual);
			assertEquals(0, actual.applySetPoint().value());
		}

		assertNull(actual.phaseSwitch());

		if ("ZERO".equals(scenario) || "SESSION_LIMIT".equals(scenario)) {
			assertEquals(0, actual.phaseSwitchPowerBudgetInWatt());
		}

		singleSut.test().deactivate();
	}

	private static void assertDebugLog(ControllerEvseSingleImpl ctrl, String string) {
		ctrl.channel(ControllerEvseSingle.ChannelId.ACTUAL_MODE).nextProcessImage();
		var actual = ctrl.debugLog();
		assertEquals(string, actual);
	}
}
