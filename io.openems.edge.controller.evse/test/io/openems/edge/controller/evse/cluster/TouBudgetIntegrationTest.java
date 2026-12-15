package io.openems.edge.controller.evse.cluster;

import static io.openems.edge.controller.evse.TestUtils.generateClusterSut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.sum.DummySum;
import io.openems.edge.controller.ess.timeofusetariff.StateMachine;
import io.openems.edge.controller.ess.timeofusetariff.TimeOfUseTariffController;
import io.openems.edge.ess.test.DummyManagedSymmetricEss;

class TouBudgetIntegrationTest {

    @ParameterizedTest
    @CsvSource({
        "false, BALANCING,       80, 95, 7000",
        "true,  BALANCING,       80, 95, 2000",
        "true,  DELAY_DISCHARGE, 80, 95, 2000",
        "true,  LIMIT_CHARGE,    80, 95, 5400",
        "true,  DELAY_CHARGE,    80, 95, 7000",
        "true,  BALANCING,       94, 95, 2000",
        "true,  BALANCING,       95, 95, 7000",
        "true,  LIMIT_CHARGE,    95, 95, 7000",
        "true,  BALANCING,       80, 80, 7000",
        "true,  CHARGE_GRID,     80, 95, 7000",
        "true,  DISCHARGE_GRID,  80, 95, 7000",
        "true,  MISSING,         80, 95,    0",
        "false, MISSING,         80, 95, 7000",
        "true,  UNDEFINED,       80, 95,    0",
        "false, UNDEFINED,       80, 95, 7000"
    })
    void testBudgetSelection(
            boolean enabled,
            String state,
            int soc,
            int prioritySoc,
            int expectedBudget) throws Exception {

        final var sum = new DummySum()
                .withGridActivePower(-2000)
                .withEssDischargePower(-5000);

        final var ess = new DummyManagedSymmetricEss("batteryInverter0")
                .withAllowedChargePower(-5000)
                .withSoc(soc);

        final OpenemsComponent[] components;

        if ("MISSING".equals(state)) {
            components = new OpenemsComponent[] { ess };
        } else {
            final var tou = mock(
                    TimeOfUseTariffController.class,
                    RETURNS_DEEP_STUBS);

            when(tou.id()).thenReturn("ctrlEssTimeOfUseTariff0");
            when(tou.isEnabled()).thenReturn(true);

            when(tou.getScheduledStateChannel().value().isDefined())
                    .thenReturn(!"UNDEFINED".equals(state));

            if (!"UNDEFINED".equals(state)) {
                when(tou.getScheduledState())
                        .thenReturn(StateMachine.valueOf(state));
            }

            when(tou.getLimitChargePower().get())
                    .thenReturn(1500);

            components = new OpenemsComponent[] { ess, tou };
        }

        final var sut = generateClusterSut(
                sum,
                components,
                c -> c.setUseTouBudget(enabled)
                        .setBatteryPrioritySoc(prioritySoc),
                c -> { });

        final var supplier =
                sut.cluster().createExcessPowerSupplier();

        assertEquals(expectedBudget,
                supplier.getTotalExcessPower(0));
    }
}
