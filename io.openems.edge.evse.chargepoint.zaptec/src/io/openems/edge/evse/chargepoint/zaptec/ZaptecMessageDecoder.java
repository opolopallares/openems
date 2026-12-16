package io.openems.edge.evse.chargepoint.zaptec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;

import com.google.gson.JsonParser;

final class ZaptecMessageDecoder {

    private static final int MAX_MESSAGE_SIZE = 1024 * 1024;

    private static final byte[] NBFX_PREFIX = (
            "\u0040\u0006string\u0008\u0033"
            + "http://schemas.microsoft.com/2003/10/Serialization/")
            .getBytes(StandardCharsets.UTF_8);

    record Observation(
            String deviceId,
            int deviceType,
            String chargerId,
            int stateId,
            Instant timestamp,
            String valueAsString) {
    }

    private ZaptecMessageDecoder() {
    }

    static Observation decode(byte[] raw) {
        if (raw == null || raw.length == 0
                || raw.length > MAX_MESSAGE_SIZE) {
            throw new IllegalArgumentException(
                    "Invalid Zaptec message size");
        }

        if (raw.length >= NBFX_PREFIX.length
                && Arrays.equals(raw, 0, NBFX_PREFIX.length,
                        NBFX_PREFIX, 0, NBFX_PREFIX.length)) {
            return decodeJson(decodeNbfx(raw));
        }

        return decodeJson(new String(raw, StandardCharsets.UTF_8));
    }

    static Observation decode(String json) {
        if (json == null || json.length() > MAX_MESSAGE_SIZE) {
            throw new IllegalArgumentException(
                    "Invalid Zaptec message size");
        }

        return decodeJson(json);
    }

    private static String decodeNbfx(byte[] raw) {
        var buffer = ByteBuffer.wrap(raw)
                .order(ByteOrder.LITTLE_ENDIAN);

        buffer.position(NBFX_PREFIX.length);

        if (!buffer.hasRemaining()) {
            throw new IllegalArgumentException(
                    "Missing NBFX record");
        }

        int record = Byte.toUnsignedInt(buffer.get());

        int lengthSize = switch (record) {
            case 0x98, 0x99 -> 1;
            case 0x9a, 0x9b -> 2;
            case 0x9c, 0x9d -> 4;
            default -> throw new IllegalArgumentException(
                    "Unsupported NBFX record");
        };

        if (buffer.remaining() < lengthSize) {
            throw new IllegalArgumentException(
                    "Truncated NBFX length");
        }

        long length = switch (lengthSize) {
            case 1 -> Byte.toUnsignedInt(buffer.get());
            case 2 -> Short.toUnsignedInt(buffer.getShort());
            case 4 -> Integer.toUnsignedLong(buffer.getInt());
            default -> throw new IllegalStateException();
        };

        boolean implicitEnd = (record & 1) != 0;
        int endSize = implicitEnd ? 0 : 1;

        if (length <= 0 || length > MAX_MESSAGE_SIZE
                || length + endSize != buffer.remaining()) {
            throw new IllegalArgumentException(
                    "Invalid NBFX payload length");
        }

        byte[] payload = new byte[(int) length];
        buffer.get(payload);

        if (!implicitEnd && buffer.get() != 0x01) {
            throw new IllegalArgumentException(
                    "Invalid NBFX end element");
        }

        return new String(payload, StandardCharsets.UTF_8);
    }

    private static Observation decodeJson(String json) {
        try {
            var object = JsonParser.parseString(json)
                    .getAsJsonObject();

            String deviceId = object.get("DeviceId").getAsString();
            int deviceType = object.get("DeviceType").getAsInt();
            String chargerId = object.get("ChargerId").getAsString();
            int stateId = object.get("StateId").getAsInt();
            Instant timestamp = Instant.parse(
                    object.get("Timestamp").getAsString());
            String value = object.get("ValueAsString").getAsString();

            if (deviceId.isBlank() || chargerId.isBlank()
                    || stateId < 0 || deviceType < 0) {
                throw new IllegalArgumentException(
                        "Invalid observation identity");
            }

            return new Observation(deviceId, deviceType,
                    chargerId, stateId, timestamp, value);

        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "Invalid Zaptec observation");
        }
    }
}
