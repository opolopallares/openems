package io.openems.edge.evse.chargepoint.zaptec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;

import org.junit.Test;

public class ZaptecMessageDecoderTest {

    private static final String JSON = """
            {
              "DeviceId":"TEST123",
              "DeviceType":4,
              "ChargerId":"00000000-0000-0000-0000-000000000001",
              "StateId":710,
              "Timestamp":"2026-12-16T09:00:20.136389Z",
              "ValueAsString":"5"
            }
            """;

    private static final byte[] PREFIX = (
            "\u0040\u0006string\u0008\u0033"
            + "http://schemas.microsoft.com/2003/10/Serialization/")
            .getBytes(StandardCharsets.UTF_8);

    private static byte[] nbfx(String json, int record) {
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);

        int size = switch (record) {
            case 0x98, 0x99 -> 1;
            case 0x9a, 0x9b -> 2;
            case 0x9c, 0x9d -> 4;
            default -> throw new IllegalArgumentException();
        };

        boolean implicitEnd = (record & 1) != 0;

        var buffer = ByteBuffer.allocate(
                PREFIX.length + 1 + size + payload.length
                        + (implicitEnd ? 0 : 1))
                .order(ByteOrder.LITTLE_ENDIAN);

        buffer.put(PREFIX);
        buffer.put((byte) record);

        switch (size) {
            case 1 -> buffer.put((byte) payload.length);
            case 2 -> buffer.putShort((short) payload.length);
            case 4 -> buffer.putInt(payload.length);
            default -> throw new IllegalStateException();
        }

        buffer.put(payload);

        if (!implicitEnd) {
            buffer.put((byte) 0x01);
        }

        return buffer.array();
    }

    private static void assertRejected(byte[] raw) {
        try {
            ZaptecMessageDecoder.decode(raw);
            fail("Expected invalid message rejection");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    @Test
    public void testPlainJson() {
        var result = ZaptecMessageDecoder.decode(JSON);

        assertEquals("TEST123", result.deviceId());
        assertEquals(4, result.deviceType());
        assertEquals(
                "00000000-0000-0000-0000-000000000001",
                result.chargerId());
        assertEquals(710, result.stateId());
        assertEquals("5", result.valueAsString());
        assertEquals(
                Instant.parse("2026-12-16T09:00:20.136389Z"),
                result.timestamp());
    }

    @Test
    public void testPlainJsonBytes() {
        assertEquals(
                ZaptecMessageDecoder.decode(JSON),
                ZaptecMessageDecoder.decode(
                        JSON.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void testAllNbfxRecords() {
        for (int record = 0x98; record <= 0x9d; record++) {
            assertEquals(
                    ZaptecMessageDecoder.decode(JSON),
                    ZaptecMessageDecoder.decode(nbfx(JSON, record)));
        }
    }

    @Test
    public void testLongPayload() {
        String value = "x".repeat(300);
        String json = JSON.replace("\"5\"", "\"" + value + "\"");

        assertEquals(value, ZaptecMessageDecoder
                .decode(nbfx(json, 0x9a)).valueAsString());
    }

    @Test
    public void testVeryLongPayload() {
        String value = "x".repeat(70000);
        String json = JSON.replace("\"5\"", "\"" + value + "\"");

        assertEquals(value, ZaptecMessageDecoder
                .decode(nbfx(json, 0x9c)).valueAsString());
    }

    @Test
    public void testUtf8() {
        String json = JSON.replace("\"5\"", "\"Übertemperatur\"");

        assertEquals("Übertemperatur", ZaptecMessageDecoder
                .decode(nbfx(json, 0x9a)).valueAsString());
    }

    @Test
    public void testTruncatedPayload() {
        byte[] raw = nbfx(JSON, 0x98);
        assertRejected(Arrays.copyOf(raw, raw.length - 2));
    }

    @Test
    public void testMissingEndElement() {
        byte[] raw = nbfx(JSON, 0x98);
        assertRejected(Arrays.copyOf(raw, raw.length - 1));
    }

    @Test
    public void testInvalidEndElement() {
        byte[] raw = nbfx(JSON, 0x98);
        raw[raw.length - 1] = 0x02;
        assertRejected(raw);
    }

    @Test
    public void testUnsupportedRecord() {
        byte[] raw = nbfx(JSON, 0x98);
        raw[PREFIX.length] = (byte) 0xff;
        assertRejected(raw);
    }

    @Test
    public void testInvalidTimestamp() {
        assertRejected(JSON.replace(
                "2026-12-16T09:00:20.136389Z", "invalid")
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void testMissingFields() {
        assertRejected("{}".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void testEmptyMessage() {
        assertRejected(new byte[0]);
    }

    @Test
    public void testOversizedMessage() {
        assertRejected(new byte[1024 * 1024 + 1]);
    }
}
