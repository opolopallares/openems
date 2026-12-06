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
