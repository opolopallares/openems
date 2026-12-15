package io.openems.edge.batteryinverter.sofar.hyd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

import org.junit.Test;

import io.openems.common.exceptions.OpenemsRuntimeException;
import io.openems.edge.ess.power.api.Power;
import io.openems.edge.ess.test.DummyPower;

public class SofarHydBatteryInverterImplTest {

	@Test
	public void testPowerBeforeBinding() {
		var inverter = new SofarHydBatteryInverterImpl();
		assertPowerUnavailable(inverter);
	}

	@Test
	public void testPowerAfterBinding() throws Exception {
		var inverter = new SofarHydBatteryInverterImpl();
		var power = new DummyPower();

		setPowerReference(inverter, power);

		assertSame(power, inverter.getPower());
	}

	@Test
	public void testPowerAfterUnbinding() throws Exception {
		var inverter = new SofarHydBatteryInverterImpl();
		var power = new DummyPower();

		setPowerReference(inverter, power);
		assertSame(power, inverter.getPower());

		setPowerReference(inverter, null);
		assertPowerUnavailable(inverter);

		// A later service binding must restore access.
		setPowerReference(inverter, power);
		assertSame(power, inverter.getPower());
	}

	private static void setPowerReference(
			SofarHydBatteryInverterImpl inverter, Power power)
			throws Exception {
		var field = SofarHydBatteryInverterImpl.class
				.getDeclaredField("power");
		field.setAccessible(true);
		field.set(inverter, power);
	}

	private static void assertPowerUnavailable(
			SofarHydBatteryInverterImpl inverter) {
		try {
			inverter.getPower();
			fail("Expected OpenemsRuntimeException");
		} catch (OpenemsRuntimeException e) {
			assertEquals("Ess.Power is not yet available", e.getMessage());
		}
	}
}
