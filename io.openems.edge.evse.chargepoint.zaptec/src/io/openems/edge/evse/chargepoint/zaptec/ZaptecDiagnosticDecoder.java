package io.openems.edge.evse.chargepoint.zaptec;

import java.util.ArrayList;
import java.util.List;

/**
 * Decodes Zaptec Apollo (DeviceType 4) warning bitmasks.
 *
 * Mapping from /api/constants, Schema.Apollo.Warnings.
 * Diagnostic only: must not influence charging control.
 */
final class ZaptecDiagnosticDecoder {

    private record Warning(long bit, String name) {
    }

    record DecodedWarnings(String rawMask, List<String> names) {

        DecodedWarnings {
            names = List.copyOf(names);
        }

        boolean hasWarnings() {
            return !this.names.isEmpty();
        }
    }

    private static final List<Warning> WARNINGS = List.of(
            new Warning(0x0000000000000001L, "HUMIDITY"),
            new Warning(0x0000000000000002L, "TEMPERATURE"),
            new Warning(0x0000000000000004L, "TEMPERATURE_ERROR"),
            new Warning(0x0000000000000008L, "EMETER_NO_RESPONSE"),
            new Warning(0x0000000000000010L, "MAX_SESSION_RESTART"),
            new Warning(0x0000000000000020L, "CHARGE_OVERCURRENT"),
            new Warning(0x0000000000000040L, "PILOT_STATE"),
            new Warning(0x0000000000000080L, "LOW_LEVEL_12V"),
            new Warning(0x0000000000000100L, "PILOT_LOW_LEVEL"),
            new Warning(0x0000000000000200L, "NO_SWITCH_POW_DEF"),
            new Warning(0x0000000000000400L, "REBOOT"),
            new Warning(0x0000000000000800L, "DISABLED"),
            new Warning(0x0000000000001000L, "RCD_6MA"),
            new Warning(0x0000000000002000L, "RCD_30MA"),
            new Warning(0x0000000000010000L, "RCD_TEST_6MA"),
            new Warning(0x0000000000020000L, "RCD_TEST_30MA"),
            new Warning(0x0000000000040000L, "RCD_FAILURE"),
            new Warning(0x0000000000080000L, "RCD_TEST_TIMEOUT"),
            new Warning(0x0000000000100000L, "OVERCURRENT_INSTALLATION"),
            new Warning(0x0000000000200000L, "UNEXPECTED_RELAY"),
            new Warning(0x0000000000400000L, "O_PEN"),
            new Warning(0x0000000000800000L, "PILOT_NO_PROXIMITY"),
            new Warning(0x0000000001000000L, "EMETER_ALARM"),
            new Warning(0x0000000002000000L, "EMETER_LINK"),
            new Warning(0x0000000004000000L, "NO_VOLTAGE_L1"),
            new Warning(0x0000000008000000L, "NO_VOLTAGE_L2_L3"),
            new Warning(0x0000000010000000L, "FPGA_WATCHDOG"),
            new Warning(0x0000000020000000L, "SERVO"),
            new Warning(0x0000000040000000L, "MID"),
            new Warning(0x0000000080000000L, "FPGA_VERSION"),
            new Warning(0x0000000800000000L, "MID_STORAGE_ERROR"),
            new Warning(0x0000200000000000L, "ESP"),
            new Warning(0x0000400000000000L, "INVALID_HARDWARE_ID"),
            new Warning(0x0000800000000000L, "FPGA_CHARGING_RESET"),
            new Warning(0x0001000000000000L, "FPGA_COM_TIMEOUT"),
            new Warning(0x0002000000000000L, "RELAY_WELDED"),
            new Warning(0x0004000000000000L, "RCD_AC"),
            new Warning(0x0008000000000000L, "RCD_DC"),
            new Warning(0x0010000000000000L, "RCD_TEST_AC"),
            new Warning(0x0020000000000000L, "RCD_TEST_DC"),
            new Warning(0x0040000000000000L, "MOTOR"),
            new Warning(0x0080000000000000L, "MOTOR_SHORTED"),
            new Warning(0x0100000000000000L, "MID_STORAGE_ERROR_GO_GO2")
    );

    private ZaptecDiagnosticDecoder() {
    }

    static DecodedWarnings decodeWarnings(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing Zaptec warning mask");
        }

        final long mask = Long.parseUnsignedLong(value.trim());

        long remaining = mask;
        var names = new ArrayList<String>();

        for (var warning : WARNINGS) {
            if ((mask & warning.bit()) != 0L) {
                names.add(warning.name());
                remaining &= ~warning.bit();
            }
        }

        while (remaining != 0L) {
            int bit = Long.numberOfTrailingZeros(remaining);
            names.add("UNKNOWN_BIT_" + bit);
            remaining &= ~(1L << bit);
        }

        return new DecodedWarnings(
                Long.toUnsignedString(mask), names);
    }
}
