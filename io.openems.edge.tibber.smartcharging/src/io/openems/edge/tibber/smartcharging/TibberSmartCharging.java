package io.openems.edge.tibber.smartcharging;
import java.util.concurrent.CompletableFuture;
import io.openems.common.types.OpenemsType;
import io.openems.common.channel.AccessMode;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;
public interface TibberSmartCharging extends OpenemsComponent {
    enum ChannelId implements io.openems.edge.common.channel.ChannelId {
        SMART_CHARGING_ENABLED(Doc.of(OpenemsType.BOOLEAN)),
        SMART_CHARGING_STATUS(Doc.of(OpenemsType.STRING)),
        CHARGING_STATUS(Doc.of(OpenemsType.STRING)),
        VEHICLE_SOC(Doc.of(OpenemsType.INTEGER)),
        RESUME_SMART_CHARGING_AVAILABLE(Doc.of(OpenemsType.BOOLEAN)),
        COMMUNICATION_FAILED(Doc.of(OpenemsType.BOOLEAN)),
        COMMAND_FAILED(Doc.of(OpenemsType.BOOLEAN)),
        SET_SMART_CHARGING_ENABLED(Doc.of(OpenemsType.BOOLEAN).accessMode(AccessMode.WRITE_ONLY)),
        RESUME_SMART_CHARGING(Doc.of(OpenemsType.BOOLEAN).accessMode(AccessMode.WRITE_ONLY));
        private final Doc doc;
        ChannelId(Doc doc) { this.doc = doc; }
        @Override public Doc doc() { return this.doc; }
    }
    /**
     * Immutable, consistent snapshot of Tibber communication and vehicle state.
     *
     * Generation advances after each completed communication attempt.
     * The observation timestamp uses the monotonic system clock.
     * The lifecycle epoch identifies the component activation lifecycle.
     */
    record StatusSnapshot(
            long generation,
            Boolean enabled,
            String status,
            String chargingStatus,
            boolean communicationFailed,
            long observedAtNanos,
            long lifecycleEpoch) {

        public StatusSnapshot(
                long generation,
                Boolean enabled,
                String status,
                String chargingStatus,
                boolean communicationFailed,
                long observedAtNanos) {
            this(generation, enabled, status, chargingStatus,
                    communicationFailed, observedAtNanos, 0L);
        }

        public static StatusSnapshot unavailable() {
            return unavailable(0L);
        }

        public static StatusSnapshot unavailable(long lifecycleEpoch) {
            return new StatusSnapshot(
                    0L, null, null, null, true,
                    System.nanoTime(), lifecycleEpoch);
        }

        public boolean isValid() {
            return !this.communicationFailed
                    && this.enabled != null
                    && (Boolean.TRUE.equals(this.enabled)
                            ? "on".equals(this.status)
                                    || "suspended".equals(this.status)
                            : "off".equals(this.status));
        }
    }

    /**
     * Returns an atomic snapshot independent of the process image.
     *
     * @return the latest communication snapshot
     */
    default StatusSnapshot getStatusSnapshot() {
        return StatusSnapshot.unavailable();
    }

    enum DisableResult {
        DISABLED_BY_REQUEST,
        ALREADY_DISABLED,
        SUSPENDED
    }

    CompletableFuture<DisableResult> disableForHandover();

    CompletableFuture<Void> setSmartChargingEnabled(boolean enabled);
    CompletableFuture<Void> resumeSmartCharging();

    /**
     * Returns a stable identity for the configured Tibber home and vehicle.
     *
     * @return the ownership identity
     */
    String getOwnershipIdentity();

}
