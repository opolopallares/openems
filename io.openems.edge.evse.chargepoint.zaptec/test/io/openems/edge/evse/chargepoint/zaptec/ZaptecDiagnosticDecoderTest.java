package io.openems.edge.evse.chargepoint.zaptec;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

class ZaptecDiagnosticDecoderTest {

    @Test
    void testNoWarnings() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings("0");

        assertEquals("0", result.rawMask());
        assertTrue(result.names().isEmpty());
        assertFalse(result.hasWarnings());
    }

    @Test
    void testMaximumSessionRestart() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings("16");

        assertEquals(
                List.of("MAX_SESSION_RESTART"),
                result.names());

        assertTrue(result.hasWarnings());
    }

    @Test
    void testCombinedWarnings() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings("18");

        assertEquals(
                List.of("TEMPERATURE", "MAX_SESSION_RESTART"),
                result.names());
    }

    @Test
    void testApolloSpecificMapping() {
        assertEquals(
                List.of("LOW_LEVEL_12V"),
                ZaptecDiagnosticDecoder
                        .decodeWarnings("128").names());

        assertEquals(
                List.of("RELAY_WELDED"),
                ZaptecDiagnosticDecoder
                        .decodeWarnings("562949953421312").names());
    }

    @Test
    void testHighBitWithoutPrecisionLoss() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings(
                "72057594037927937");

        assertEquals(
                "72057594037927937", result.rawMask());

        assertEquals(
                List.of("HUMIDITY", "MID_STORAGE_ERROR_GO_GO2"),
                result.names());
    }

    @Test
    void testUnknownBit() {
        assertEquals(
                List.of("MAX_SESSION_RESTART", "UNKNOWN_BIT_14"),
                ZaptecDiagnosticDecoder
                        .decodeWarnings("16400").names());
    }

    @Test
    void testUnsignedHighestBit() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings(
                "9223372036854775808");

        assertEquals(
                "9223372036854775808", result.rawMask());

        assertEquals(
                List.of("UNKNOWN_BIT_63"), result.names());
    }

    @Test
    void testFullUnsignedMask() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings(
                "18446744073709551615");

        assertEquals(64, result.names().size());
        assertTrue(result.names().contains("UNKNOWN_BIT_63"));
    }

    @Test
    void testInvalidValues() {
        for (String value : new String[] {
                null, "", " ", "-1", "abc", "1.5",
                "18446744073709551616"
        }) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ZaptecDiagnosticDecoder
                            .decodeWarnings(value));
        }
    }

    @Test
    void testImmutableResult() {
        var result = ZaptecDiagnosticDecoder.decodeWarnings("16");

        assertThrows(
                UnsupportedOperationException.class,
                () -> result.names().clear());
    }
}
