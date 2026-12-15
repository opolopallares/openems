package io.openems.edge.evse.chargepoint.zaptec;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Persists the original charger-specific current limit before
 * OpenEMS temporarily blocks charging during ownership takeover.
 */
final class ZaptecTakeoverStore {

    private static final int VERSION = 1;

    private final Path file;
    private final String chargerId;
    private final String installationId;

    ZaptecTakeoverStore(String directory, String componentId,
            String chargerId, String installationId) throws IOException {

        if (!componentId.matches("[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid component ID");
        }

        if (chargerId == null || chargerId.isBlank()
                || installationId == null || installationId.isBlank()) {
            throw new IllegalArgumentException("Missing Zaptec identity");
        }

        var dir = Path.of(directory).toAbsolutePath().normalize();
        Files.createDirectories(dir);

        this.file = dir.resolve(componentId + ".json");
        this.chargerId = chargerId;
        this.installationId = installationId;
    }

    /**
     * Returns the original current limit in mA, or null if no
     * restoration is pending.
     */
    synchronized Integer load() throws IOException {
        if (Files.notExists(this.file)) {
            return null;
        }

        try {
            var json = JsonParser.parseString(
                    Files.readString(this.file)).getAsJsonObject();

            if (json.get("version").getAsInt() != VERSION) {
                throw new IOException("Unsupported takeover state version");
            }

            if (!this.chargerId.equals(
                    json.get("chargerId").getAsString())
                    || !this.installationId.equals(
                            json.get("installationId").getAsString())) {
                throw new IOException("Zaptec takeover identity mismatch");
            }

            int current = json.get("originalCurrentMa")
                    .getAsBigDecimal().intValueExact();

            validateCurrent(current);
            return current;

        } catch (RuntimeException e) {
            throw new IOException("Invalid Zaptec takeover state", e);
        }
    }

    /**
     * Saves the original limit before issuing a blocking API write.
     * An existing recovery record must never be overwritten.
     */
    synchronized void save(int originalCurrentMa) throws IOException {
        validateCurrent(originalCurrentMa);

        if (this.load() != null) {
            throw new IOException("Zaptec restoration already pending");
        }

        var json = new JsonObject();
        json.addProperty("version", VERSION);
        json.addProperty("chargerId", this.chargerId);
        json.addProperty("installationId", this.installationId);
        json.addProperty("originalCurrentMa", originalCurrentMa);
        json.addProperty("updatedAt", Instant.now().toString());

        var temp = Files.createTempFile(
                this.file.getParent(), "zaptec-takeover-", ".tmp");

        try {
            Files.writeString(temp, json.toString(),
                    StandardCharsets.UTF_8);

            try (var channel = FileChannel.open(
                    temp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }

            Files.move(temp, this.file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);

            this.syncDirectory();

        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Clears the recovery record only after confirmed restoration.
     */
    synchronized void clear() throws IOException {
        if (this.load() == null) {
            return;
        }

        Files.delete(this.file);
        this.syncDirectory();
    }

    private void syncDirectory() throws IOException {
        try (var channel = FileChannel.open(
                this.file.getParent(), StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void validateCurrent(int currentMa) {
        if (currentMa < 0 || currentMa > 32_000) {
            throw new IllegalArgumentException(
                    "Invalid charger current limit: " + currentMa);
        }
    }
}
