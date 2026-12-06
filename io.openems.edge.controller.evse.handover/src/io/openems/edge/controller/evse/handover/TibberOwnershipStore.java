package io.openems.edge.controller.evse.handover;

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

final class TibberOwnershipStore {

    enum State {
        NONE,
        DISABLING,
        DISABLED_BY_OPENEMS,
        RESTORING
    }

    private static final int VERSION = 1;

    private final Path file;
    private final String identity;

    TibberOwnershipStore(String directory, String componentId,
            String identity) throws IOException {

        if (!componentId.matches("[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid component ID");
        }

        if (identity == null || !identity.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid Tibber identity");
        }

        var dir = Path.of(directory).toAbsolutePath().normalize();
        Files.createDirectories(dir);

        this.file = dir.resolve(componentId + ".json");
        this.identity = identity;
    }

    synchronized State load() throws IOException {
        if (Files.notExists(this.file)) {
            return State.NONE;
        }

        try {
            var json = JsonParser.parseString(
                    Files.readString(this.file)).getAsJsonObject();

            if (json.get("version").getAsInt() != VERSION) {
                throw new IOException("Unsupported ownership state version");
            }

            if (!this.identity.equals(json.get("identity").getAsString())) {
                throw new IOException("Tibber ownership identity mismatch");
            }

            return State.valueOf(json.get("state").getAsString());

        } catch (RuntimeException e) {
            throw new IOException("Invalid ownership state file", e);
        }
    }

    synchronized void save(State state) throws IOException {
        var json = new JsonObject();
        json.addProperty("version", VERSION);
        json.addProperty("identity", this.identity);
        json.addProperty("state", state.name());
        json.addProperty("updatedAt", Instant.now().toString());

        var temp = Files.createTempFile(
                this.file.getParent(), "ownership-", ".tmp");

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

        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
