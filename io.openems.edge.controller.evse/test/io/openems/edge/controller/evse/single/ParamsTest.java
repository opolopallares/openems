package io.openems.edge.controller.evse.single;

import static io.openems.edge.controller.evse.TestUtils.createSingleCtrl;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import io.openems.common.test.TestUtils;

class ParamsTest {

	@Test
	void testSerializerRoundTrip() {
		final var clock = TestUtils.createDummyClock();
		final var params = createSingleCtrl(clock) //
				.setCtrlSingleId("ctrlEvseSingle0") //
				.setMode(Mode.FORCE) //
				.setSessionEnergy(1234) //
				.build() //
				.getParams();

		final var serializer = Params.serializer(clock);
		final var json = serializer.serialize(params);
		final var deserialized = serializer.deserialize(json);

		assertEquals("ctrlEvseSingle0", deserialized.ctrlSingleId());
		assertEquals(Mode.FORCE, deserialized.mode());
		assertEquals(1234, deserialized.chargeSession().getChargedWh());
	}

	@Test
	void testAllocatedPowerCapabilityRoundTrip() {
		final var clock = TestUtils.createDummyClock();

		for (boolean required : new boolean[] {true, false}) {
			final var params = createSingleCtrl(clock)
					.setChargePointAbilities(cp -> cp
							.setRequiresAllocatedPowerForStart(required))
					.build()
					.getParams();

			final var serializer = Params.serializer(clock);
			final var json = serializer.serialize(params);
			final var restored = serializer.deserialize(json);

			assertEquals(required, restored.combinedAbilities()
					.chargePointAbilities()
					.requiresAllocatedPowerForStart());
		}
	}

	@Test
	void testAllocatedPowerCapabilityDefault() {
		final var clock = TestUtils.createDummyClock();
		final var params = createSingleCtrl(clock)
				.build()
				.getParams();

		assertEquals(false, params.combinedAbilities()
				.chargePointAbilities()
				.requiresAllocatedPowerForStart());
	}
}
