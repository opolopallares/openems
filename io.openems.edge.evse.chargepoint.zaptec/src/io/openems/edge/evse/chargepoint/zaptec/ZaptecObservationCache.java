package io.openems.edge.evse.chargepoint.zaptec;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

final class ZaptecObservationCache {

    enum Source {
        REST,
        AMQP
    }

    record Observation(
            int stateId,
            String value,
            Instant timestamp,
            Instant receivedAt,
            Source source) {

        Observation {
            if (stateId < 0) {
                throw new IllegalArgumentException("Invalid state ID");
            }
            Objects.requireNonNull(value);
            Objects.requireNonNull(timestamp);
            Objects.requireNonNull(receivedAt);
            Objects.requireNonNull(source);
        }
    }

    private final Map<Integer, Observation> observations =
            new HashMap<>();

    private final Map<Integer, Observation> restObservations =
            new HashMap<>();

    synchronized boolean update(Observation incoming) {
        Objects.requireNonNull(incoming);

        if (incoming.source() == Source.REST) {
            var previous = this.restObservations.get(
                    incoming.stateId());

            if (shouldReplace(previous, incoming)) {
                this.restObservations.put(
                        incoming.stateId(), incoming);
            }
        }

        var previous = this.observations.get(incoming.stateId());

        if (!shouldReplace(previous, incoming)) {
            return false;
        }

        this.observations.put(incoming.stateId(), incoming);
        return true;
    }

    private static boolean shouldReplace(
            Observation previous, Observation incoming) {

        if (previous == null) {
            return true;
        }

        int comparison = incoming.timestamp()
                .compareTo(previous.timestamp());

        if (comparison != 0) {
            return comparison > 0;
        }

        if (previous.source() != incoming.source()) {
            return incoming.source() == Source.REST;
        }

        return incoming.source() == Source.REST
                && incoming.receivedAt().isAfter(
                        previous.receivedAt());
    }

    synchronized Observation get(int stateId) {
        return this.observations.get(stateId);
    }

    synchronized Observation getRestObservation(int stateId) {
        return this.restObservations.get(stateId);
    }

    synchronized Map<Integer, Observation> snapshot() {
        return Map.copyOf(this.observations);
    }

    synchronized void clear() {
        this.observations.clear();
        this.restObservations.clear();
    }
}
