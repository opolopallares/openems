package io.openems.edge.tibber.smartcharging;
import static org.osgi.service.component.annotations.ConfigurationPolicy.REQUIRE;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.*;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;
import com.google.gson.JsonObject;
import io.openems.common.bridge.http.api.BridgeHttp;
import io.openems.common.bridge.http.api.BridgeHttpFactory;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.channel.BooleanWriteChannel;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
@Designate(ocd = Config.class, factory = true)
@Component(name = "Tibber.SmartCharging", immediate = true, configurationPolicy = REQUIRE)
@EventTopics(EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE)
public class TibberSmartChargingImpl extends AbstractOpenemsComponent implements TibberSmartCharging, OpenemsComponent, EventHandler {
    @Reference private BridgeHttpFactory httpBridgeFactory;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TibberSmartChargingImpl.class);
    private BridgeHttp bridge;
    private TibberApiClient api;
    private Config config;
    private boolean running, pending;
    private long lifecycleEpoch;
    private long lastPoll;
    private long lastSuccessfulStatus;
    private long lastFailure;
    private Boolean knownEnabled;
    private String knownStatus;

    private long statusGeneration;
    private volatile StatusSnapshot statusSnapshot =
            StatusSnapshot.unavailable();

    @Override
    public synchronized StatusSnapshot getStatusSnapshot() {
        var snapshot = this.statusSnapshot;

        if (!this.running || !this.isEnabled() || this.config == null) {
            return StatusSnapshot.unavailable(this.lifecycleEpoch);
        }

        long maxAgeSeconds =
                2L * Math.max(5, this.config.pollingIntervalSeconds())
                + Math.max(1, this.config.httpTimeoutSeconds());

        long ageNanos =
                System.nanoTime() - snapshot.observedAtNanos();

        if (ageNanos < 0
                || ageNanos > maxAgeSeconds * 1_000_000_000L) {
            return new StatusSnapshot(
                    snapshot.generation(),
                    null, null, null, true,
                    snapshot.observedAtNanos(),
                    snapshot.lifecycleEpoch());
        }

        return snapshot;
    }

    private void publishUnavailableSnapshot() {
        this.statusSnapshot = new StatusSnapshot(
                ++this.statusGeneration,
                null, null, null, true, System.nanoTime(),
                this.lifecycleEpoch);
    }
    private CompletableFuture<Void> activeCommand;
    private String activeCommandKey;
    private static final long RETRY_DELAY_MS = 15000L;
    public TibberSmartChargingImpl() {
        super(OpenemsComponent.ChannelId.values(), TibberSmartCharging.ChannelId.values());
        BooleanWriteChannel setEnabled = this.channel(TibberSmartCharging.ChannelId.SET_SMART_CHARGING_ENABLED);
        setEnabled.onSetNextWrite(value -> {
            LOG.debug("Tibber write callback: SetSmartChargingEnabled={}", value);
            if (value != null) this.setSmartChargingEnabled(value);
        });
        BooleanWriteChannel resume = this.channel(TibberSmartCharging.ChannelId.RESUME_SMART_CHARGING);
        resume.onSetNextWrite(value -> {
            LOG.debug("Tibber write callback: ResumeSmartCharging={}", value);
            if (Boolean.TRUE.equals(value)) this.resumeSmartCharging();
        });
    }
    @Activate private synchronized void activate(ComponentContext context, Config config) {
        super.activate(context, config.id(), config.alias(), config.enabled());
        this.config = config;
        this.bridge = this.httpBridgeFactory.get();
        this.api = new TibberApiClient(this.bridge, config.email(), config.password(), config.homeId(), config.vehicleId(), config.httpTimeoutSeconds());
        ++this.lifecycleEpoch;
        this.pending = false;
        this.activeCommand = null;
        this.activeCommandKey = null;
        this.publishUnavailableSnapshot();
        this.running = true;
        this.lastPoll = 0;
        this.lastSuccessfulStatus = 0;
        this.lastFailure = 0;
        this.knownEnabled = null;
        this.knownStatus = null;
        this.channel(TibberSmartCharging.ChannelId.COMMAND_FAILED).setNextValue(false);
    }
    @Deactivate protected synchronized void deactivate() {
        if (this.api != null) {
            this.api.disableMutations();
        }

        this.running = false;
        ++this.lifecycleEpoch;
        this.pending = false;
        this.activeCommand = null;
        this.activeCommandKey = null;
        this.publishUnavailableSnapshot();
        this.httpBridgeFactory.unget(this.bridge);
        super.deactivate();
    }
    @Override public synchronized void handleEvent(Event event) {
        if (!this.running || !this.isEnabled() || this.pending || !EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE.equals(event.getTopic())) return;
        long now = System.currentTimeMillis();
        if (now - this.lastPoll < Math.max(5, this.config.pollingIntervalSeconds()) * 1000L) return;
        this.execute(this.api::status, false);
    }
    @Override
    public synchronized String getOwnershipIdentity() {
        if (this.config == null
                || this.config.homeId().isBlank()
                || this.config.vehicleId().isBlank()) {
            throw new IllegalStateException("Tibber identity unavailable");
        }

        var identity = this.config.homeId() + "\\n"
                + this.config.vehicleId();

        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean freshStatus() {
        return this.knownEnabled != null && this.lastSuccessfulStatus > 0
                && System.currentTimeMillis() - this.lastSuccessfulStatus
                        < Math.max(5, this.config.pollingIntervalSeconds()) * 1000L;
    }
    @Override
    public synchronized CompletableFuture<DisableResult> disableForHandover() {
        if (!this.running || !this.isEnabled() || this.config.readOnly()) {
            return CompletableFuture.failedFuture(
                    new TibberCommandException(
                            TibberCommandException.Outcome.NOT_EXECUTED,
                            new IllegalStateException("Tibber unavailable or read-only")));
        }

        if (this.pending) {
            return CompletableFuture.failedFuture(
                    new TibberCommandException(
                            TibberCommandException.Outcome.NOT_EXECUTED,
                            new IllegalStateException("Tibber busy")));
        }

        if (this.lastFailure > 0
                && System.currentTimeMillis() - this.lastFailure < RETRY_DELAY_MS) {
            return CompletableFuture.failedFuture(
                    new TibberCommandException(
                            TibberCommandException.Outcome.NOT_EXECUTED,
                            new IllegalStateException("Tibber retry cooldown")));
        }

        var result = new java.util.concurrent.atomic.AtomicReference<DisableResult>();

        return this.execute(
                () -> this.api.disableForHandover().thenApply(response -> {
                    result.set(response.result());
                    return response.vehicle();
                }),
                true
        ).thenApply(ignored -> result.get());
    }

    @Override public synchronized CompletableFuture<Void> setSmartChargingEnabled(boolean enabled) {
        return this.command("enabled:" + enabled, () -> this.api.setEnabled(enabled),
                () -> this.freshStatus() && Boolean.valueOf(enabled).equals(this.knownEnabled)
                        && (enabled ? "on".equals(this.knownStatus) || "suspended".equals(this.knownStatus)
                                : "off".equals(this.knownStatus)));
    }
    @Override public synchronized CompletableFuture<Void> resumeSmartCharging() {
        return this.command("resume", this.api == null ? () -> CompletableFuture.failedFuture(new IllegalStateException("Not active")) : this.api::resume,
                () -> this.freshStatus() && Boolean.TRUE.equals(this.knownEnabled) && "on".equals(this.knownStatus));
    }
    private synchronized CompletableFuture<Void> command(String key, Supplier<CompletableFuture<JsonObject>> task,
            java.util.function.BooleanSupplier alreadyReached) {
        if (!this.running || !this.isEnabled() || this.config.readOnly()) {
            if (this.running) this.channel(TibberSmartCharging.ChannelId.COMMAND_FAILED).setNextValue(true);
            return CompletableFuture.failedFuture(new IllegalStateException("Tibber unavailable or read-only"));
        }
        if (this.pending) {
            if (key.equals(this.activeCommandKey) && this.activeCommand != null) return this.activeCommand;
            return CompletableFuture.failedFuture(new IllegalStateException("Tibber busy"));
        }
        if (alreadyReached.getAsBoolean()) {
            this.channel(TibberSmartCharging.ChannelId.COMMAND_FAILED).setNextValue(false);
            return CompletableFuture.completedFuture(null);
        }
        if (this.lastFailure > 0 && System.currentTimeMillis() - this.lastFailure < RETRY_DELAY_MS)
            return CompletableFuture.failedFuture(new IllegalStateException("Tibber retry cooldown"));
        this.activeCommandKey = key;
        var result = this.execute(task, true);
        this.activeCommand = result;
        result.whenComplete((v, e) -> {
            synchronized (this) {
                if (this.activeCommand == result) {
                    this.activeCommand = null;
                    this.activeCommandKey = null;
                }
            }
        });
        return result;
    }
    private synchronized CompletableFuture<Void> execute(Supplier<CompletableFuture<JsonObject>> task, boolean write) {
        if (!this.running || !this.isEnabled() || this.pending || (write && this.config.readOnly())) {
            if (write) LOG.warn("Tibber command rejected: running={}, enabled={}, pending={}, readOnly={}", this.running, this.isEnabled(), this.pending, this.config == null || this.config.readOnly());
            if (write && this.running) this.channel(TibberSmartCharging.ChannelId.COMMAND_FAILED).setNextValue(true);
            return CompletableFuture.failedFuture(new IllegalStateException("Tibber unavailable, busy or read-only"));
        }
        final long requestEpoch = this.lifecycleEpoch;
        this.pending = true;
        if (write) LOG.info("Tibber command execution started");
        CompletableFuture<JsonObject> future;
        try { future = task.get(); } catch (RuntimeException e) { future = CompletableFuture.failedFuture(e); }
        return future.thenAccept(v -> {
            synchronized (this) {
                if (this.running && this.lifecycleEpoch == requestEpoch) {
                    this.publish(v);
                }
            }
        }).whenComplete((v,e) -> {
            synchronized (this) {
                if (!this.running || this.lifecycleEpoch != requestEpoch) {
                    LOG.debug("Ignoring callback from previous Tibber lifecycle");
                    return;
                }

                this.pending = false;
                if (write && e == null) LOG.info("Tibber command completed successfully");
                if (e != null) LOG.warn("Tibber {} failed: {}", write ? "command" : "poll", e.getClass().getSimpleName());
                this.lastPoll = System.currentTimeMillis();
                if (e != null) {
                    this.knownEnabled = null;
                    this.knownStatus = null;
                    this.lastSuccessfulStatus = 0;
                    this.lastFailure = System.currentTimeMillis();
                    this.publishUnavailableSnapshot();
                } else {
                    this.lastFailure = 0;
                }
                this.channel(TibberSmartCharging.ChannelId.COMMUNICATION_FAILED).setNextValue(e != null);
                if (write) this.channel(TibberSmartCharging.ChannelId.COMMAND_FAILED).setNextValue(e != null);
                if (e != null) for (var id : TibberSmartCharging.ChannelId.values()) {
                    if (id != TibberSmartCharging.ChannelId.COMMUNICATION_FAILED && id != TibberSmartCharging.ChannelId.COMMAND_FAILED && id != TibberSmartCharging.ChannelId.SET_SMART_CHARGING_ENABLED && id != TibberSmartCharging.ChannelId.RESUME_SMART_CHARGING) this.channel(id).setNextValue((Object) null);
                }
            }
        });
    }
    private void publish(JsonObject v) {
        this.channel(TibberSmartCharging.ChannelId.SMART_CHARGING_ENABLED).setNextValue(TibberApiClient.enabled(v));
        this.channel(TibberSmartCharging.ChannelId.SMART_CHARGING_STATUS).setNextValue(string(v, "smartChargingStatus"));
        this.channel(TibberSmartCharging.ChannelId.CHARGING_STATUS).setNextValue(string(v, "chargingStatus"));
        var battery = v.has("battery") && v.get("battery").isJsonObject() ? v.getAsJsonObject("battery") : new JsonObject();
        this.channel(TibberSmartCharging.ChannelId.VEHICLE_SOC).setNextValue(battery.has("level") && !battery.get("level").isJsonNull() ? battery.get("level").getAsInt() : null);
        this.channel(TibberSmartCharging.ChannelId.RESUME_SMART_CHARGING_AVAILABLE).setNextValue(TibberApiClient.resumeAction(v) != null);
        this.knownEnabled = TibberApiClient.enabled(v);
        this.knownStatus = string(v, "smartChargingStatus");
        this.lastSuccessfulStatus = System.currentTimeMillis();

        this.statusSnapshot = new StatusSnapshot(
                ++this.statusGeneration,
                this.knownEnabled,
                this.knownStatus,
                string(v, "chargingStatus"),
                false,
                System.nanoTime(),
                this.lifecycleEpoch);
    }
    private static String string(JsonObject v, String key) { return v.has(key) && !v.get(key).isJsonNull() ? v.get(key).getAsString() : null; }
}
