package io.openems.edge.controller.evse.cluster.powerdistribute;

import static io.openems.common.utils.FunctionUtils.doNothing;
import static io.openems.edge.common.channel.ChannelUtils.setValue;
import static io.openems.edge.controller.evse.cluster.LogVerbosity.TRACE;
import static io.openems.edge.controller.evse.single.PhaseSwitching.AUTOMATIC_SINGLE_TO_THREE_PHASE_SWITCH_POWER;
import static io.openems.edge.controller.evse.single.PhaseSwitching.AUTOMATIC_THREE_TO_SINGLE_PHASE_SWITCH_POWER;
import static io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection.TO_SINGLE_PHASE;
import static io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection.TO_THREE_PHASE;
import static io.openems.edge.evse.api.common.ApplySetPoint.Ability.EMPTY_APPLY_SET_POINT_ABILITY;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.common.type.Phase;
import io.openems.edge.controller.evse.cluster.LogVerbosity;
import io.openems.edge.controller.evse.single.ControllerEvseSingle;
import io.openems.edge.controller.evse.single.EvseSingleState;
import io.openems.edge.controller.evse.single.Params;
import io.openems.edge.controller.evse.single.PhaseSwitching;
import io.openems.edge.controller.evse.single.Types;
import io.openems.edge.evse.api.chargepoint.Profile;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch;

public record EvsePowerDistributionApplyHandler(PowerDistributionResult powerDistributionResult,
		ControllerEvseSingle ctrl, Instant now, Profile.ChargePointActions.Builder actionsBuilder,
		LogVerbosity logVerbosity) {

	private static Logger log = LoggerFactory.getLogger(EvsePowerDistributionApplyHandler.class);

	/**
	 * Window in which the automatic phase switch threshold must be met to trigger a
	 * phase switch. This is to prevent oscillation between single- and three-phase
	 * switching. For this duration the 90avg for the
	 * setPointInWattWithoutPhaseLimitation is checked.
	 */
	private static final Duration AUTOMATIC_PROBABLE_PHASE_SWITCH_WINDOW = Duration.ofSeconds(20);
	private static final Duration AUTOMATIC_THREE_TO_SINGLE_PHASE_SWITCH_MIN_DURATION = Duration.ofSeconds(19);
	/**
	 * Delay for the EpochSecond probable phase switch evaluation. If a probable
	 * phase switch is detected the next switch is set to now plus this Duration.
	 */
	private static final Duration AUTOMATIC_PROBABLE_PHASE_SWITCH_DELAY = Duration.ofSeconds(100);

	/**
	 * If the charging station is currently in 3-phase state and we could start
	 * charging with 1-phase, this method applies a phase switch to 1-phase to start
	 * charging.
	 * 
	 * @param canStartCharging Predicate that calculates if it's okay to start
	 *                         charging now
	 */
	static boolean isTransitionPowerStartState(EvseSingleState state) {
		return state == EvseSingleState.CHARGE_PAUSED
				|| state == EvseSingleState.EV_CONNECTED
                || state == EvseSingleState.CHARGE_DISABLED;
	}

	public ApplyPhaseSwitch.PhaseSwitchDirection determineTransitionPowerSwitch(
			Predicate<Params> canStartPreferredPhase) {
		final var params = this.params();
		final var mode = this.powerDistributionResult.params().mode();
		final var ability = params.combinedAbilities().phaseSwitch();

		if (mode == io.openems.edge.controller.evse.single.Mode.ZERO
				|| ability == null
				|| !(ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct)
				|| !direct.requiresTransitionPower()
				|| direct.requiresActiveCharging()
				|| !params.canCurrentlyDoPhaseSwitch()
				|| ability.direction() == null
				|| ability.oppositePhaseApplySetPoint() == null
				|| ability.oppositePhaseApplySetPoint().min() <= 0
				|| !this.canApplyPhaseSwitchIfDirectionMatches(ability.direction())) {
			return null;
		}

		if (params.phaseSwitching() == PhaseSwitching.DISABLE) {
			return null;
		}

		if (params.phaseSwitching() == PhaseSwitching.FORCE_SINGLE_PHASE) {
			return ability.direction() == TO_SINGLE_PHASE ? TO_SINGLE_PHASE : null;
		}

		if (params.phaseSwitching() == PhaseSwitching.FORCE_THREE_PHASE) {
			return ability.direction() == TO_THREE_PHASE ? TO_THREE_PHASE : null;
		}

		if (isTransitionPowerStartState(params.state())) {
			return this.canStartWithPreferredPhase(canStartPreferredPhase)
					? ability.direction() : null;
		}

		if (params.state() != EvseSingleState.CHARGING
				|| this.powerDistributionResult.idealSetPointInWatt() <= 0
				|| params.history().hasActiveAutomaticPhaseSwitchCooldown(this.now())) {
			return null;
		}

		if (mode == io.openems.edge.controller.evse.single.Mode.FORCE) {
			return ability.direction() == TO_THREE_PHASE ? TO_THREE_PHASE : null;
		}

		return switch (ability.direction()) {
		case TO_THREE_PHASE ->
			this.evaluateAutomaticSingleToThreePhaseSwitch().shouldSwitch()
					? TO_THREE_PHASE : null;
		case TO_SINGLE_PHASE ->
			this.evaluateAutomaticThreeToSinglePhaseSwitch().shouldSwitch()
					? TO_SINGLE_PHASE : null;
		};
	}

	public boolean canStartWithPreferredPhase(
			Predicate<Params> canStartPreferredPhase) {
		final var mode = this.powerDistributionResult.params().mode();
		final var ability = this.params().combinedAbilities().phaseSwitch();

		if (mode == io.openems.edge.controller.evse.single.Mode.ZERO
				|| this.params().phaseSwitching() != PhaseSwitching.AUTOMATIC
				|| ability == null
				|| !(ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct)
				|| direct.requiresActiveCharging()
				|| !(this.params().state() == EvseSingleState.CHARGE_PAUSED
						|| (direct.requiresTransitionPower()
								&& isTransitionPowerStartState(this.params().state())))) {
			return false;
		}

		final var target = mode.isSurplusOrMinimum()
				? TO_SINGLE_PHASE : TO_THREE_PHASE;

		if (!this.params().canCurrentlyDoPhaseSwitch()
				|| !this.canApplyPhaseSwitchIfDirectionMatches(target)) {
			return false;
		}

		final var opposite = ability.oppositePhaseApplySetPoint();
		if (opposite == null || opposite.min() <= 0
				|| this.powerDistributionResult.idealSetPointInWatt() < opposite.min()) {
			return false;
		}

		return mode != io.openems.edge.controller.evse.single.Mode.SURPLUS
				|| canStartPreferredPhase.test(this.params());
	}

	public void startChargeWithPhaseChangeIfRequired(
            Predicate<Params> canStartCharging,
            Predicate<Params> canStartPreferredPhase) {

        final var mode = this.powerDistributionResult.params().mode();
        final var ability = this.params().combinedAbilities().phaseSwitch();

        if (ability != null
                && ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint transition
                && transition.requiresTransitionPower()) {

            if (this.params().phaseSwitching() == PhaseSwitching.AUTOMATIC
                    && isTransitionPowerStartState(this.params().state())
                    && mode != io.openems.edge.controller.evse.single.Mode.ZERO) {

                final var target = mode.isSurplusOrMinimum()
                        ? TO_SINGLE_PHASE : TO_THREE_PHASE;

                if (ability.direction() == target) {
                    this.actionsBuilder.setApplyZeroSetPoint();
                }
            }

            return;
        }

        if (this.params().phaseSwitching() == PhaseSwitching.AUTOMATIC
                && this.params().state() == EvseSingleState.CHARGE_PAUSED
                && ability != null
                && ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct
                && !direct.requiresActiveCharging()) {

            if (mode == io.openems.edge.controller.evse.single.Mode.ZERO) {
                return;
            }

            final var target = mode.isSurplusOrMinimum()
                    ? TO_SINGLE_PHASE : TO_THREE_PHASE;

            if (ability.direction() == target) {
                this.actionsBuilder.setApplyZeroSetPoint();
                this.actionsBuilder.setPhaseSwitch(null);

                if (!this.canStartWithPreferredPhase(canStartPreferredPhase)) {
                    return;
                }

                this.applyAutoPhaseSwitchIfDirectionMatches(target);
                return;
            }

            this.actionsBuilder.setPhaseSwitch(null);
            return;
        }

		if (!this.params().canCurrentlyDoPhaseSwitch() || this.params().phaseSwitching() != PhaseSwitching.AUTOMATIC) {
			return;
		}
		if (this.powerDistributionResult.params().params().state() != EvseSingleState.CHARGE_PAUSED) {
			return;
		}
		if (this.powerDistributionResult.setPointInWatt() != 0) {
			// We can charge already
			return;
		}
		if (this.powerDistributionResult.idealSetPointInWatt() == 0) {
			// We can not charge anyway
			return;
		}
		if (!canStartCharging.test(this.powerDistributionResult.params().params())) {
			// We are not allowed to start charging yet
			return;
		}

		this.logTrace("Initiate phase switch to start charging");
		this.applyAutoPhaseSwitchIfDirectionMatches(TO_SINGLE_PHASE);
	}

	/**
	 * Applies actions to actionsBuilder.
	 */
	 private void logTransitionDiagnostic() {
		 this.logTrace("Transition diagnostic: "
				+ "state=" + this.params().state()
				+ ", mode=" + this.params().mode()
				+ ", setPoint=" + this.powerDistributionResult.setPointInWatt()
				+ ", idealSetPoint=" + this.powerDistributionResult.idealSetPointInWatt()
				+ ", budget=" + this.powerDistributionResult.phaseSwitchPowerBudgetInWatt()
				+ ", reserved=" + this.powerDistributionResult.phaseSwitchReservedPowerInWatt()
				+ ", phaseAbility=" + this.params().combinedAbilities().phaseSwitch());
	 }
	public void applyActions() {
		this.logTransitionDiagnostic();

		this.applyPhaseSwitch();
		this.actionsBuilder.setCorrectApplySetPointByWatt(this.powerDistributionResult.setPointInWatt());
		this.actionsBuilder.setIdealSetPointInWatt(this.powerDistributionResult.idealSetPointInWatt());
		this.actionsBuilder.setPhaseSwitchPowerBudgetInWatt(
				this.powerDistributionResult.phaseSwitchPowerBudgetInWatt());
	}

	private void applyPhaseSwitch() {
		this.cleanupOutdatedProbablePhaseSwitchTimestamp();

		final var ability = this.params().combinedAbilities().phaseSwitch();

		if (ability != null
				&& ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct
				&& direct.requiresTransitionPower()) {

			final var state = this.params().state();

			if (state == EvseSingleState.PHASE_SWITCH_TO_SINGLE_PHASE
					|| state == EvseSingleState.PHASE_SWITCH_TO_THREE_PHASE) {
				return;
			}

			if (this.powerDistributionResult.phaseSwitchPowerBudgetInWatt() <= 0
					|| this.powerDistributionResult.phaseSwitchReservedPowerInWatt() <= 0) {
				return;
			}

			final var target = this.determineTransitionPowerSwitch(p -> true);
			if (target == null) {
				return;
			}

			if (this.params().phaseSwitching() == PhaseSwitching.AUTOMATIC) {
				this.applyAutoPhaseSwitchIfDirectionMatches(target);
			} else {
				this.applyPhaseSwitchIfDirectionMatches(target);
			}
			return;
		}

		if (this.powerDistributionResult.setPointInWatt() == 0) {
			return;
		}
		if (!this.params().canCurrentlyDoPhaseSwitch()) {
			return;
		}

		switch (this.params().phaseSwitching()) {
		case FORCE_SINGLE_PHASE ->
			this.applyPhaseSwitchIfDirectionMatches(ApplyPhaseSwitch.PhaseSwitchDirection.TO_SINGLE_PHASE);
		case FORCE_THREE_PHASE ->
			this.applyPhaseSwitchIfDirectionMatches(ApplyPhaseSwitch.PhaseSwitchDirection.TO_THREE_PHASE);
		case AUTOMATIC -> this.applyAutoPhaseSwitch();
		case DISABLE -> doNothing();
		}
	}

	private void applyAutoPhaseSwitch() {
		if (this.powerDistributionResult.idealSetPointInWatt() == 0) {
			return;
		}
		if (this.params().history().isAutomaticPhaseSwitchInCooldown(this.now())) {
			return;
		}

		final var phaseSwitchAbility = this.params().combinedAbilities().phaseSwitch();
		if (phaseSwitchAbility == null //
				|| !phaseSwitchAbility.currentlyAvailable() //
				|| phaseSwitchAbility.direction() == null //
				|| phaseSwitchAbility.oppositePhaseApplySetPoint() == null //
				|| phaseSwitchAbility.oppositePhaseApplySetPoint().equals(EMPTY_APPLY_SET_POINT_ABILITY)) {
			return;
		}

		if (phaseSwitchAbility.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct
                && !direct.requiresActiveCharging()
                && this.powerDistributionResult.params().mode()
                        == io.openems.edge.controller.evse.single.Mode.FORCE) {
            this.applyAutoPhaseSwitchIfDirectionMatches(TO_THREE_PHASE);
            return;
        }

        switch (phaseSwitchAbility.direction()) {
		case TO_THREE_PHASE -> {
			var singleToThreeEvaluation = this.handleAutomaticSingleToThreePhaseSwitch();
			this.logAutomaticPhaseSwitchSummary(Phase.SingleOrThreePhase.THREE_PHASE, phaseSwitchAbility,
					singleToThreeEvaluation, null, null, false);
		}
		case TO_SINGLE_PHASE -> {
			final var threeToSingleResult = this.handleAutomaticThreeToSinglePhaseSwitch();
			this.logAutomaticPhaseSwitchSummary(Phase.SingleOrThreePhase.SINGLE_PHASE, phaseSwitchAbility, null,
					threeToSingleResult.evaluation, threeToSingleResult.singlePhaseFeasibilityEvaluation,
					threeToSingleResult.singlePhaseFeasibleInRecentWindow);
		}
		}
	}

	private boolean canApplyPhaseSwitchIfDirectionMatches(
			ApplyPhaseSwitch.PhaseSwitchDirection targetDirection) {
		final var phaseSwitchAbility = this.params().combinedAbilities().phaseSwitch();
		final var shouldBeCurrentPhase = targetDirection.getTargetPhase().getOppositePhase();

		return phaseSwitchAbility != null
				&& phaseSwitchAbility.currentlyAvailable()
				&& phaseSwitchAbility.direction() == targetDirection
				&& this.params().combinedAbilities().applySetPoint().phase() == shouldBeCurrentPhase;
	}

	private boolean applyPhaseSwitchIfDirectionMatches(
			ApplyPhaseSwitch.PhaseSwitchDirection targetDirection) {
		if (!this.canApplyPhaseSwitchIfDirectionMatches(targetDirection)) {
			return false;
		}

		final var ability = this.params().combinedAbilities().phaseSwitch();
		if (ability.ability() instanceof ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint direct
				&& direct.requiresTransitionPower()
				&& this.powerDistributionResult.phaseSwitchPowerBudgetInWatt() <= 0) {
			return false;
		}

		this.actionsBuilder.setPhaseSwitch(ability);
		this.logTrace("Force switch to " + targetDirection.name() + " phase");
		setValue(this.ctrl, ControllerEvseSingle.ChannelId.PROBABLE_NEXT_PHASE_SWITCH_EPOCH_SECONDS, null);
		return true;
	}

	private void applyAutoPhaseSwitchIfDirectionMatches(ApplyPhaseSwitch.PhaseSwitchDirection targetDirection) {
		if (this.applyPhaseSwitchIfDirectionMatches(targetDirection)) {
			this.params().history().setAutomaticPhaseSwitchCooldown(this.now());
		}
	}

	private Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluateAutomaticSingleToThreePhaseSwitch() {
		return this.params().history()
				.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(this.now(),
						this.powerDistributionResult.idealSetPointInWatt(),
						AUTOMATIC_SINGLE_TO_THREE_PHASE_SWITCH_POWER,
						Types.History.AutomaticPhaseSwitchThresholdDirection.ABOVE);
	}

	private Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation handleAutomaticSingleToThreePhaseSwitch() {
		final var singleToThreeEvaluation = this.evaluateAutomaticSingleToThreePhaseSwitch();

		final var shortWindowEvaluation = this.params().history()
				.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitationForWindow(this.now(),
						AUTOMATIC_SINGLE_TO_THREE_PHASE_SWITCH_POWER,
						Types.History.AutomaticPhaseSwitchThresholdDirection.ABOVE,
						AUTOMATIC_PROBABLE_PHASE_SWITCH_WINDOW, this.powerDistributionResult.idealSetPointInWatt());

		if (singleToThreeEvaluation.shouldSwitch()) {
			this.setProbableNextPhaseSwitchEpochSecondsIfUnset(shortWindowEvaluation);
			this.applyAutoPhaseSwitchIfDirectionMatches(TO_THREE_PHASE);
		}
		return singleToThreeEvaluation;
	}

	private ThreeToSinglePhaseSwitchResult evaluateAutomaticThreeToSinglePhaseSwitch() {
		final var threeToSingleEvaluation = this.params().history()
				.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(this.now(),
						this.powerDistributionResult.idealSetPointInWatt(),
						AUTOMATIC_THREE_TO_SINGLE_PHASE_SWITCH_POWER,
						Types.History.AutomaticPhaseSwitchThresholdDirection.BELOW);

		final var shortWindowEvaluation = this.params().history()
				.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitationForWindow(this.now(),
						AUTOMATIC_THREE_TO_SINGLE_PHASE_SWITCH_POWER,
						Types.History.AutomaticPhaseSwitchThresholdDirection.BELOW,
						AUTOMATIC_PROBABLE_PHASE_SWITCH_WINDOW, this.powerDistributionResult.idealSetPointInWatt());

		final var singlePhaseSetPoint = this.params().combinedAbilities().phaseSwitch().oppositePhaseApplySetPoint();
		final var singlePhaseMinInWatt = singlePhaseSetPoint.toPower(singlePhaseSetPoint.min());

		final var singlePhaseFeasibilityEvaluation = this.params().history()
				.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitationForWindow(this.now, singlePhaseMinInWatt,
						Types.History.AutomaticPhaseSwitchThresholdDirection.ABOVE,
						AUTOMATIC_PROBABLE_PHASE_SWITCH_WINDOW, this.powerDistributionResult.idealSetPointInWatt());

		final var singlePhaseFeasibleInRecentWindow = isAutomaticPhaseSwitchWindowThresholdReached(
				singlePhaseFeasibilityEvaluation);

		return new ThreeToSinglePhaseSwitchResult(threeToSingleEvaluation, singlePhaseFeasibilityEvaluation,
				singlePhaseFeasibleInRecentWindow, shortWindowEvaluation);
	}

	private ThreeToSinglePhaseSwitchResult handleAutomaticThreeToSinglePhaseSwitch() {
		final var result = this.evaluateAutomaticThreeToSinglePhaseSwitch();

		if (result.shouldSwitch()) {
			this.setProbableNextPhaseSwitchEpochSecondsIfUnset(result.shortWindowEvaluation());
			this.applyAutoPhaseSwitchIfDirectionMatches(TO_SINGLE_PHASE);
		}

		return result;
	}

	private record ThreeToSinglePhaseSwitchResult(
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluation,
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation singlePhaseFeasibilityEvaluation,
			boolean singlePhaseFeasibleInRecentWindow,
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation shortWindowEvaluation) {

		public boolean shouldSwitch() {
			return this.evaluation.shouldSwitch()
					&& this.singlePhaseFeasibleInRecentWindow;
		}
	}

	private void logAutomaticPhaseSwitchSummary(Phase.SingleOrThreePhase activePhase,
			ApplyPhaseSwitch phaseSwitchAbility,
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation singleToThreeEvaluation,
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation threeToSingleEvaluation,
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation singlePhaseFeasibilityEvaluation,
			boolean singlePhaseFeasibleInRecentWindow) {

		final var cooldownUntil = this.params().history().getAutomaticPhaseSwitchCooldownUntil();
		final var cooldownActive = cooldownUntil != null && this.now().isBefore(cooldownUntil);
		final var probableNextSwitchEpochSeconds = this.getProbableNextPhaseSwitchEpochSeconds();

		this.logTrace("AutoPhaseSwitch " //
				+ "phase[" + activePhase + "] " //
				+ "dir[" + phaseSwitchAbility.direction() + "] " //
				+ "set[" + this.powerDistributionResult.setPointInWatt() + "W] " //
				+ "raw[" + this.powerDistributionResult.idealSetPointInWatt() + "W] " //
				+ "cooldown[" + cooldownActive + "] " //
				+ "probableNext[" + probableNextSwitchEpochSeconds + "] " //
				+ "1to3{" + formatAutomaticPhaseSwitchEvaluation(singleToThreeEvaluation) + "} " //
				+ "3to1{" + formatAutomaticPhaseSwitchEvaluation(threeToSingleEvaluation) + "} " //
				+ "1pFeasible{" + formatAutomaticPhaseSwitchEvaluation(singlePhaseFeasibilityEvaluation) + "} " //
				+ "1pFeasibleWindowReached[" + singlePhaseFeasibleInRecentWindow + "]");
	}

	private static String formatAutomaticPhaseSwitchEvaluation(
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluation) {
		if (evaluation == null) {
			return "n/a";
		}
		return "windowActive=" + evaluation.windowActive() //
				+ ",sampleCount=" + evaluation.sampleCount() //
				+ ",observedSeconds=" + evaluation.observedDuration().toSeconds() //
				+ ",threshold=" + evaluation.thresholdInWatt() //
				+ ",avg90=" + Math.round(evaluation.directionalNinetyPercentAverage()) //
				+ ",percent=" + Math.round(evaluation.currentPercentage()) //
				+ ",switch=" + evaluation.shouldSwitch();
	}

	private boolean cleanupOutdatedProbablePhaseSwitchTimestamp() {
		final var probableNextSwitchEpochSeconds = this.getProbableNextPhaseSwitchEpochSeconds();
		if (probableNextSwitchEpochSeconds == null) {
			return false;
		}
		if (probableNextSwitchEpochSeconds > this.now().getEpochSecond()) {
			return false;
		}
		setValue(this.ctrl, ControllerEvseSingle.ChannelId.PROBABLE_NEXT_PHASE_SWITCH_EPOCH_SECONDS, null);
		return true;
	}

	private void setProbableNextPhaseSwitchEpochSecondsIfUnset(
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluation) {
		if (!evaluation.shouldSwitch()) {
			return;
		}
		if (this.getProbableNextPhaseSwitchEpochSeconds() != null) {
			return;
		}

		final var nextProbableSwitchEpochSeconds = this.now().plus(AUTOMATIC_PROBABLE_PHASE_SWITCH_DELAY)
				.getEpochSecond();
		setValue(this.ctrl, ControllerEvseSingle.ChannelId.PROBABLE_NEXT_PHASE_SWITCH_EPOCH_SECONDS,
				nextProbableSwitchEpochSeconds);
	}

	private Long getProbableNextPhaseSwitchEpochSeconds() {
		final var channel = this.ctrl.channel(ControllerEvseSingle.ChannelId.PROBABLE_NEXT_PHASE_SWITCH_EPOCH_SECONDS);
		final Long nextValue = (Long) channel.getNextValue().get();
		if (nextValue != null) {
			return nextValue;
		}
		return (Long) channel.value().get();
	}

	private Params params() {
		return this.powerDistributionResult.params().params();
	}

	private void logTrace(String msg) {
		if (this.logVerbosity == TRACE) {
			log.info("{}: {}", this.ctrl.id(), msg);
		}
	}

	private static boolean isAutomaticPhaseSwitchWindowThresholdReached(
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluation) {
		return evaluation.windowActive()
				&& evaluation.observedDuration()
						.compareTo(AUTOMATIC_THREE_TO_SINGLE_PHASE_SWITCH_MIN_DURATION) >= 0
				&& isAutomaticPhaseSwitchThresholdReached(evaluation);
	}

	private static boolean isAutomaticPhaseSwitchThresholdReached(
			Types.History.AutomaticPhaseSwitchSetPointWithoutPhaseLimitationEvaluation evaluation) {
		return switch (evaluation.direction()) {
		case ABOVE -> evaluation.directionalNinetyPercentAverage() >= evaluation.thresholdInWatt();
		case BELOW -> evaluation.directionalNinetyPercentAverage() <= evaluation.thresholdInWatt();
		};
	}

}
