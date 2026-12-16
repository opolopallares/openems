package io.openems.edge.evse.chargepoint.zaptec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Instant;

import org.junit.Test;

import io.openems.edge.evse.chargepoint.zaptec.ZaptecObservationCache.Observation;
import io.openems.edge.evse.chargepoint.zaptec.ZaptecObservationCache.Source;

public class ZaptecObservationCacheTest {

    private static final Instant BASE =
            Instant.parse("2026-12-16T09:00:00Z");

    private static Observation observation(
            int id, String value, long timestamp,
            long receivedAt, Source source) {

        return new Observation(id, value,
                BASE.plusSeconds(timestamp),
                BASE.plusSeconds(receivedAt), source);
    }

    @Test
    public void testInitialRestSnapshot() {
        var cache = new ZaptecObservationCache();
        var rest = observation(710, "2", 0, 1, Source.REST);

        assertTrue(cache.update(rest));
        assertEquals(rest, cache.get(710));
        assertEquals(rest, cache.getRestObservation(710));
    }

    @Test
    public void testNewerAmqpOverridesRest() {
        var cache = new ZaptecObservationCache();
        var rest = observation(710, "2", 0, 1, Source.REST);
        var amqp = observation(710, "3", 2, 3, Source.AMQP);

        cache.update(rest);
        assertTrue(cache.update(amqp));

        assertEquals(amqp, cache.get(710));
        assertEquals(rest, cache.getRestObservation(710));
    }

    @Test
    public void testDelayedRestDoesNotOverwriteAmqp() {
        var cache = new ZaptecObservationCache();
        var amqp = observation(710, "3", 5, 6, Source.AMQP);
        var rest = observation(710, "2", 3, 8, Source.REST);

        cache.update(amqp);
        assertFalse(cache.update(rest));

        assertEquals(amqp, cache.get(710));
        assertEquals(rest, cache.getRestObservation(710));
    }

    @Test
    public void testDelayedAmqpDoesNotOverwriteRest() {
        var cache = new ZaptecObservationCache();
        var rest = observation(710, "3", 5, 6, Source.REST);
        var amqp = observation(710, "2", 3, 8, Source.AMQP);

        cache.update(rest);
        assertFalse(cache.update(amqp));
        assertEquals(rest, cache.get(710));
    }

    @Test
    public void testDuplicateAmqpIgnored() {
        var cache = new ZaptecObservationCache();
        var amqp = observation(710, "3", 5, 6, Source.AMQP);

        assertTrue(cache.update(amqp));
        assertFalse(cache.update(amqp));
    }

    @Test
    public void testEqualTimestampPrefersRest() {
        var cache = new ZaptecObservationCache();
        var amqp = observation(710, "3", 5, 6, Source.AMQP);
        var rest = observation(710, "2", 5, 8, Source.REST);

        cache.update(amqp);
        assertTrue(cache.update(rest));
        assertEquals(rest, cache.get(710));
        assertFalse(cache.update(amqp));
    }

    @Test
    public void testRestRefreshWithoutStateChange() {
        var cache = new ZaptecObservationCache();
        var first = observation(510, "32", 0, 1, Source.REST);
        var second = observation(510, "32", 0, 20, Source.REST);

        cache.update(first);
        assertTrue(cache.update(second));

        assertEquals(first.timestamp(), cache.get(510).timestamp());
        assertEquals(second.receivedAt(),
                cache.getRestObservation(510).receivedAt());
    }

    @Test
    public void testAmqpCannotConfirmRestWrite() {
        var cache = new ZaptecObservationCache();
        var rest = observation(510, "32", 0, 1, Source.REST);
        var amqp = observation(510, "0", 5, 6, Source.AMQP);

        cache.update(rest);
        cache.update(amqp);

        assertEquals("0", cache.get(510).value());
        assertEquals("32", cache.getRestObservation(510).value());
    }

    @Test
    public void testOlderRestConfirmationRejected() {
        var cache = new ZaptecObservationCache();
        var first = observation(510, "0", 5, 6, Source.REST);
        var second = observation(510, "32", 2, 8, Source.REST);

        cache.update(first);
        assertFalse(cache.update(second));
        assertEquals(first, cache.getRestObservation(510));
    }

    @Test
    public void testIndependentStates() {
        var cache = new ZaptecObservationCache();

        cache.update(observation(710, "3", 0, 1, Source.AMQP));
        cache.update(observation(513, "4140", 0, 1, Source.AMQP));

        assertEquals("3", cache.get(710).value());
        assertEquals("4140", cache.get(513).value());
        assertEquals(2, cache.snapshot().size());
    }

    @Test
    public void testClear() {
        var cache = new ZaptecObservationCache();

        cache.update(observation(710, "3", 0, 1, Source.REST));
        cache.clear();

        assertNull(cache.get(710));
        assertNull(cache.getRestObservation(710));
        assertTrue(cache.snapshot().isEmpty());
    }
}
