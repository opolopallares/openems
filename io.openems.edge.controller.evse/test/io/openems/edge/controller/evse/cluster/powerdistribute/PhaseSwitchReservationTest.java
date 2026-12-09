package io.openems.edge.controller.evse.cluster.powerdistribute;

import static io.openems.edge.common.type.Phase.SingleOrThreePhase.THREE_PHASE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.google.common.collect.ImmutableList;

import io.openems.edge.controller.evse.cluster.DistributionStrategy;
import io.openems.edge.controller.evse.single.Mode;
import io.openems.edge.evse.api.common.ApplySetPoint;

class PhaseSwitchReservationTest {

	private static PowerDistributionEntry entry(String id,
			PowerDistributionEntry.Status status, Mode mode) {
		var entry = new PowerDistributionEntry(
				new PowerDistributionKey.Evse(id),
				status, mode, 0,
				new ApplySetPoint.Ability.Watt(THREE_PHASE, 4140, 11040));
		entry.phaseSwitchRequestedReservationInWatt = 1380;
		entry.phaseSwitchRequestedPowerBudgetInWatt = 4140;
		return entry;
	}

	private static void distribute(int surplus, PowerDistributionEntry... entries) {
		new PowerDistribution(
				new PowerDistributionEntries(ImmutableList.copyOf(entries)),
				DistributionStrategy.EQUAL_POWER,
				surplus).distributeSurplusPower();
	}

	@Test
	void testMinimumReservation() {
		var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);

		distribute(1379, e);
		assertEquals(0, e.phaseSwitchReservedPowerInWatt);
		assertEquals(0, e.getSetPointInWatt());

		distribute(1380, e);
		assertEquals(1380, e.phaseSwitchReservedPowerInWatt);
		assertEquals(0, e.getSetPointInWatt());
	}

	@Test
	void testTransitionBudgetExpiresAndReturns() {
		var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);

		distribute(1380, e);
		assertEquals(4140, e.phaseSwitchPowerBudgetInWatt);

		distribute(1379, e);
		assertEquals(0, e.phaseSwitchPowerBudgetInWatt);

		distribute(1380, e);
		assertEquals(4140, e.phaseSwitchPowerBudgetInWatt);
	}

	@Test
	void testMinimumAndForceTransitionBudget() {
		for (var mode : new Mode[] { Mode.MINIMUM, Mode.FORCE }) {
			var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, mode);

			distribute(0, e);
			assertEquals(1380, e.phaseSwitchReservedPowerInWatt);
			assertEquals(4140, e.phaseSwitchPowerBudgetInWatt);
			assertEquals(0, e.getSetPointInWatt());
		}
	}

	@Test
	void testMinimumReservationReducesRegularSurplus() {
		var a = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.MINIMUM);
		var b = entry("evse1", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		b.phaseSwitchRequestedReservationInWatt = 0;

		distribute(5519, a, b);
		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(4140, a.phaseSwitchPowerBudgetInWatt);
		assertEquals(0, a.getSetPointInWatt());
		assertEquals(0, b.getSetPointInWatt());

		distribute(5520, a, b);
		assertEquals(4140, b.getSetPointInWatt());
	}

	@Test
	void testSurplusHysteresisDoesNotAuthorizeGridTransition() {
		var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.MINIMUM);
		e.phaseSwitchReservationMode = Mode.SURPLUS;

		distribute(0, e);
		assertEquals(0, e.phaseSwitchReservedPowerInWatt);
		assertEquals(0, e.phaseSwitchPowerBudgetInWatt);
		assertEquals(0, e.getSetPointInWatt());

		distribute(1380, e);
		assertEquals(1380, e.phaseSwitchReservedPowerInWatt);
		assertEquals(4140, e.phaseSwitchPowerBudgetInWatt);
		assertEquals(0, e.getSetPointInWatt());
	}

	@Test
	void testCompetingReservations() {
		var a = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		var b = entry("evse1", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);

		distribute(2000, a, b);
		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(0, b.phaseSwitchReservedPowerInWatt);

		distribute(2760, a, b);
		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(1380, b.phaseSwitchReservedPowerInWatt);
		assertEquals(0, a.getSetPointInWatt());
		assertEquals(0, b.getSetPointInWatt());
	}

	@Test
	void testReservationExpiresAndReturns() {
		var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);

		distribute(2000, e);
		assertEquals(1380, e.phaseSwitchReservedPowerInWatt);

		distribute(0, e);
		assertEquals(0, e.phaseSwitchReservedPowerInWatt);
		assertEquals(0, e.phaseSwitchPowerBudgetInWatt);
		assertEquals(0, e.getSetPointInWatt());

		distribute(1500, e);
		assertEquals(1380, e.phaseSwitchReservedPowerInWatt);
	}

	@Test
	void testUnavailableAndZeroMode() {
		var a = entry("evse0", PowerDistributionEntry.Status.NOT_AVAILABLE, Mode.SURPLUS);
		var b = entry("evse1", PowerDistributionEntry.Status.ACTIVE, Mode.ZERO);

		distribute(10000, a, b);
		assertEquals(0, a.phaseSwitchReservedPowerInWatt);
		assertEquals(0, b.phaseSwitchReservedPowerInWatt);
	}

	@Test
	void testReservationReducesRegularSurplus() {
		var a = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		var b = entry("evse1", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		b.phaseSwitchRequestedReservationInWatt = 0;

		distribute(5519, a, b);
		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(0, b.getSetPointInWatt());

		distribute(5520, a, b);
		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(4140, b.getSetPointInWatt());
	}

	@Test
	void testPriorityDistribution() {
		var a = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		var b = entry("evse1", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);

		new PowerDistribution(
				new PowerDistributionEntries(ImmutableList.of(a, b)),
				DistributionStrategy.BY_PRIORITY,
				2000).distributeSurplusPower();

		assertEquals(1380, a.phaseSwitchReservedPowerInWatt);
		assertEquals(0, b.phaseSwitchReservedPowerInWatt);
		assertEquals(0, a.getSetPointInWatt());
		assertEquals(0, b.getSetPointInWatt());
	}

	@Test
	void testRampDoesNotAffectReservation() {
		var e = entry("evse0", PowerDistributionEntry.Status.ACTIVE, Mode.SURPLUS);
		var ramp = new io.openems.edge.controller.evse.cluster.powerdistribute.ramp
				.LimitIncreaseByPercentageRamp(0.03f, java.time.Clock.systemUTC());

		ramp.setLastSetPoint(e.key, 11040);

		var distribution = new PowerDistribution(
				new PowerDistributionEntries(ImmutableList.of(e)),
				DistributionStrategy.EQUAL_POWER,
				2000);

		distribution.distributeSurplusPower();
		distribution.applyRamp(ramp);
		distribution.storeLastSetPointsInRamp(ramp);

		assertEquals(1380, e.phaseSwitchReservedPowerInWatt);
		assertEquals(0, e.getSetPointInWatt());
		assertEquals(0, ramp.getLastSetPointInWatt(e.key).setPointInWatt());
	}
}
