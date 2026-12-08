package io.openems.edge.controller.evse.single;

import static io.openems.common.test.TestUtils.createDummyClock;
import static io.openems.edge.controller.evse.single.Types.History.allActivePowersAreZero;
import static io.openems.edge.controller.evse.single.Types.History.allReadyForCharging;
import static io.openems.edge.controller.evse.single.Types.History.allSetPointsAreZero;
import static io.openems.edge.controller.evse.single.Types.History.noSetPointsAreZero;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.stream.IntStream;

import org.junit.Test;

import io.openems.edge.controller.evse.single.Types.History;

public class TypesTest {

	@Test
	public void testHistory() {
		var now = Instant.now(createDummyClock());
		var h = new History();
		assertEquals(0, h.streamAll().count());
		assertEquals(0, h.streamAllButLast().count());

		IntStream.range(0, 400) //
				.forEach(i -> {
					h.addEntry(now.plusSeconds(i), 0, i, i, true);

					switch (i) {
					// Test streamAllButLast() vs streamAll()
					case 49 -> {
						h.addEntry(now.plusSeconds(i), 999, 0, 0, false);
						assertEquals(999, h.getLastEntry().getValue().activePower().intValue());

						assertTrue(allActivePowersAreZero(h.streamAllButLast()));
						assertFalse(allActivePowersAreZero(h.streamAll()));

						assertFalse(allSetPointsAreZero(h.streamAllButLast()));
						assertFalse(noSetPointsAreZero(h.streamAll()));

						assertTrue(allReadyForCharging(h.streamAllButLast()));
						assertFalse(allReadyForCharging(h.streamAll()));
					}
					case 50 -> {
						assertEquals(50, h.streamAllButLast().count());
						assertEquals(51, h.streamAll().count());
					}

					// Test isEntriesAreFullyInitialized()
					case 300 -> assertFalse(h.isEntriesAreFullyInitialized());
					case 301 -> assertTrue(h.isEntriesAreFullyInitialized());
					}
				});
		assertEquals(301, h.streamAll().count());
	}

	@Test
	public void testAutomaticPhaseSwitchRequiresMinimumSampleCount() {
		var now = Instant.now(createDummyClock());
		var h = new History();

		for (int i = 0; i < 59; i++) {
			var evaluation = h.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(now.plusSeconds(i), 5_000,
					4_100, History.AutomaticPhaseSwitchThresholdDirection.ABOVE);
			assertFalse(evaluation.shouldSwitch());
			assertEquals(i + 1, evaluation.sampleCount());
			h.addEntry(now.plusSeconds(i), 1_000, 1_000, 5_000, true);
		}

		var sixtiethEvaluation = h.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(now.plusSeconds(59),
				5_000, 4_100, History.AutomaticPhaseSwitchThresholdDirection.ABOVE);
		assertTrue(sixtiethEvaluation.shouldSwitch());
		assertEquals(60, sixtiethEvaluation.sampleCount());
	}
@Test
	public void testFullyChargedDetectionAfterHistoryGap() {
	    var now = Instant.now(createDummyClock());
	    var h = new History();

    // Populate history during normal operation.
	    for (int i = 0; i < 400; i++) {
            h.addEntry(now.plusSeconds(i), 0, 0, 0, true);
            }

   	    assertTrue(h.isEntriesAreFullyInitialized());
   	    assertFalse(h.getAppearsToBeFullyCharged());

    // Simulate one hour of external charge point control.
	    var takeover = now.plusSeconds(400 + 3600);

    // First positive set-point after regaining control.
    	    h.addEntry(takeover, 0, 4140, 4140, true);

    	    assertEquals(1, h.streamAll().count());

    // A single sample must not indicate a fully charged EV.
    	    assertFalse(h.getAppearsToBeFullyCharged());
}

	@Test
	public void testFullyChargedDetectionAfterContinuousChargingRequest() {
		var now = Instant.now(createDummyClock());
		var h = new History();

		for (int i = 0; i < 300; i++) {
			h.addEntry(now.plusSeconds(i), 0, 4140, 4140, true);
			assertFalse(h.getAppearsToBeFullyCharged());
		}

		h.addEntry(now.plusSeconds(300), 0, 4140, 4140, true);
		assertTrue(h.getAppearsToBeFullyCharged());

		// Actual charging must clear the flag.
		h.addEntry(now.plusSeconds(301), 4000, 4140, 4140, true);
		assertFalse(h.getAppearsToBeFullyCharged());
	}


	@Test
	public void testFullyChargedDetectionAfterReset() {
		var now = Instant.now(createDummyClock());
		var h = new History();

		for (int i = 0; i <= 300; i++) {
			h.addEntry(now.plusSeconds(i), 0, 4140, 4140, true);
		}
		assertTrue(h.getAppearsToBeFullyCharged());

		h.unsetAppearsToBeFullyCharged();
		h.addEntry(now.plusSeconds(301), 0, 4140, 4140, true);
		assertFalse(h.getAppearsToBeFullyCharged());
	}

	@Test
	public void testFullyChargedDetectionAfterShortHistoryGap() {
		var now = Instant.now(createDummyClock());
		var h = new History();

		for (int i = 0; i < 290; i++) {
			h.addEntry(now.plusSeconds(i), 0, 4140, 4140, true);
		}

		for (int i = 310; i < 610; i++) {
			h.addEntry(now.plusSeconds(i), 0, 4140, 4140, true);
			assertFalse(h.getAppearsToBeFullyCharged());
		}

		h.addEntry(now.plusSeconds(610), 0, 4140, 4140, true);
		assertTrue(h.getAppearsToBeFullyCharged());
	}


	@Test
	public void testAutomaticPhaseSwitchWithTwoSecondCycle() {
		var now = Instant.now(createDummyClock());
		var h = new History();

		for (int i = 0; i < 60; i += 2) {
			var evaluation = h.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(
					now.plusSeconds(i), 5_000, 4_100,
					History.AutomaticPhaseSwitchThresholdDirection.ABOVE);

			assertFalse(evaluation.shouldSwitch());
			h.addEntry(now.plusSeconds(i), 1_000, 1_000, 5_000, true);
		}

		var evaluation = h.evaluateAutomaticPhaseSwitchSetPointWithoutPhaseLimitation(
				now.plusSeconds(60), 5_000, 4_100,
				History.AutomaticPhaseSwitchThresholdDirection.ABOVE);

		assertEquals(31, evaluation.sampleCount());
		assertTrue(evaluation.shouldSwitch());
	}

}
