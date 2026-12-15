package io.openems.edge.evse.chargepoint.zaptec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ZaptecTakeoverStoreTest {

    @TempDir
    Path directory;

    private ZaptecTakeoverStore createStore() throws IOException {
        return new ZaptecTakeoverStore(
                this.directory.toString(),
                "evseChargePointZaptec0",
                "charger-1",
                "installation-1");
    }

    private Path stateFile() {
        return this.directory.resolve(
                "evseChargePointZaptec0.json");
    }

    @Test
    void testEmptyStore() throws Exception {
        var store = this.createStore();

        assertNull(store.load());
        store.clear();
        assertNull(store.load());
    }

    @Test
    void testPersistenceAcrossRestart() throws Exception {
        this.createStore().save(32_000);

        var restarted = this.createStore();
        assertEquals(32_000, restarted.load());

        restarted.clear();

        assertNull(this.createStore().load());
    }

    @Test
    void testPreserveFractionalCurrent() throws Exception {
        this.createStore().save(20_500);

        assertEquals(20_500, this.createStore().load());
    }

    @Test
    void testPreserveExistingZeroLimit() throws Exception {
        this.createStore().save(0);

        assertEquals(0, this.createStore().load());
    }

    @Test
    void testOriginalLimitCannotBeOverwritten() throws Exception {
        this.createStore().save(32_000);

        var restarted = this.createStore();

        assertThrows(IOException.class,
                () -> restarted.save(0));

        assertEquals(32_000, restarted.load());
    }

    @Test
    void testChargerIdentityMismatch() throws Exception {
        this.createStore().save(32_000);

        var wrongCharger = new ZaptecTakeoverStore(
                this.directory.toString(),
                "evseChargePointZaptec0",
                "charger-2",
                "installation-1");

        assertThrows(IOException.class, wrongCharger::load);
        assertThrows(IOException.class, wrongCharger::clear);

        assertEquals(32_000, this.createStore().load());
    }

    @Test
    void testInstallationIdentityMismatch() throws Exception {
        this.createStore().save(32_000);

        var wrongInstallation = new ZaptecTakeoverStore(
                this.directory.toString(),
                "evseChargePointZaptec0",
                "charger-1",
                "installation-2");

        assertThrows(IOException.class,
                wrongInstallation::load);

        assertThrows(IOException.class,
                wrongInstallation::clear);

        assertEquals(32_000, this.createStore().load());
    }

    @Test
    void testCorruptedStateFile() throws Exception {
        Files.writeString(this.stateFile(), "invalid json");

        var store = this.createStore();

        assertThrows(IOException.class, store::load);
        assertThrows(IOException.class, store::clear);
        assertThrows(IOException.class,
                () -> store.save(32_000));

        assertEquals("invalid json",
                Files.readString(this.stateFile()));
    }

    @Test
    void testInvalidCurrentLimits() throws Exception {
        var store = this.createStore();

        assertThrows(IllegalArgumentException.class,
                () -> store.save(-1));

        assertThrows(IllegalArgumentException.class,
                () -> store.save(32_001));

        assertNull(store.load());
    }

    @Test
    void testUnsupportedVersion() throws Exception {
        this.createStore().save(32_000);

        var json = com.google.gson.JsonParser.parseString(
                Files.readString(this.stateFile()))
                .getAsJsonObject();

        json.addProperty("version", 999);

        Files.writeString(this.stateFile(), json.toString());

        assertThrows(IOException.class,
                this.createStore()::load);
    }

    @Test
    void testRepeatedTakeover() throws Exception {
        var store = this.createStore();

        store.save(32_000);
        store.clear();

        store.save(16_000);

        assertEquals(16_000, this.createStore().load());

        store.clear();
        assertNull(store.load());
    }
}
