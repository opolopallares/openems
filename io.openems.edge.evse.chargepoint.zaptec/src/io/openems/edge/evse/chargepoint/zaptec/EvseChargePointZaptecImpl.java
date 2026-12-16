package io.openems.edge.evse.chargepoint.zaptec;

import static org.osgi.service.component.annotations.ConfigurationPolicy.REQUIRE;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Pattern;
import io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchDirection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.evse.api.common.ApplySetPoint;
import io.openems.edge.common.type.Phase.SingleOrThreePhase;
import java.util.concurrent.CompletableFuture;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.common.bridge.http.api.BridgeHttp;
import io.openems.common.bridge.http.api.BridgeHttpFactory;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.channel.BooleanWriteChannel;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointAbilities;
import io.openems.edge.evse.api.chargepoint.Profile.ChargePointActions;
import io.openems.edge.evse.api.chargepoint.EvseChargePoint;
import io.openems.edge.meter.api.ElectricityMeter;
import io.openems.edge.meter.api.PhaseRotation;

@Designate(ocd = Config.class, factory = true)
@Component(
        name = "Evse.ChargePoint.Zaptec",
        immediate = true,
        configurationPolicy = REQUIRE)
@EventTopics(EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE)
public class EvseChargePointZaptecImpl extends AbstractOpenemsComponent
        implements EvseChargePointZaptec, EvseChargePoint,
                OpenemsComponent, ElectricityMeter, EventHandler {

    @Reference
    private BridgeHttpFactory httpBridgeFactory;

    @Reference
    private ComponentManager componentManager;

    private BridgeHttp httpBridge;
    private ZaptecApiClient api;

    private volatile ZaptecServiceBusClient serviceBusClient;

    private final ZaptecObservationCache observationCache =
            new ZaptecObservationCache();

    private volatile Object serviceBusGeneration;

    private volatile long synchronizedConnectionGeneration = -1L;

    private long cacheConnectionGeneration = -1L;

    private volatile long synchronizationRevision;

    private enum TelemetryMode {
        REST_ONLY,
        SYNCHRONIZING,
        AMQP_ACTIVE,
        REST_FALLBACK
    }

    private TelemetryMode getTelemetryMode() {
        var client = this.serviceBusClient;

        if (this.config == null || !this.config.enableServiceBus()) {
            return TelemetryMode.REST_ONLY;
        }

        if (client == null
                || client.getStatus()
                    != ZaptecServiceBusClient.Status.CONNECTED) {
            return TelemetryMode.REST_FALLBACK;
        }

        if (this.synchronizedConnectionGeneration
                != client.getConnectionGeneration()) {
            return TelemetryMode.SYNCHRONIZING;
        }

        return TelemetryMode.AMQP_ACTIVE;
    }
    private volatile Config config;
    private volatile boolean running;
    private volatile boolean requestPending;
    private volatile long lastPoll;
    private volatile int chargerState = -1;
    private volatile long lastSuccessfulPoll;

    private volatile boolean installationRequestPending;
    private volatile boolean installationRestPollRequested = true;
    private long installationRevision;
    private long installationRefreshDeadline;

    private boolean isExpectedInstallationRefreshPending() {
        return this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE
                && this.installationRefreshDeadline > 0
                && this.componentManager.getClock().millis()
                        < this.installationRefreshDeadline;
    }

    private synchronized void invalidateInstallationSnapshot() {
        this.installationRevision++;
        this.installationRefreshDeadline = 0L;
        this.lastSuccessfulInstallationPoll = 0L;
        this.successfulInstallationPollStartedAt = 0L;
        this.requestInstallationRestPoll();
    }

    private synchronized void requestInstallationRestPoll() {
        this.installationRestPollRequested = true;
    }
    private volatile long lastSuccessfulInstallationPoll;
    private Integer installationAvailableCurrentMa;
    private Integer installationAvailableCurrentL1Ma;
    private Integer installationAvailableCurrentL2Ma;
    private Integer installationAvailableCurrentL3Ma;
    private Integer installationMaxCurrentMa;
    private int installationChargerCount = -1;
    private int installationCurrentMode = -1;
    private long installationPollStartedAt;
    private long successfulInstallationPollStartedAt;
    private long lastStopWrite;
    private boolean writePending;
    private boolean preparingExternalControl;
    private long externalPreparationAcceptedAt;

    private boolean preparingLocalControl;
    private long localPreparationAcceptedAt;
    private long localPreparationGeneration;

    private ZaptecTakeoverStore takeoverStore;
    private Integer takeoverOriginalCurrentMa;
    private boolean takeoverStoreFault;

    private enum TakeoverGuardState {
        IDLE,
        LOCKING,
        LOCKED,
        ZEROING,
        UNLOCKING,
        READY,
        RECOVERY,
        FAULT
    }

    private TakeoverGuardState takeoverGuardState =
            TakeoverGuardState.IDLE;

    private long takeoverGuardAcceptedAt;
    private long takeoverGuardLastWrite;
    private Instant takeoverGuardTimestampBeforeWrite;

    private long takeoverRecoveryLastPoll;
    private int takeoverRecoveryMatchingPolls;
    private long takeoverRecoveryStartedAt;
    private boolean takeoverRestoreExternalOwner;
    private long takeoverRestoreLastWrite;
    private long takeoverRestoreAcceptedAt;
    private Instant takeoverRestoreTimestampBeforeWrite;

    private volatile boolean externalControlActive;
    private volatile boolean controlSuspended;
    private int phaseMode = -1;
    private Instant phaseModeTimestamp;
    private Instant phaseModeTimestampBeforeWrite;
    private Integer installationPhaseSwitchCurrentMa;
    private int phaseTarget = -1;
    private long phaseDeadline;
    private long phaseAcceptedAt;
    private long lastPhaseWrite;
    private boolean phaseFailed;
    private boolean phaseAbortLatched;
    private Instant chargerStateTimestamp;
    private Instant chargerStateTimestampAtAbort;
    private static final Pattern CP = Pattern.compile("\\bCP:\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern TEMP = Pattern.compile("T_EM:\\s*([-0-9.]+)\\s+([-0-9.]+)\\s+([-0-9.]+)\\s+T_M:\\s*([-0-9.]+)\\s+([-0-9.]+)");
    private long lastWrite;
    private static final long POST_PHASE_WINDOW_MS = 60_000L;
    private static final long POST_PHASE_UPDATE_INTERVAL_MS = 10_000L;
    private long postPhaseCurrentUpdateUntil;
    private static final long POST_PHASE_READY_WINDOW_MS = 30_000L;
    private long postPhaseReadyUntil;
    private int currentWriteFailures;
    private long currentRetryAt;
    private Integer lastAcceptedCurrent;
    private Integer reportedCurrentMa;
    private Instant reportedCurrentTimestamp;
    private long successfulChargerPollStartedAt;

    /**
     * Control observations obtained exclusively through REST.
     * AMQP observations must never modify this snapshot.
     */
    private record RestControlSnapshot(
            int chargerState,
            Instant chargerStateTimestamp,
            Boolean finalStopActive,
            Instant finalStopTimestamp,
            Integer reportedCurrentMa,
            Instant reportedCurrentTimestamp,
            int phaseMode,
            Instant phaseModeTimestamp,
            long pollStartedAt,
            long receivedAt) {
    }

    private volatile RestControlSnapshot restControlSnapshot;
    private Boolean finalStopActive;
    private long resumeStatePoll;
    private long lastResume;
    private int resumeAttempts;
    private boolean resumeFailed;
    private long currentAcceptedAt;

    private static final Logger LOG = LoggerFactory.getLogger(EvseChargePointZaptecImpl.class);

    public EvseChargePointZaptecImpl() {
        super(
                OpenemsComponent.ChannelId.values(),
                ElectricityMeter.ChannelId.values(),
                EvseChargePoint.ChannelId.values(),
                EvseChargePointZaptec.ChannelId.values());
        BooleanWriteChannel external = this.channel(EvseChargePointZaptec.ChannelId.SET_EXTERNAL_CONTROL_ACTIVE);
        external.onSetNextWrite(value -> {
            if (value != null) this.setExternalControlActive(value);
        });
    }

    @Activate
    void activate(ComponentContext context, Config config) {
        super.activate(context, config.id(), config.alias(), config.enabled());
        this.config = config;
        this.lastPhaseWrite = this.componentManager.getClock().millis();
        this.externalControlActive = config.startWithExternalControl();
        this.controlSuspended = false;
        this.httpBridge = this.httpBridgeFactory.get();
        this.api = new ZaptecApiClient(
                this.httpBridge,
                config.username(),
                config.password(),
                config.chargerId(),
                config.httpTimeoutSeconds());
        this.initializeTakeoverStore();

        this.installationRequestPending = false;
        this.installationPollStartedAt = 0L;
        this.invalidateInstallationSnapshot();

        this.requestPending = false;
        this.lastPoll = 0L;
        this.lastSuccessfulPoll = 0L;
        this.successfulChargerPollStartedAt = 0L;
        this.restControlSnapshot = null;
        this.chargerRestPollRequested = true;

        this.lastAcceptedCurrent = null;
        this.currentAcceptedAt = 0L;

        this.running = true;
        this.startServiceBus();
    }

    ZaptecServiceBusClient createServiceBusClient(
            ZaptecServiceBusClient.Credentials credentials,
            String chargerId,
            java.util.function.Consumer<ZaptecMessageDecoder.Observation>
                    observationConsumer) {

        return new ZaptecServiceBusClient(
                credentials, chargerId, observationConsumer);
    }

    private synchronized void startServiceBus() {
        this.stopServiceBus();

        if (!this.config.enabled()
                || !this.config.enableServiceBus()) {
            return;
        }

        if (this.config.serviceBusHost().isBlank()
                || this.config.serviceBusTopic().isBlank()
                || this.config.serviceBusSubscription().isBlank()
                || this.config.serviceBusUsername().isBlank()
                || this.config.serviceBusPassword().isBlank()
                || this.config.chargerId().isBlank()) {
            LOG.warn("Zaptec Service Bus configuration incomplete; "
                    + "using REST");
            return;
        }

        try {
            var credentials =
                    new ZaptecServiceBusClient.Credentials(
                            this.config.serviceBusHost().trim(),
                            this.config.serviceBusTopic().trim()
                                    + "/subscriptions/"
                                    + this.config.serviceBusSubscription().trim(),
                            this.config.serviceBusUsername(),
                            this.config.serviceBusPassword());

            var generation = new Object();
            this.serviceBusGeneration = generation;

            this.serviceBusClient =
                    this.createServiceBusClient(
                            credentials,
                            this.config.chargerId(),
                            observation -> this.acceptServiceBusObservation(
                                    generation, observation));

            this.serviceBusClient.start();

        } catch (RuntimeException e) {
            this.stopServiceBus();
            LOG.warn("Zaptec Service Bus initialization failed; "
                    + "using REST");
        }
    }

    /**
     * Invalidate observations from a previous connection.
     * Called under the component monitor.
     */
    private synchronized void refreshServiceBusConnection() {
        var client = this.serviceBusClient;

        long generation =
                client != null
                        && client.getStatus()
                            == ZaptecServiceBusClient.Status.CONNECTED
                ? client.getConnectionGeneration()
                : -1L;

        if (generation == this.cacheConnectionGeneration) {
            return;
        }

        this.clearDiagnosticTelemetry();
        this.chargeEndRefreshDueAt = 0L;
        this.observationCache.clear();
        this.synchronizedConnectionGeneration = -1L;
        this.synchronizationRevision++;
        this.cacheConnectionGeneration = generation;

        this.installationRefreshDeadline = 0L;
        this.lastSuccessfulInstallationPoll = 0L;
        this.successfulInstallationPollStartedAt = 0L;
        this.requestInstallationRestPoll();

        this.lastSuccessfulPoll = 0L;
        this.successfulChargerPollStartedAt = 0L;
        this.restControlSnapshot = null;
        this.chargerRestPollRequested = true;

        LOG.info(
                "Zaptec Service Bus cache reset: generation={}",
                generation);
    }

    private static boolean isValidControlObservation(
            int stateId, String value) {

        try {
            return switch (stateId) {
                case 710 -> {
                    int state = Integer.parseInt(value);
                    yield state >= 1 && state <= 5;
                }
                case 718 -> {
                    int state = Integer.parseInt(value);
                    yield state == 0 || state == 1;
                }
                case 510 -> {
                    double amps = Double.parseDouble(value);
                    yield Double.isFinite(amps)
                            && amps >= 0 && amps <= 32;
                }
                case 519 -> {
                    int mode = Integer.parseInt(value);
                    yield mode == 1 || mode == 4;
                }
                default -> true;
            };
        } catch (RuntimeException e) {
            return false;
        }
    }

    private synchronized void invalidateServiceBusSynchronization(
            int stateId) {

        this.clearDiagnosticTelemetry();
        this.chargeEndRefreshDueAt = 0L;
        this.synchronizedConnectionGeneration = -1L;
        this.synchronizationRevision++;
        this.observationCache.clear();
        this.lastSuccessfulPoll = 0L;

        this.installationRefreshDeadline = 0L;
        this.lastSuccessfulInstallationPoll = 0L;
        this.successfulInstallationPollStartedAt = 0L;
        this.requestInstallationRestPoll();
        this.successfulChargerPollStartedAt = 0L;
        this.restControlSnapshot = null;
        this.chargerRestPollRequested = true;

        LOG.warn(
                "Zaptec invalid control observation {}; "
                + "REST synchronization required",
                stateId);
    }

    private synchronized void acceptServiceBusObservation(
            Object generation,
            ZaptecMessageDecoder.Observation observation) {

        if (!this.running
                || this.serviceBusGeneration != generation) {
            return;
        }

        this.refreshServiceBusConnection();

        if (this.cacheConnectionGeneration <= 0) {
            return;
        }

        if (!isValidControlObservation(
                observation.stateId(),
                observation.valueAsString())) {

            this.invalidateServiceBusSynchronization(
                    observation.stateId());
            return;
        }

        var previous = this.observationCache.snapshot()
                .get(observation.stateId());

        this.observationCache.update(
                new ZaptecObservationCache.Observation(
                        observation.stateId(),
                        observation.valueAsString(),
                        observation.timestamp(),
                        this.componentManager.getClock().instant(),
                        ZaptecObservationCache.Source.AMQP));

        var accepted = this.observationCache.snapshot()
                .get(observation.stateId());

        if (accepted == null || accepted.equals(previous)) {
            return;
        }

        if (isChargingMeasurement(accepted.stateId())) {
            var state = this.observationCache.snapshot().get(710);

            if (isNonChargingObservation(state)
                    && accepted.timestamp().isAfter(state.timestamp())
                    && isPositiveChargingMeasurement(accepted)
                    && this.chargeEndRefreshDueAt == 0L) {

                this.chargeEndRefreshDueAt =
                        this.componentManager.getClock().millis()
                        + CHARGE_END_REFRESH_DELAY_MS;

                LOG.debug(
                        "Zaptec contradictory charging measurement {}; "
                        + "delayed REST refresh scheduled",
                        accepted.stateId());
            }
        }

        if (observation.stateId() == 710
                && "3".equals(accepted.value())) {
            this.chargeEndRefreshDueAt = 0L;
        }

        if (observation.stateId() == 710
                && isNonChargingObservation(accepted)
                && (previous == null
                        || !previous.value().equals(accepted.value()))) {

            this.chargeEndRefreshDueAt =
                    this.componentManager.getClock().millis()
                    + CHARGE_END_REFRESH_DELAY_MS;

            LOG.debug(
                    "Zaptec charger REST refresh scheduled "
                    + "after non-charging state transition");
        }
    }

    private synchronized void stopServiceBus() {
        this.chargeEndRefreshDueAt = 0L;
        this.lastChargeEndTimestamp = null;
        this.serviceBusGeneration = null;
        this.synchronizationRevision++;
        this.synchronizedConnectionGeneration = -1L;
        this.cacheConnectionGeneration = -1L;

        this.invalidateInstallationSnapshot();

        var client = this.serviceBusClient;
        this.serviceBusClient = null;

        if (client != null) {
            client.close();
        }

        this.observationCache.clear();
    }

    private synchronized void initializeTakeoverStore() {
        this.takeoverStore = null;
        this.takeoverOriginalCurrentMa = null;
        this.takeoverStoreFault = false;
        this.takeoverGuardState = TakeoverGuardState.IDLE;

        if (this.config.chargerId().isBlank()
                || this.config.installationId().isBlank()) {
            return;
        }

        try {
            this.takeoverStore = new ZaptecTakeoverStore(
                    this.config.takeoverStateDirectory(),
                    this.config.id(),
                    this.config.chargerId(),
                    this.config.installationId());

            this.takeoverOriginalCurrentMa =
                    this.takeoverStore.load();

            if (this.takeoverOriginalCurrentMa != null) {
                this.takeoverGuardState =
                        TakeoverGuardState.RECOVERY;

                this.externalControlActive = true;
                this.controlSuspended = true;

                LOG.warn(
                        "Zaptec takeover recovery pending: "
                        + "original charger limit={} mA",
                        this.takeoverOriginalCurrentMa);
            }

        } catch (IOException | RuntimeException e) {
            this.takeoverStoreFault = true;
            this.takeoverGuardState =
                    TakeoverGuardState.FAULT;

            this.externalControlActive = true;
            this.controlSuspended = true;

            LOG.error(
                    "Zaptec takeover store initialization failed",
                    e);
        }
    }

    @Deactivate
    protected void deactivate() {
        this.running = false;
        this.stopServiceBus();
        this.restControlSnapshot = null;
        this.lastSuccessfulPoll = 0L;
        this.successfulChargerPollStartedAt = 0L;
        this.cancelLocalControlPreparation();
        this.httpBridgeFactory.unget(this.httpBridge);
        this.httpBridge = null;
        super.deactivate();
    }

    @Override
    public void handleEvent(Event event) {
        if (!this.running || !this.isEnabled()
                || !EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE
                        .equals(event.getTopic())) {
            return;
        }

        this.refreshServiceBusConnection();
        this.applyServiceBusTelemetry();
        this.updateServiceBusDiagnostics();
        this.updateRestDiagnostics();
        this.checkPhaseSwitchTimeout();
        this.updatePhaseDiagnostics();
        this.updateChargingReadiness();
        this.updateInstallationDiagnostics();
        this.channel(EvseChargePointZaptec.ChannelId.REST_COMMUNICATION_HEALTHY)
                .setNextValue(this.isRestCommunicationHealthy());
        this.channel(EvseChargePointZaptec.ChannelId.EXTERNAL_CONTROL_ACTIVE).setNextValue(this.externalControlActive);
        this.channel(EvseChargePointZaptec.ChannelId.CONTROL_SUSPENDED).setNextValue(this.controlSuspended);
        this.channel(EvseChargePointZaptec.ChannelId.CONTROL_QUIESCENT).setNextValue(this.isControlQuiescent());
        long now = this.componentManager.getClock().millis();

        this.pollInstallationIfDue(now);

        if (!this.tryBeginChargerRestPoll(now)) {
            return;
        }

        final long pollSynchronizationRevision =
                this.synchronizationRevision;

        final var pollClient = this.serviceBusClient;
        final long pollConnectionGeneration =
                pollClient != null
                        && pollClient.getStatus()
                            == ZaptecServiceBusClient.Status.CONNECTED
                ? pollClient.getConnectionGeneration()
                : -1L;

        final var chargerPollApi = this.api;
        CompletableFuture<JsonArray> future =
                chargerPollApi.getChargerState();

        future.whenComplete((states, error) -> {
            synchronized (this) {
            try {
                if (!this.running || chargerPollApi != this.api) {
                    return;
                }
                if (error != null) {
                    this.lastSuccessfulPoll = 0;
                    this.chargerRestPollRequested = true;
                    this.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED)
                            .setNextValue(false);
                    return;
                }

                synchronized (this) {
                    this.refreshServiceBusConnection();

                    if (pollSynchronizationRevision
                            != this.synchronizationRevision) {

                        this.lastSuccessfulPoll = 0L;

                        this.channel(
                                EvseChargePointZaptec.ChannelId.API_CONNECTED)
                                .setNextValue(false);

                        return;
                    }

                    final boolean sameConnection =
                            pollSynchronizationRevision
                                == this.synchronizationRevision
                            && pollConnectionGeneration > 0
                            && pollClient == this.serviceBusClient
                            && pollClient.getStatus()
                                == ZaptecServiceBusClient.Status.CONNECTED
                            && pollClient.getConnectionGeneration()
                                == pollConnectionGeneration
                            && this.cacheConnectionGeneration
                                == pollConnectionGeneration;

                    this.processStates(states, sameConnection);

                    if (sameConnection
                            && this.cacheConnectionGeneration
                                == pollConnectionGeneration
                            && pollClient == this.serviceBusClient
                            && pollClient.getStatus()
                                == ZaptecServiceBusClient.Status.CONNECTED
                            && pollClient.getConnectionGeneration()
                                == pollConnectionGeneration
                            && (this.restControlSnapshot != null
                            && this.hasCompleteServiceBusSnapshot())) {

                        if (this.synchronizedConnectionGeneration
                                != pollConnectionGeneration) {
                            this.synchronizedConnectionGeneration =
                                    pollConnectionGeneration;

                            LOG.info(
                                    "Zaptec Service Bus synchronized: generation={}",
                                    pollConnectionGeneration);
                        }
                    }

                    if (pollSynchronizationRevision
                            == this.synchronizationRevision) {

                        this.successfulChargerPollStartedAt = now;
                        this.lastSuccessfulPoll =
                                this.componentManager.getClock().millis();

                        this.applyServiceBusTelemetry();

                    } else {
                        this.lastSuccessfulPoll = 0L;
                    }
                }
                this.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED)
                        .setNextValue(true);
            } catch (RuntimeException e) {
                this.lastSuccessfulPoll = 0;
                this.chargerRestPollRequested = true;
                this.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED)
                        .setNextValue(false);
                LOG.warn("Zaptec charger state processing failed", e);
            } finally {
                if (chargerPollApi == this.api) {
                    this.requestPending = false;
                }
            }
            }
        });
    }

    private synchronized void updatePhaseTimeoutState(long now) {
        if (this.phaseTarget != -1) {
            if (!this.phaseFailed && now >= this.phaseDeadline) {
                this.phaseFailed = true;
                LOG.warn("Zaptec phase switch timed out: target={}", this.phaseTarget);
            }

            final long abortTimeout = Math.max(
                    Math.max(30L, this.config.phaseSwitchTimeoutSeconds()) + 1L,
                    this.config.phaseSwitchAbortTimeoutSeconds()) * 1000L;

            if (!this.phaseAbortLatched
                    && now - this.lastPhaseWrite >= abortTimeout) {
                this.phaseAbortLatched = true;
                this.chargerStateTimestampAtAbort = Instant.ofEpochMilli(now);
                this.phaseFailed = true;
                LOG.error("Zaptec phase switch hard timeout; charging blocked");
            }
        }
    }

    private synchronized void checkPhaseSwitchTimeout() {
        if (!this.running
                || !this.isEnabled()
                || this.isReadOnly()
                || this.isTakeoverRecoveryPending()
                || this.preparingLocalControl) {
            return;
        }

        final long now = this.componentManager.getClock().millis();

        this.updatePhaseTimeoutState(now);

        if (!this.phaseAbortLatched || this.preparingExternalControl
                || this.writePending
                || !this.hasInstallationControlCapability()) {
            return;
        }

        if (this.isInstallationCurrentConfirmed(0)
                && Integer.valueOf(0).equals(this.lastAcceptedCurrent)
                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
            return;
        }

        final long confirmationTimeout = Math.max(
                30L, 3L * this.config.pollingIntervalSeconds()) * 1000L;

        if (Integer.valueOf(0).equals(this.lastAcceptedCurrent)
                && this.currentAcceptedAt > 0
                && now - this.currentAcceptedAt < confirmationTimeout) {
            return;
        }

        if (now - this.lastStopWrite < 10000L) {
            return;
        }

        this.lastStopWrite = now;
        this.lastWrite = now;
        this.writePending = true;

        this.api.setAvailableCurrent(this.config.installationId(), 0)
                .whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;
                        this.requestInstallationRestPoll();
                        if (!this.running) {
                            return;
                        }
                        if (error == null) {
                            this.lastAcceptedCurrent =
                                    this.externalControlActive ? null : 0;
                            this.currentAcceptedAt = this.componentManager.getClock().millis();
                            LOG.info("Zaptec hard timeout stop accepted");
                        } else {
                            this.lastAcceptedCurrent = null;
                            LOG.warn("Zaptec hard timeout stop failed", error);
                        }
                    }
                });
    }

    private volatile boolean chargerRestPollRequested;

    private static final long CHARGE_END_REFRESH_DELAY_MS = 10_000L;

    private long chargeEndRefreshDueAt = 0L;

    /**
     * Atomically check and consume a charger REST polling request.
     * Requests arriving after this reservation remain pending.
     */
    private synchronized boolean tryBeginChargerRestPoll(long now) {
        if (!this.isChargerRestPollRequired()) {
            return false;
        }

        if (this.requestPending
                || now - this.lastPoll
                        < this.config.pollingIntervalSeconds()
                                * 1000L) {
            return false;
        }

        this.requestPending = true;
        this.chargerRestPollRequested = false;
        this.lastPoll = now;

        return true;
    }

    private synchronized boolean isChargerRestPollRequired() {
        if (this.chargeEndRefreshDueAt > 0
                && this.componentManager.getClock().millis()
                        >= this.chargeEndRefreshDueAt) {

            this.chargeEndRefreshDueAt = 0L;
            this.chargerRestPollRequested = true;

            LOG.debug(
                    "Zaptec delayed charger REST refresh is due");
        }

        if (this.getTelemetryMode() != TelemetryMode.AMQP_ACTIVE) {
            return true;
        }

        return this.chargerRestPollRequested
                || this.takeoverOriginalCurrentMa != null
                || this.takeoverGuardState != TakeoverGuardState.IDLE
                || this.preparingLocalControl
                || this.preparingExternalControl
                || this.phaseTarget != -1
                || this.phaseAbortLatched
                || (!this.externalControlActive
                        && this.config.resumeExternalStop()
                        && this.chargerState == 5
                        && Boolean.TRUE.equals(this.finalStopActive));
    }

    private boolean hasUnconfirmedInstallationCurrent() {
        return this.lastAcceptedCurrent != null
                && this.currentAcceptedAt > 0
                && (this.successfulInstallationPollStartedAt
                        <= this.currentAcceptedAt
                    || !this.matchesKnownInstallationCurrent(
                            this.lastAcceptedCurrent));
    }

    private synchronized boolean isInstallationRestPollRequired() {
        if (this.getTelemetryMode() != TelemetryMode.AMQP_ACTIVE) {
            return true;
        }

        if (this.installationRestPollRequested
                || !this.hasKnownInstallationState()) {
            return true;
        }

        if (this.takeoverOriginalCurrentMa != null
                || this.takeoverGuardState != TakeoverGuardState.IDLE
                || this.preparingLocalControl
                || this.preparingExternalControl
                || this.phaseTarget != -1
                || this.phaseAbortLatched) {
            return true;
        }

        if (this.hasUnconfirmedInstallationCurrent()) {
            return true;
        }

        return !this.externalControlActive
                && this.config.resumeExternalStop()
                && this.chargerState == 5
                && Boolean.TRUE.equals(this.finalStopActive);
    }

    private synchronized void pollInstallationIfDue(long now) {
        if (!this.isInstallationRestPollRequired()) {
            return;
        }

        if (this.installationRequestPending
                || now - this.installationPollStartedAt
                        < this.config.pollingIntervalSeconds()
                                * 1000L) {
            return;
        }

        this.pollInstallation();
    }

    private synchronized void pollInstallation() {
        if (this.installationRequestPending
                || this.config.installationId().isBlank()) {
            return;
        }

        this.installationRequestPending = true;
        this.installationRestPollRequested = false;
        this.installationPollStartedAt = this.componentManager.getClock().millis();

        final long pollRevision = this.synchronizationRevision;
        final long pollInstallationRevision = this.installationRevision;
        final var pollApi = this.api;

        pollApi.getInstallationSettings(this.config.installationId())
                .whenComplete((settings, error) -> {
                    synchronized (this) {
                        try {
                            if (!this.running) {
                                return;
                            }

                            if (pollApi != this.api) {
                                return;
                            }

                            this.refreshServiceBusConnection();

                            if (pollRevision
                                    != this.synchronizationRevision
                                    || pollInstallationRevision
                                        != this.installationRevision) {
                                this.lastSuccessfulInstallationPoll = 0L;
                                this.successfulInstallationPollStartedAt = 0L;
                                this.requestInstallationRestPoll();

                                LOG.debug(
                                        "Discarding obsolete Zaptec installation snapshot");
                                return;
                            }

                            if (error != null) {
                                this.lastSuccessfulInstallationPoll = 0;
                                this.installationRefreshDeadline = 0L;
                                this.requestInstallationRestPoll();
                                LOG.warn("Zaptec installation poll failed: "
                                        + error.getClass().getSimpleName());
                                return;
                            }

                            this.processInstallationSettings(settings);
                        } catch (RuntimeException e) {
                            this.lastSuccessfulInstallationPoll = 0;
                            this.installationRefreshDeadline = 0L;
                            this.requestInstallationRestPoll();
                            LOG.warn("Invalid Zaptec installation settings");
                        } finally {
                            if (pollApi == this.api) {
                                this.installationRequestPending = false;
                            }
                        }
                    }
                });
    }

    private synchronized void processInstallationSettings(JsonObject settings) {
        double available = settings.get("AvailableCurrent").getAsDouble();
        double maximum = settings.get("MaxCurrent").getAsDouble();
        int count = settings.get("ActiveChargerCount").getAsInt();
        this.installationCurrentMode =
                settings.get("AvailableCurrentMode").getAsInt();

        if (!Double.isFinite(available) || available < 0
                || !Double.isFinite(maximum) || maximum <= 0
                || available > maximum || count < 0) {
            throw new IllegalArgumentException(
                    "Invalid installation current budget");
        }

        int availableMa = (int) Math.round(available * 1000);
        int maximumMa = (int) Math.round(maximum * 1000);

        boolean changed =
                !java.util.Objects.equals(
                        this.installationAvailableCurrentMa, availableMa)
                || !java.util.Objects.equals(
                        this.installationMaxCurrentMa, maximumMa)
                || this.installationChargerCount != count;

        this.installationAvailableCurrentMa = availableMa;
        this.installationPhaseSwitchCurrentMa =
                readInstallationCurrentMa(settings,
                        "ThreeToOnePhaseSwitchCurrent");
        this.installationAvailableCurrentL1Ma =
                readInstallationCurrentMa(settings, "AvailableCurrentPhase1");
        this.installationAvailableCurrentL2Ma =
                readInstallationCurrentMa(settings, "AvailableCurrentPhase2");
        this.installationAvailableCurrentL3Ma =
                readInstallationCurrentMa(settings, "AvailableCurrentPhase3");
        this.installationMaxCurrentMa = maximumMa;
        this.installationChargerCount = count;
        this.successfulInstallationPollStartedAt =
                this.installationPollStartedAt;
        this.lastSuccessfulInstallationPoll = this.componentManager.getClock().millis();
        this.installationRefreshDeadline = 0L;

        if (changed) {
            LOG.info("Zaptec installation: available={} mA, max={} mA, chargers={}",
                    availableMa, maximumMa, count);
        }
    }

    private static Integer readInstallationCurrentMa(
            JsonObject settings, String key) {
        var value = settings.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        double amps = value.getAsDouble();
        if (!Double.isFinite(amps) || amps < 0 || amps > 10000) {
            return null;
        }
        return (int) Math.round(amps * 1000);
    }

    private synchronized void updateServiceBusDiagnostics() {
        final var client = this.serviceBusClient;
        final var mode = this.getTelemetryMode();

        final boolean connected = client != null
                && client.getStatus()
                    == ZaptecServiceBusClient.Status.CONNECTED;

        this.channel(
                EvseChargePointZaptec.ChannelId.SERVICE_BUS_CONNECTED)
                .setNextValue(connected);

        this.channel(
                EvseChargePointZaptec.ChannelId.SERVICE_BUS_SYNCHRONIZED)
                .setNextValue(mode == TelemetryMode.AMQP_ACTIVE);

        this.channel(
                EvseChargePointZaptec.ChannelId.SERVICE_BUS_RECEIVED_MESSAGES)
                .setNextValue(client != null
                        ? client.getReceivedMessages() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.SERVICE_BUS_REJECTED_MESSAGES)
                .setNextValue(client != null
                        ? client.getRejectedMessages() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.SERVICE_BUS_CONNECTION_GENERATION)
                .setNextValue(client != null
                        ? client.getConnectionGeneration() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.TELEMETRY_MODE)
                .setNextValue(mode.name());
    }

    private static Long ageInSeconds(long now, long timestamp) {
        if (timestamp <= 0 || timestamp > now) {
            return null;
        }
        return (now - timestamp) / 1000L;
    }

    private synchronized void updateRestDiagnostics() {
        final var api = this.api;
        final var client = this.serviceBusClient;
        final var snapshot = this.restControlSnapshot;
        final long now = this.componentManager.getClock().millis();

        this.channel(
                EvseChargePointZaptec.ChannelId.REST_GET_COUNT)
                .setNextValue(api != null
                        ? api.getRestGetCount() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.REST_POST_COUNT)
                .setNextValue(api != null
                        ? api.getRestPostCount() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.REST_AUTH_COUNT)
                .setNextValue(api != null
                        ? api.getRestAuthCount() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.REST_ERROR_COUNT)
                .setNextValue(api != null
                        ? api.getRestErrorCount() : 0L);

        this.channel(
                EvseChargePointZaptec.ChannelId.LAST_CHARGER_SNAPSHOT_AGE)
                .setNextValue(snapshot != null
                        ? ageInSeconds(now, snapshot.receivedAt())
                        : null);

        this.channel(
                EvseChargePointZaptec.ChannelId.LAST_INSTALLATION_SNAPSHOT_AGE)
                .setNextValue(ageInSeconds(
                        now, this.lastSuccessfulInstallationPoll));

        this.channel(
                EvseChargePointZaptec.ChannelId.LAST_SERVICE_BUS_MESSAGE_AGE)
                .setNextValue(client != null
                        ? ageInSeconds(
                                System.currentTimeMillis(),
                                client.getLastMessageReceivedAt())
                        : null);
    }

    private synchronized void updateInstallationDiagnostics() {
        boolean fresh = this.hasFreshInstallationState();
        boolean known = this.hasKnownInstallationState();

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_STATE_FRESH)
                .setNextValue(fresh);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT)
                .setNextValue(known ? this.installationAvailableCurrentMa : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L1)
                .setNextValue(known ? this.installationAvailableCurrentL1Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L2)
                .setNextValue(known ? this.installationAvailableCurrentL2Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L3)
                .setNextValue(known ? this.installationAvailableCurrentL3Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_MAX_CURRENT)
                .setNextValue(known ? this.installationMaxCurrentMa : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_CHARGER_COUNT)
                .setNextValue(known ? this.installationChargerCount : null);
    }

    private boolean hasKnownInstallationState() {
        return this.config != null
                && this.lastSuccessfulInstallationPoll > 0;
    }

    private boolean hasKnownInstallationControlCapability() {
        return this.hasKnownInstallationState()
                && this.installationCurrentMode == 0
                && this.installationChargerCount == 1
                && this.installationMaxCurrentMa != null
                && this.installationMaxCurrentMa >= 6000;
    }

    private synchronized boolean requireFreshInstallationState() {
        if (this.hasFreshInstallationState()) {
            return true;
        }

        this.requestInstallationRestPoll();
        return false;
    }

    private boolean hasInstallationControlCapability() {
        return this.hasKnownInstallationControlCapability()
                && (this.hasFreshInstallationState()
                    || this.getTelemetryMode()
                        == TelemetryMode.AMQP_ACTIVE);
    }

    private boolean matchesKnownInstallationCurrent(int amps) {
        int ma = amps * 1000;
        return this.hasKnownInstallationState()
                && java.util.Objects.equals(this.installationAvailableCurrentMa, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL1Ma, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL2Ma, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL3Ma, ma);
    }

    /**
     * Checks whether the last locally accepted setpoint
     * was subsequently confirmed by an installation poll.
     *
     * In synchronized AMQP operation this confirmation
     * does not expire solely because of elapsed time.
     * Never use for safety-critical transitions.
     */
    private boolean isSteadyStateCurrentConfirmed(int amps) {
        if (this.lastAcceptedCurrent == null
                || this.lastAcceptedCurrent != amps
                || this.currentAcceptedAt <= 0
                || this.successfulInstallationPollStartedAt
                        <= this.currentAcceptedAt) {
            return false;
        }

        if (this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE
                && !this.externalControlActive
                && !this.controlSuspended
                && !this.preparingLocalControl
                && !this.preparingExternalControl
                && !this.isTakeoverRecoveryPending()
                && this.takeoverGuardState == TakeoverGuardState.IDLE
                && this.phaseTarget == -1
                && !this.phaseAbortLatched
                && !this.phaseFailed) {
            return this.matchesKnownInstallationCurrent(amps);
        }

        return this.isInstallationCurrentConfirmed(amps);
    }

    private boolean isInstallationCurrentConfirmed(int amps) {
        return this.hasFreshInstallationState()
                && this.matchesKnownInstallationCurrent(amps);
    }

    /**
     * Determines whether a requested current reduces the
     * effective installation current limit.
     *
     * Prefer an acknowledged write over an older REST poll.
     * Never treat an identical acknowledged setpoint as
     * a new reduction.
     */
    private boolean isCurrentReduction(int amps) {
        if (this.lastAcceptedCurrent != null) {
            if (amps == this.lastAcceptedCurrent) {
                return false;
            }

            if (this.successfulInstallationPollStartedAt
                    <= this.currentAcceptedAt) {
                return amps < this.lastAcceptedCurrent;
            }
        }

        final boolean usableInstallationState =
                this.hasFreshInstallationState()
                || (this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE
                    && this.lastAcceptedCurrent != null
                    && this.isSteadyStateCurrentConfirmed(
                            this.lastAcceptedCurrent));

        return usableInstallationState
                && this.installationAvailableCurrentMa != null
                && amps * 1000 < this.installationAvailableCurrentMa;
    }

    private boolean hasFreshInstallationState() {
        return this.hasKnownInstallationState()
                && this.componentManager.getClock().millis()
                        - this.lastSuccessfulInstallationPoll
                        <= Math.max(30L,
                                3L * this.config.pollingIntervalSeconds()) * 1000L;
    }

    /**
     * Accept both REST timestamps without timezone and AMQP
     * timestamps with explicit UTC offset.
     */
    private static Instant parseObservationTimestamp(String value) {
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            return LocalDateTime.parse(value)
                    .toInstant(ZoneOffset.UTC);
        }
    }

    /**
     * Store REST observations without changing the existing
     * REST-based control and confirmation logic.
     */
    private void cacheRestObservations(JsonArray states) {
        var receivedAt = this.componentManager.getClock().instant();

        for (var element : states) {
            try {
                var state = element.getAsJsonObject();

                if (!state.has("StateId")
                        || !state.has("ValueAsString")
                        || !state.has("Timestamp")
                        || state.get("ValueAsString").isJsonNull()
                        || state.get("Timestamp").isJsonNull()) {
                    continue;
                }

                if (!isValidControlObservation(
                        state.get("StateId").getAsInt(),
                        state.get("ValueAsString").getAsString())) {
                    continue;
                }

                this.observationCache.update(
                        new ZaptecObservationCache.Observation(
                                state.get("StateId").getAsInt(),
                                state.get("ValueAsString").getAsString(),
                                parseObservationTimestamp(
                                        state.get("Timestamp").getAsString()),
                                receivedAt,
                                ZaptecObservationCache.Source.REST));

            } catch (RuntimeException e) {
                // Invalid observations must not replace valid cache data.
                // Keep processing the remaining REST snapshot.
            }
        }
    }

    /**
     * Apply telemetry independently of its transport source.
     * Never confirm control writes from this method.
     */
    /**
     * Publish diagnostic warnings without affecting charging control.
     */
    private void applyWarningTelemetry(String value) {
        try {
            var warnings =
                    ZaptecDiagnosticDecoder.decodeWarnings(value);

            this.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_MASK)
                    .setNextValue(warnings.rawMask());

            this.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_CODES)
                    .setNextValue(String.join(",", warnings.names()));

            this.channel(
                    EvseChargePointZaptec.ChannelId.WARNING_COUNT)
                    .setNextValue(warnings.names().size());

            this.channel(
                    EvseChargePointZaptec.ChannelId.WARNINGS_ACTIVE)
                    .setNextValue(warnings.hasWarnings());

            this.channel(
                    EvseChargePointZaptec.ChannelId.WARNINGS_KNOWN)
                    .setNextValue(true);

        } catch (IllegalArgumentException e) {
            this.clearWarningTelemetry();
        }
    }

    private void clearWarningTelemetry() {
        this.channel(
                EvseChargePointZaptec.ChannelId.WARNING_MASK)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.WARNING_CODES)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.WARNING_COUNT)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.WARNINGS_ACTIVE)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.WARNINGS_KNOWN)
                .setNextValue(false);
    }

    private void clearDiagnosticTelemetry() {
        this.clearWarningTelemetry();

        this.channel(
                EvseChargePointZaptec.ChannelId.NOTIFICATION_MASK)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.MID_FAULT_FLAGS)
                .setNextValue(null);

        this.channel(
                EvseChargePointZaptec.ChannelId.CLOUD_CONNECTION_STATUS)
                .setNextValue(null);
    }

    private void applyTelemetry(int stateId, String value) {
        try {
            switch (stateId) {
                case 501 -> this.channel(
                        ElectricityMeter.ChannelId.VOLTAGE_L1)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 502 -> this.channel(
                        ElectricityMeter.ChannelId.VOLTAGE_L2)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 503 -> this.channel(
                        ElectricityMeter.ChannelId.VOLTAGE_L3)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 507 -> this.channel(
                        ElectricityMeter.ChannelId.CURRENT_L1)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 508 -> this.channel(
                        ElectricityMeter.ChannelId.CURRENT_L2)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 509 -> this.channel(
                        ElectricityMeter.ChannelId.CURRENT_L3)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                case 554 -> {
                    // OCMF: OCMF|{measurement}|{signature}; cumulative import in kWh.
                    try {
                        String[] parts = value.split("\\|", 3);
                        if (parts.length < 2) {
                            break;
                        }
                        var ocmf = JsonParser.parseString(parts[1]).getAsJsonObject();
                        var readings = ocmf.getAsJsonArray("RD");
                        if (readings == null) {
                            break;
                        }
                        for (var reading : readings) {
                            var r = reading.getAsJsonObject();
                            if (r.has("RI") && r.has("RU") && r.has("RV")
                                    && "1-0:1.8.0".equals(r.get("RI").getAsString())
                                    && "kWh".equals(r.get("RU").getAsString())) {
                                long energyWh = Math.round(r.get("RV").getAsDouble() * 1000);
                                this.channel(ElectricityMeter.ChannelId.ACTIVE_CONSUMPTION_ENERGY)
                                        .setNextValue(energyWh);
                                break;
                            }
                        }
                    } catch (RuntimeException ignored) {
                        // Ignore malformed OCMF data without losing other states.
                    }
                }
                case 513 -> {
                    float power = Float.parseFloat(value);

                    this.channel(EvseChargePointZaptec.ChannelId.CHARGE_POWER)
                            .setNextValue(power);

                    this.channel(ElectricityMeter.ChannelId.ACTIVE_POWER)
                            .setNextValue(Math.round(power));
                }
                case 803 -> this.channel(
                        EvseChargePointZaptec.ChannelId.NOTIFICATION_MASK)
                        .setNextValue(value);

                case 804 -> this.applyWarningTelemetry(value);

                case 810 -> this.channel(
                        EvseChargePointZaptec.ChannelId.CLOUD_CONNECTION_STATUS)
                        .setNextValue(value);

                case 816 -> this.channel(
                        EvseChargePointZaptec.ChannelId.MID_FAULT_FLAGS)
                        .setNextValue(value);

                case 808 -> {
                    this.channel(EvseChargePointZaptec.ChannelId.DIAGNOSTIC_INFO).setNextValue(value);
                    var cp = CP.matcher(value);
                    if (cp.find()) {
                        this.channel(EvseChargePointZaptec.ChannelId.CONTROL_PILOT_CURRENT)
                                .setNextValue((int) Math.round(Double.parseDouble(cp.group(1)) * 1000));
                    }
                    var temp = TEMP.matcher(value);
                    if (temp.find()) {
                        float max = -Float.MAX_VALUE;
                        for (int i = 1; i <= 5; i++) max = Math.max(max, Float.parseFloat(temp.group(i)));
                        this.channel(EvseChargePointZaptec.ChannelId.TEMPERATURE_MAX).setNextValue(max);
                    }
                }
                case 708 -> this.channel(
                        EvseChargePointZaptec.ChannelId.ASSIGNED_CURRENT)
                        .setNextValue((int) Math.round(
                                Double.parseDouble(value) * 1000));
                default -> {
                }
            }
        } catch (RuntimeException ignored) {
            // Malformed telemetry must not affect other states.
        }
    }

    /**
     * Publish merged telemetry only after synchronization.
     * Control confirmations remain exclusively REST-based.
     */
    private static boolean isPositiveChargingMeasurement(
            ZaptecObservationCache.Observation observation) {
        try {
            double value = Double.parseDouble(observation.value());

            if (!Double.isFinite(value)) {
                return false;
            }

            return observation.stateId() == 513
                    ? value > 10.0
                    : value > 0.1;

        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isChargingMeasurement(int stateId) {
        return stateId == 507
                || stateId == 508
                || stateId == 509
                || stateId == 513;
    }

    private static boolean isNonChargingObservation(
            ZaptecObservationCache.Observation observation) {
        return observation != null
                && observation.stateId() == 710
                && ("1".equals(observation.value())
                        || "2".equals(observation.value()));
    }

    private Instant lastChargeEndTimestamp = null;

    private void updateChargeEndTimestamp(
            ZaptecObservationCache.Observation state) {

        if (isNonChargingObservation(state)
                && (this.lastChargeEndTimestamp == null
                    || state.timestamp().isAfter(
                            this.lastChargeEndTimestamp))) {

            this.lastChargeEndTimestamp = state.timestamp();
        }
    }

    private void applyProjectedChargingMeasurement(
            int stateId,
            ZaptecObservationCache.Observation measurement) {

        if (this.lastChargeEndTimestamp != null
                && (measurement == null
                    || !measurement.timestamp().isAfter(
                            this.lastChargeEndTimestamp))) {

            this.applyTelemetry(stateId, "0");
            return;
        }

        if (measurement != null) {
            this.applyTelemetry(stateId, measurement.value());
        }
    }

    private synchronized void applyServiceBusTelemetry() {
        if (this.getTelemetryMode() != TelemetryMode.AMQP_ACTIVE) {
            return;
        }

        var snapshot = this.observationCache.snapshot();
        var chargerStateObservation = snapshot.get(710);

        this.updateChargeEndTimestamp(chargerStateObservation);

        for (var observation : snapshot.values()) {
            this.applyLiveControlObservation(observation);
        }

        for (var observation : snapshot.values()) {
            if (!isChargingMeasurement(observation.stateId())) {
                this.applyTelemetry(
                        observation.stateId(),
                        observation.value());
            }
        }

        for (int stateId : new int[] {507, 508, 509, 513}) {
            this.applyProjectedChargingMeasurement(
                    stateId, snapshot.get(stateId));
        }
    }

    /**
     * Apply live control observations without modifying REST
     * confirmation timestamps or the REST control snapshot.
     */
    private void applyLiveControlObservation(
            ZaptecObservationCache.Observation observation) {

        try {
            switch (observation.stateId()) {
                case 710 -> {
                    int state = Integer.parseInt(observation.value());

                    if (state < 1 || state > 5) {
                        return;
                    }

                    this.chargerState = state;
                    this.chargerStateTimestamp =
                            observation.timestamp();

                    this.channel(
                            EvseChargePointZaptec.ChannelId.CHARGER_STATE)
                            .setNextValue(state);
                }

                case 718 -> {
                    int value = Integer.parseInt(observation.value());

                    if (value != 0 && value != 1) {
                        return;
                    }

                    this.finalStopActive = value == 1;

                    this.channel(
                            EvseChargePointZaptec.ChannelId.FINAL_STOP_ACTIVE)
                            .setNextValue(this.finalStopActive);
                }

                case 510 -> {
                    double amps =
                            Double.parseDouble(observation.value());

                    if (!Double.isFinite(amps)
                            || amps < 0 || amps > 32) {
                        return;
                    }

                    this.reportedCurrentMa =
                            (int) Math.round(amps * 1000);

                    this.reportedCurrentTimestamp =
                            observation.timestamp();

                    this.channel(
                            EvseChargePointZaptec.ChannelId.MAX_CHARGE_CURRENT)
                            .setNextValue(this.reportedCurrentMa);
                }

                case 519 -> {
                    int mode = Integer.parseInt(observation.value());

                    if (mode != 1 && mode != 4) {
                        return;
                    }

                    this.phaseMode = mode;
                    this.phaseModeTimestamp =
                            observation.timestamp();

                    this.channel(
                            EvseChargePointZaptec.ChannelId.PHASE_MODE)
                            .setNextValue(mode);
                }

                default -> {
                }
            }
        } catch (RuntimeException ignored) {
            // Invalid live observations cannot authorize writes.
        }
    }

    private void applyRestTelemetry(int stateId, String value) {
        if (this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE) {
            var snapshot = this.observationCache.snapshot();
            var latest = snapshot.get(stateId);

            if (isChargingMeasurement(stateId)) {
                this.updateChargeEndTimestamp(snapshot.get(710));
                this.applyProjectedChargingMeasurement(
                        stateId, latest);
                return;
            }

            if (latest != null) {
                this.applyTelemetry(stateId, latest.value());
                return;
            }
        }

        this.applyTelemetry(stateId, value);
    }

    private synchronized void processStates(JsonArray states) {
        this.processStates(states, false);
    }

    private synchronized void processStates(
            JsonArray states, boolean mergeIntoServiceBusCache) {

        if (mergeIntoServiceBusCache) {
            this.cacheRestObservations(states);
        }
        this.phaseMode = -1;
        this.phaseModeTimestamp = null;
        this.finalStopActive = null;
        this.reportedCurrentMa = null;
        this.reportedCurrentTimestamp = null;
        this.chargerState = -1;
        this.chargerStateTimestamp = null;

        Instant finalStopTimestamp = null;
        var seenControlStates = new java.util.HashSet<Integer>();
        boolean invalidControlSnapshot = false;

        for (var element : states) {
            var state = element.getAsJsonObject();
            if (!state.has("StateId") || !state.has("ValueAsString")
                    || state.get("ValueAsString").isJsonNull()) {
                continue;
            }

            int id = state.get("StateId").getAsInt();
            String value = state.get("ValueAsString").getAsString();

            if (id == 510 || id == 519 || id == 710 || id == 718) {
                if (!seenControlStates.add(id)
                        || !isValidControlObservation(id, value)) {
                    invalidControlSnapshot = true;
                    continue;
                }
            }

            try {
                switch (id) {
                case 501 -> this.applyRestTelemetry(501, value);
                case 502 -> this.applyRestTelemetry(502, value);
                case 503 -> this.applyRestTelemetry(503, value);
                case 507 -> this.applyRestTelemetry(507, value);
                case 508 -> this.applyRestTelemetry(508, value);
                case 509 -> this.applyRestTelemetry(509, value);
                case 554 -> this.applyRestTelemetry(554, value);
                case 513 -> this.applyRestTelemetry(513, value);
                case 710 -> {
                    int chargerState = Integer.parseInt(value);
                    this.chargerState = chargerState;
                    try {
                        this.chargerStateTimestamp = parseObservationTimestamp(
                                state.get("Timestamp").getAsString());
                    } catch (RuntimeException e) {
                        this.chargerStateTimestamp = null;
                    }

                    this.channel(EvseChargePointZaptec.ChannelId.CHARGER_STATE)
                            .setNextValue(chargerState);


                }
                case 718 -> {
                    this.finalStopActive = Integer.parseInt(value) == 1;

                    try {
                        finalStopTimestamp = parseObservationTimestamp(
                                state.get("Timestamp").getAsString());
                    } catch (RuntimeException e) {
                        finalStopTimestamp = null;
                    }
                    this.channel(EvseChargePointZaptec.ChannelId.FINAL_STOP_ACTIVE)
                            .setNextValue(this.finalStopActive);
                }
                case 510 -> {
                    double amps = Double.parseDouble(value);

                    if (!Double.isFinite(amps)
                            || amps < 0 || amps > 32) {
                        this.reportedCurrentMa = null;
                        this.reportedCurrentTimestamp = null;
                        break;
                    }

                    this.reportedCurrentMa =
                            (int) Math.round(amps * 1000);

                    try {
                        this.reportedCurrentTimestamp = parseObservationTimestamp(
                                state.get("Timestamp").getAsString());
                    } catch (RuntimeException e) {
                        this.reportedCurrentTimestamp = null;
                    }

                    this.channel(EvseChargePointZaptec.ChannelId.MAX_CHARGE_CURRENT)
                            .setNextValue(this.reportedCurrentMa);
                }
                case 519 -> {
                    this.phaseMode = Integer.parseInt(value);
                    try {
                        this.phaseModeTimestamp = parseObservationTimestamp(
                                state.get("Timestamp").getAsString());
                    } catch (RuntimeException e) {
                        this.phaseModeTimestamp = null;
                    }
                    this.channel(EvseChargePointZaptec.ChannelId.PHASE_MODE).setNextValue(this.phaseMode);
                }
                case 808 -> this.applyRestTelemetry(808, value);
                case 708 -> this.applyRestTelemetry(708, value);
                default -> {
                }
                }
            } catch (NumberFormatException ignored) {
                // Keep other valid states if one value is malformed.
            }
        }

        this.channel(EvseChargePointZaptec.ChannelId.MAX_CHARGE_CURRENT)
                .setNextValue(this.reportedCurrentMa);

        this.resumeStatePoll = this.lastPoll;

        this.restControlSnapshot =
                !invalidControlSnapshot
                && this.hasCompleteServiceBusSnapshot()
                && finalStopTimestamp != null
                ? new RestControlSnapshot(
                this.chargerState,
                this.chargerStateTimestamp,
                this.finalStopActive,
                finalStopTimestamp,
                this.reportedCurrentMa,
                this.reportedCurrentTimestamp,
                this.phaseMode,
                this.phaseModeTimestamp,
                this.lastPoll,
                this.componentManager.getClock().millis())
                : null;

        if (this.restControlSnapshot == null
                && this.config != null
                && this.config.enableServiceBus()) {
            this.chargerRestPollRequested = true;
            this.synchronizedConnectionGeneration = -1L;
        }

        if (this.running && this.isEnabled() && !this.isReadOnly()) {
            this.updatePhaseTimeoutState(
                    this.componentManager.getClock().millis());
        }


        if (this.phaseAbortLatched
                && this.chargerState == 1
                && this.chargerStateTimestamp != null
                && this.isLiveControlValueConsistent(
                        710, 1, this.chargerStateTimestamp)
                && this.chargerStateTimestampAtAbort != null
                && this.chargerStateTimestamp.isAfter(this.chargerStateTimestampAtAbort)
                && !this.writePending
                && (this.externalControlActive
                        || (Integer.valueOf(0).equals(this.lastAcceptedCurrent)
                                && this.currentAcceptedAt > 0
                                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt
                                && this.isInstallationCurrentConfirmed(0)))) {
            this.phaseAbortLatched = false;
            this.phaseFailed = false;
            this.phaseTarget = -1;
            this.phaseAcceptedAt = 0;
            this.phaseDeadline = 0;
            this.chargerStateTimestampAtAbort = null;
            LOG.info("Zaptec phase switch abort cleared after vehicle disconnect");
        }
        if (Boolean.FALSE.equals(this.finalStopActive) || this.chargerState == 1) {
            this.resumeAttempts = 0;
            this.resumeFailed = false;
        } else if (this.resumeAttempts >= 3 && this.resumeStatePoll > this.lastResume
                && Boolean.TRUE.equals(this.finalStopActive)) {
            this.resumeFailed = true;
        }
        this.channel(EvseChargePointZaptec.ChannelId.RESUME_ATTEMPTS).setNextValue(this.resumeAttempts);
        this.channel(EvseChargePointZaptec.ChannelId.RESUME_FAILED).setNextValue(this.resumeFailed);
        if (this.phaseTarget != -1 && !this.writePending) {
            final var snapshot = this.restControlSnapshot;

            if (snapshot != null
                    && snapshot.phaseMode() == this.phaseTarget
                    && this.isLivePhaseConsistent(snapshot)
                    && snapshot.phaseModeTimestamp() != null
                    && this.phaseModeTimestampBeforeWrite != null
                    && snapshot.phaseModeTimestamp().isAfter(
                            this.phaseModeTimestampBeforeWrite)
                    && java.util.Objects.equals(
                            this.installationPhaseSwitchCurrentMa,
                            this.phaseTarget == 1 ? 32000 : 0)
                    && (this.isInstallationCurrentConfirmed(6)
						|| this.isInstallationCurrentConfirmed(0))
                    && this.phaseAcceptedAt > 0
                    && this.successfulInstallationPollStartedAt > this.phaseAcceptedAt
                    && snapshot.pollStartedAt()
                            > this.phaseAcceptedAt) {
                LOG.info("Zaptec phase switch confirmed: {}", this.phaseTarget);
                this.postPhaseCurrentUpdateUntil = !this.phaseAbortLatched
                        && !this.externalControlActive
                        && !this.controlSuspended
                        ? this.componentManager.getClock().millis() + POST_PHASE_WINDOW_MS
                        : 0L;
                this.postPhaseReadyUntil =
                        !this.phaseFailed
                        && !this.phaseAbortLatched
                        && !this.externalControlActive
                        && !this.controlSuspended
                        && !this.preparingExternalControl
                        && Boolean.FALSE.equals(this.finalStopActive)
                        ? this.componentManager.getClock().millis()
                                + POST_PHASE_READY_WINDOW_MS
                        : 0L;
                this.phaseTarget = -1;
                this.phaseFailed = this.phaseAbortLatched;
            } else if (!this.phaseFailed && this.componentManager.getClock().millis() >= this.phaseDeadline) {
                this.phaseFailed = true;
                LOG.warn("Zaptec phase switch timed out: target={}; awaiting late confirmation",
                        this.phaseTarget);
            }
        }
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_PENDING).setNextValue(this.phaseTarget != -1);
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_FAILED).setNextValue(this.phaseFailed);
        this.channel(EvseChargePointZaptec.ChannelId.TOKEN_VALID)
                .setNextValue(this.api.isTokenValid());
    }
    private boolean isPhaseTransitionReady() {
        return this.chargerState == 5
                && this.isRestCommunicationHealthy()
                && !this.isReadOnly()
                && !this.controlSuspended
                && !this.preparingExternalControl
                && !this.phaseFailed
                && !this.phaseAbortLatched
                && Boolean.FALSE.equals(this.finalStopActive)
                && this.hasInstallationControlCapability()
                && (this.phaseMode == 1 || this.phaseMode == 4)
                && ((this.phaseTarget != -1
                        && this.phaseAcceptedAt > 0
                        && this.componentManager.getClock().millis()
                                < this.phaseDeadline)
                    || this.componentManager.getClock().millis()
                            < this.postPhaseReadyUntil);
    }

    private boolean isLogicallyReadyForCharging() {
        return !this.phaseAbortLatched
                && this.hasFreshState()
                && (this.chargerState == 2
                    || this.chargerState == 3
                    || this.isPhaseTransitionReady());
    }

    private synchronized void updateChargingReadiness() {
        if (!this.isRestCommunicationHealthy()
                || this.isReadOnly()
                || this.controlSuspended
                || this.preparingExternalControl
                || this.phaseFailed
                || this.phaseAbortLatched
                || !Boolean.FALSE.equals(this.finalStopActive)
                || (this.chargerState != 2
                    && this.chargerState != 3
                    && this.chargerState != 5)) {
            this.postPhaseReadyUntil = 0L;
        }

        this.channel(EvseChargePoint.ChannelId.IS_READY_FOR_CHARGING)
                .setNextValue(this.isLogicallyReadyForCharging());
    }

    private boolean hasConfiguredControlCapability() {
        return this.config != null
                && !this.config.readOnly()
                && this.config.maxCurrent() >= 6;
    }
    @Override
    public synchronized boolean isPhaseSwitchPending() {
        return this.phaseTarget != -1;
    }

    @Override
    public synchronized ChargePointAbilities getChargePointAbilities() {
        int chargerState = this.chargerState;

        if (this.isTakeoverRecoveryPending()) {
            return ChargePointAbilities.create()
                    .setRequiresAllocatedPowerForStart(true)
                    .setIsEvConnected(chargerState == 2
                            || chargerState == 3
                            || chargerState == 5)
                    .setIsReadyForCharging(false)
                    .build();
        }

        var builder = ChargePointAbilities.create()
                .setRequiresAllocatedPowerForStart(true)
                .setIsEvConnected(chargerState == 2 || chargerState == 3 || chargerState == 5)
                .setIsReadyForCharging(!this.phaseAbortLatched
                        && (this.isLogicallyReadyForCharging()
                        || (this.config != null && this.config.resumeExternalStop()
                            && this.hasConfiguredControlCapability() && this.hasFreshState()
                            && chargerState == 5 && Boolean.TRUE.equals(this.finalStopActive)
                            && !this.resumeFailed)));
        if (this.hasConfiguredControlCapability()
                && this.hasFreshState()
                && this.hasInstallationControlCapability()
                && this.maxCurrent() >= 6
                && (this.phaseMode == 1 || this.phaseMode == 4)) {
            boolean single = this.phaseMode == 1;
            builder.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
                    single ? SingleOrThreePhase.SINGLE_PHASE : SingleOrThreePhase.THREE_PHASE, 6, this.maxCurrent()));
            String blockedReason = this.phaseSwitchBlockedReason();
            boolean available = "NONE".equals(blockedReason);
            if (available || "COOLDOWN".equals(blockedReason)
                    || "WRITE_PENDING".equals(blockedReason)
                    || "SWITCH_PENDING".equals(blockedReason)) {
                int phases = single ? 3 : 1;
                builder.setPhaseSwitch(new io.openems.edge.evse.api.common.ApplyPhaseSwitch(
                        single ? PhaseSwitchDirection.TO_THREE_PHASE : PhaseSwitchDirection.TO_SINGLE_PHASE,
                        new io.openems.edge.evse.api.common.ApplyPhaseSwitch.PhaseSwitchAbility.ManualWithoutZeroSetPoint(false, true),
                        new ApplySetPoint.Ability.Watt(
                                single ? SingleOrThreePhase.THREE_PHASE : SingleOrThreePhase.SINGLE_PHASE,
                                6 * 230 * phases, this.maxCurrent() * 230 * phases, 230 * phases),
                        available));
            }
        }
        return builder.build();
    }

    @Override
    public synchronized void apply(ChargePointActions actions) {
        if (this.phaseAbortLatched) {
            // The timeout watchdog exclusively manages the stop.
            return;
        }

        if (this.preparingExternalControl
                || this.preparingLocalControl
                || this.takeoverStoreFault
                || this.takeoverOriginalCurrentMa != null) {
            return;
        }

        if (this.controlSuspended
                || !this.isRestCommunicationHealthy() || this.isReadOnly()
                || !this.hasInstallationControlCapability()
                || this.writePending || actions == null
                || (this.phaseMode != 1 && this.phaseMode != 4)) {
            return;
        }
        if (this.chargerState != 2 && this.chargerState != 3 && this.chargerState != 5) {
            this.postPhaseCurrentUpdateUntil = 0L;
            this.lastAcceptedCurrent = null;
            return;
        }
        if (!(actions.applySetPoint() instanceof ApplySetPoint.Action.Ampere action)) {
            return;
        }

        int requested = action.value();

        // Limit charging current while phase switching is unresolved.
        // Never repeat the phase switch command while it is pending.
        final boolean phasePending = this.phaseTarget != -1;
        final boolean phaseRequested = actions.phaseSwitch() != null;

        // Both phase configurations must be covered during the transition.
        final int transitionMinimumPower = 3 * 230 * 6;
        final boolean transitionPowerAllowed =
                actions.phaseSwitchPowerBudgetInWatt() >= transitionMinimumPower;

        if (phasePending || phaseRequested) {
            requested = transitionPowerAllowed
                    ? Math.min(requested, 6)
                    : 0;
        }

        if (!phasePending && actions.phaseSwitch() != null) {
            LOG.info("Zaptec phase switch requested: direction={}, requested={} A, idealPower={} W, currentPhase={}, canSwitch={}",
                    actions.phaseSwitch().direction(), requested,
                    actions.idealSetPointInWatt(), this.phaseMode,
                    this.canSwitchPhase());
        }

        if (!phasePending && phaseRequested
                && transitionPowerAllowed && requested >= 6) {
            var direction = actions.phaseSwitch().direction();
            if (direction != null && this.canSwitchPhase()) {
                if (!this.requireFreshInstallationState()) {
                    return;
                }

                int target = direction == PhaseSwitchDirection.TO_SINGLE_PHASE ? 1 : 4;
                if (target != this.phaseMode) {
                    this.phaseModeTimestampBeforeWrite = this.phaseModeTimestamp;
                    this.postPhaseReadyUntil = 0L;
                    this.postPhaseCurrentUpdateUntil = 0L;
                    this.phaseTarget = target;
                    this.phaseAcceptedAt = 0;
                    this.lastPhaseWrite = this.componentManager.getClock().millis();
                    this.lastWrite = this.lastPhaseWrite;
                    this.lastAcceptedCurrent = null;
                    this.currentAcceptedAt = 0;
                    this.phaseDeadline = this.lastPhaseWrite + Math.max(30, this.config.phaseSwitchTimeoutSeconds()) * 1000L;
                    this.writePending = true;
                    this.api.setInstallationControl(
                            this.config.installationId(), 6, target == 1).whenComplete((result, error) -> {
                        synchronized (this) {
                            this.writePending = false;
                            this.requestInstallationRestPoll();
                            if (error != null) {
                                // The remote command may have been executed despite the error.
                                this.phaseFailed = true;
                                this.phaseAcceptedAt = this.componentManager.getClock().millis();
                                this.lastAcceptedCurrent = null;
                                LOG.warn("Zaptec phase switch outcome unknown; awaiting confirmation", error);
                            } else if (this.running) {
                                this.lastAcceptedCurrent =
                                        this.externalControlActive ? null : 6;
                                this.currentAcceptedAt = this.componentManager.getClock().millis();
                                this.phaseAcceptedAt = this.currentAcceptedAt;
                                LOG.info("Zaptec accepted phase switch: target={}, current=6 A", target);
                            }
                        }
                    });
                }
            }
            return;
        }
        // Never round an insufficient charging budget up to 6 A.
        int limited = Math.min(requested, this.maxCurrent());
        int amps = limited < 6 ? 0 : limited;
        final boolean priorityReduction = amps >= 6
                && !phasePending
                && !phaseRequested
                && this.isCurrentReduction(amps);
        long now = this.componentManager.getClock().millis();
        // Resume only on a live positive action, after a successful current write
        // and a subsequent poll confirming a positive limit and the stop flag.
        final var resumeSnapshot = this.restControlSnapshot;

        if (!phasePending && amps >= 6
                && this.config.resumeExternalStop()
                && this.chargerState == 5
                && Boolean.TRUE.equals(this.finalStopActive)
                && this.hasFreshRestControlSnapshot()
                && resumeSnapshot != null
                && resumeSnapshot.chargerState() == 5
                && Boolean.TRUE.equals(resumeSnapshot.finalStopActive())
                && this.isLiveResumeConsistent(resumeSnapshot)
                && this.lastAcceptedCurrent != null
                && this.lastAcceptedCurrent == amps && this.currentAcceptedAt > 0
                && resumeSnapshot.pollStartedAt()
                        > this.currentAcceptedAt
                && this.isInstallationCurrentConfirmed(amps)
                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
            if (!this.resumeFailed && this.resumeAttempts < 3 && now - this.lastResume >= 60000L) {
                this.lastResume = now;
                this.resumeAttempts++;
                this.writePending = true;
                this.api.resumeCharging().whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;
                        this.chargerRestPollRequested = true;
                        if (error != null) LOG.warn("Zaptec resume request failed: " + error.getClass().getSimpleName());
                    }
                });
            }
            return;
        }
        if (this.isSteadyStateCurrentConfirmed(amps)) {
            return;
        }
        if (amps > 0
                && !priorityReduction
                && !this.requireFreshInstallationState()) {
            return;
        }

        if (amps == 0) {
            if (this.isInstallationCurrentConfirmed(0)
                    && this.lastAcceptedCurrent != null
                    && this.lastAcceptedCurrent == 0
                    && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
                return;
            }
            if (now - this.lastStopWrite < 10000L) {
                return;
            }
            this.lastStopWrite = now;
        } else if (now < this.currentRetryAt) {
            return;
        } else if (!phasePending && !phaseRequested
                && Integer.valueOf(0).equals(this.lastAcceptedCurrent)
                && this.isInstallationCurrentConfirmed(0)
                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
            // Restart promptly after a confirmed charging pause.
            if (now - this.lastWrite < 10_000L) {
                return;
            }
        } else if (!priorityReduction
                && this.currentWriteFailures == 0
                && now - this.lastWrite
                < (phasePending
                    ? 10000L
                    : !phaseRequested && now < this.postPhaseCurrentUpdateUntil
                        ? Math.min(POST_PHASE_UPDATE_INTERVAL_MS,
                            Math.max(1, this.config.currentUpdateIntervalSeconds()) * 1000L)
                        : Math.max(1, this.config.currentUpdateIntervalSeconds()) * 1000L)) {
            return;
        }
        if (priorityReduction) {
            LOG.info("Zaptec priority current reduction: "
                    + "accepted={} A, reported={} mA, target={} A",
                    this.lastAcceptedCurrent,
                    this.installationAvailableCurrentMa,
                    amps);
        }

        if (phasePending || phaseRequested) {
            LOG.info("Zaptec transition current write: input={} A, "
                    + "requested={} A, output={} A, budget={} W, "
                    + "budgetAllowed={}, phasePending={}, phaseRequested={}, "
                    + "phaseTarget={}, phaseMode={}, chargerState={}, "
                    + "blockedReason={}, idealPower={} W",
                    action.value(), requested, amps,
                    actions.phaseSwitchPowerBudgetInWatt(),
                    transitionPowerAllowed, phasePending, phaseRequested,
                    this.phaseTarget, this.phaseMode, this.chargerState,
                    this.phaseSwitchBlockedReason(),
                    actions.idealSetPointInWatt());
        }

        this.writePending = true;
        this.lastWrite = now;
        this.api.setAvailableCurrent(
                this.config.installationId(), amps).whenComplete((result, error) -> {
            synchronized (this) {
                this.writePending = false;
                this.requestInstallationRestPoll();
                if (!this.running) {
                    return;
                }
                if (error == null) {
                    this.lastAcceptedCurrent =
                            this.externalControlActive ? null : amps;
                    this.currentAcceptedAt = this.componentManager.getClock().millis();
                    if (amps >= 6) {
                        this.currentWriteFailures = 0;
                        this.currentRetryAt = 0;
                    }
                    LOG.info("Zaptec accepted installation current: {} A", amps);
                } else {
                    this.lastAcceptedCurrent = null;
                    if (amps >= 6) {
                        this.currentWriteFailures = Math.min(
                                4, this.currentWriteFailures + 1);
                        final long retryDelay = Math.min(60_000L,
                                10_000L << (this.currentWriteFailures - 1));
                        this.currentRetryAt =
                                this.componentManager.getClock().millis()
                                + retryDelay;
                        LOG.warn("Zaptec current update failed; retry in {} s: {}",
                                retryDelay / 1000L,
                                error.getClass().getSimpleName());
                    } else {
                        LOG.warn("Zaptec stop update failed: {}",
                                error.getClass().getSimpleName());
                    }
                }
            }
        });
    }

    private long phaseSwitchRemainingSeconds() {
        long remaining = Math.max(0L, Math.max(1, this.config.phaseSwitchIntervalSeconds()) * 1000L
                - (this.componentManager.getClock().millis() - this.lastPhaseWrite));
        return (remaining + 999L) / 1000L;
    }

    private String phaseSwitchBlockedReason() {
        if (this.phaseModeTimestamp == null) {
            return "Missing phase mode timestamp";
        }
        if (!this.running || !this.isEnabled()) return "DISABLED";
        if (this.isReadOnly()) return "READ_ONLY";
        if (this.controlSuspended) return "CONTROL_SUSPENDED";
        if (this.preparingExternalControl) return "PREPARING_EXTERNAL_CONTROL";
        if (!this.config.phaseSwitchEnabled()) return "PHASE_SWITCH_DISABLED";
        if (!this.hasInstallationControlCapability()) return "INSTALLATION_NOT_READY";
        if (this.maxCurrent() < 6) return "INSUFFICIENT_CURRENT";
        if (this.config.installationId().isBlank()) return "MISSING_INSTALLATION_ID";
        if (!this.hasFreshState()) return "STALE_STATE";
        if (this.phaseAbortLatched) return "PHASE_SWITCH_ABORTED";
        if (this.phaseFailed) return "PREVIOUS_SWITCH_FAILED";
        if (this.phaseTarget != -1) return "SWITCH_PENDING";
        if (this.writePending) return "WRITE_PENDING";
        if (this.phaseMode != 1 && this.phaseMode != 4) return "UNKNOWN_PHASE_MODE";
        if (this.chargerState != 2 && this.chargerState != 3) return "CHARGER_NOT_READY";
        if (this.phaseSwitchRemainingSeconds() > 0) return "COOLDOWN";
        return "NONE";
    }

    private boolean canSwitchPhase() {
        return "NONE".equals(this.phaseSwitchBlockedReason());
    }

    private synchronized void updatePhaseDiagnostics() {
        String reason = this.phaseSwitchBlockedReason();
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_AVAILABLE)
                .setNextValue("NONE".equals(reason));
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_REMAINING_SECONDS)
                .setNextValue((int) this.phaseSwitchRemainingSeconds());
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_BLOCKED_REASON)
                .setNextValue(reason);
    }

    private int maxCurrent() {
        int configured = Math.min(16, this.config.maxCurrent());
        if (this.installationMaxCurrentMa != null) {
            configured = Math.min(configured,
                    this.installationMaxCurrentMa / 1000);
        }
        return Math.max(0, configured);
    }

    @Override
    public synchronized boolean isRestCommunicationHealthy() {
        return this.running
                && this.isEnabled()
                && this.hasFreshState()
                && (this.hasFreshInstallationState()
                    || (this.getTelemetryMode()
                            == TelemetryMode.AMQP_ACTIVE
                        && this.hasKnownInstallationState())
                    || this.isExpectedInstallationRefreshPending());
    }

    /**
     * Confirms a charger-specific current limit using a poll
     * started after API acceptance and a newer observation.
     */
    private synchronized boolean isChargerCurrentConfirmed(
            int expectedMa, long acceptedAt,
            Instant timestampBeforeWrite) {

        final var snapshot = this.restControlSnapshot;

        return acceptedAt > 0
                && snapshot != null
                && this.hasFreshRestControlSnapshot()
                && snapshot.pollStartedAt() > acceptedAt
                && this.successfulChargerPollStartedAt
                        == snapshot.pollStartedAt()
                && snapshot.reportedCurrentMa() != null
                && snapshot.reportedCurrentMa() == expectedMa
                && this.isLiveChargerLimitConsistent(snapshot)
                && snapshot.reportedCurrentTimestamp() != null
                && timestampBeforeWrite != null
                && snapshot.reportedCurrentTimestamp().isAfter(
                        timestampBeforeWrite);
    }

    private boolean isLiveControlValueConsistent(
            int stateId, int expected, Instant restTimestamp) {

        if (this.getTelemetryMode() != TelemetryMode.AMQP_ACTIVE) {
            return true;
        }

        var observation = this.observationCache.snapshot().get(stateId);

        if (observation == null) {
            this.chargerRestPollRequested = true;
            return false;
        }

        if (restTimestamp != null
                && observation.timestamp().isBefore(restTimestamp)) {
            return true;
        }

        try {
            if (Integer.parseInt(observation.value()) == expected) {
                return true;
            }
        } catch (RuntimeException ignored) {
            // Invalid control values cannot confirm a command.
        }

        this.chargerRestPollRequested = true;
        return false;
    }

    private boolean isLivePhaseConsistent(
            RestControlSnapshot snapshot) {

        return snapshot != null
                && this.isLiveControlValueConsistent(
                        519,
                        snapshot.phaseMode(),
                        snapshot.phaseModeTimestamp());
    }

    private boolean isLiveResumeConsistent(
            RestControlSnapshot snapshot) {

        return snapshot != null
                && snapshot.chargerState() == 5
                && Boolean.TRUE.equals(snapshot.finalStopActive())
                && this.isLiveControlValueConsistent(
                        710, 5, snapshot.chargerStateTimestamp())
                && this.isLiveControlValueConsistent(
                        718, 1, snapshot.finalStopTimestamp())
                && this.isLivePhaseConsistent(snapshot);
    }

    private boolean isLiveChargerLimitConsistent(
            RestControlSnapshot snapshot) {

        if (this.getTelemetryMode() != TelemetryMode.AMQP_ACTIVE) {
            return true;
        }

        var observation = this.observationCache.snapshot().get(510);

        if (observation == null
                || snapshot.reportedCurrentTimestamp() == null) {
            return false;
        }

        if (observation.timestamp().isBefore(
                snapshot.reportedCurrentTimestamp())) {
            return true;
        }

        try {
            double amps = Double.parseDouble(observation.value());

            return Double.isFinite(amps)
                    && amps >= 0 && amps <= 32
                    && snapshot.reportedCurrentMa() != null
                    && Math.round(amps * 1000)
                            == snapshot.reportedCurrentMa();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean hasCompleteServiceBusSnapshot() {
        return this.chargerState >= 1
                && this.chargerState <= 5
                && this.chargerStateTimestamp != null
                && this.finalStopActive != null
                && this.reportedCurrentMa != null
                && this.reportedCurrentTimestamp != null
                && (this.phaseMode == 1 || this.phaseMode == 4)
                && this.phaseModeTimestamp != null;
    }

    private boolean hasFreshRestControlSnapshot() {
        var snapshot = this.restControlSnapshot;

        if (snapshot == null || this.config == null
                || this.lastSuccessfulPoll <= 0) {
            return false;
        }

        long age = this.componentManager.getClock().millis()
                - snapshot.receivedAt();

        return age >= 0
                && age <= Math.max(
                        30L,
                        3L * this.config.pollingIntervalSeconds())
                        * 1000L;
    }

    private boolean hasFreshState() {
        if (this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE) {
            return this.hasCompleteServiceBusSnapshot()
                    && this.lastSuccessfulPoll > 0;
        }

        return this.hasFreshPolledState();
    }

    private boolean hasFreshPolledState() {
        return this.config != null && this.lastSuccessfulPoll > 0
                && this.componentManager.getClock().millis() - this.lastSuccessfulPoll
                        <= Math.max(30L, 3L * this.config.pollingIntervalSeconds()) * 1000L;
    }

    @Override
    public PhaseRotation getPhaseRotation() {
        return PhaseRotation.L1_L2_L3;
    }

    @Override
    public synchronized boolean isPreparingExternalControl() {
        return this.preparingExternalControl;
    }

    /**
     * Protects the charger against uncontrolled charging
     * while external smart charging is being disabled.
     *
     * The original charger limit must be persisted before
     * issuing any charger-specific current limit command.
     */
    @Override
    public synchronized boolean prepareTakeoverGuard() {
        if (!this.running
                || !this.isEnabled()
                || !this.externalControlActive
                || !this.controlSuspended
                || this.config == null
                || this.config.readOnly()
                || this.config.maxCurrent() < 6
                || this.takeoverStore == null
                || this.takeoverStoreFault
                || !this.isRestCommunicationHealthy()
                || (!this.requireFreshInstallationState()
                    || !this.hasInstallationControlCapability())
                || this.writePending) {
            return false;
        }

        final long now =
                this.componentManager.getClock().millis();

        if (this.takeoverGuardState == TakeoverGuardState.IDLE) {
            if (!this.hasFreshRestControlSnapshot()) {
                this.chargerRestPollRequested = true;
                return false;
            }

            final var snapshot = this.restControlSnapshot;

            if (!this.hasFreshRestControlSnapshot()
                    || snapshot == null
                    || snapshot.reportedCurrentMa() == null
                    || snapshot.reportedCurrentTimestamp() == null
                    || !this.isLiveChargerLimitConsistent(snapshot)) {
                this.chargerRestPollRequested = true;
                return false;
            }

            final int originalMa = snapshot.reportedCurrentMa();

            try {
                this.takeoverStore.save(originalMa);
                this.takeoverOriginalCurrentMa = originalMa;
            } catch (IOException | RuntimeException e) {
                this.takeoverStoreFault = true;
                this.takeoverGuardState = TakeoverGuardState.FAULT;
                LOG.error("Zaptec takeover state could not be saved", e);
                return false;
            }

            this.takeoverGuardTimestampBeforeWrite =
                    snapshot.reportedCurrentTimestamp();
            this.takeoverGuardAcceptedAt = 0L;
            this.takeoverGuardLastWrite = 0L;

            LOG.info(
                    "Zaptec takeover: persisted original limit={} mA",
                    originalMa);

            if (originalMa == 0) {
                // Preserve an existing charger-specific stop.
                this.takeoverGuardState = TakeoverGuardState.LOCKED;
                return true;
            }

            this.takeoverGuardState = TakeoverGuardState.LOCKING;
        }

        if (this.takeoverGuardState == TakeoverGuardState.LOCKED) {
            final var snapshot = this.restControlSnapshot;

            return this.hasFreshRestControlSnapshot()
                    && snapshot != null
                    && Integer.valueOf(0).equals(
                            snapshot.reportedCurrentMa())
                    && snapshot.reportedCurrentTimestamp() != null
                    && this.isLiveChargerLimitConsistent(snapshot);
        }

        if (this.takeoverGuardState != TakeoverGuardState.LOCKING) {
            return false;
        }

        // A failed HTTP response does not prove that the
        // remote command was not executed.
        if (this.isChargerCurrentConfirmed(
                0,
                Math.max(
                        this.takeoverGuardLastWrite,
                        this.takeoverGuardAcceptedAt),
                this.takeoverGuardTimestampBeforeWrite)) {

            this.takeoverGuardState = TakeoverGuardState.LOCKED;
            LOG.info("Zaptec takeover: charger zero-current guard confirmed");
            return true;
        }

        final long confirmationTimeout = Math.max(
                30L, 3L * this.config.pollingIntervalSeconds())
                * 1000L;

        if (this.takeoverGuardLastWrite > 0
                && now - this.takeoverGuardLastWrite
                        < confirmationTimeout) {
            return false;
        }

        this.takeoverGuardLastWrite = now;
        this.takeoverGuardAcceptedAt = 0L;
        this.writePending = true;

        LOG.info("Zaptec takeover: setting charger limit to 0 A");

        this.api.setMaxChargeCurrent(0F)
                .whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;

                        if (!this.running
                                || this.takeoverGuardState
                                    != TakeoverGuardState.LOCKING) {
                            return;
                        }

                        if (error == null) {
                            this.takeoverGuardAcceptedAt =
                                    this.componentManager
                                        .getClock().millis();

                            LOG.info(
                                    "Zaptec takeover: guard command accepted");
                        } else {
                            LOG.warn(
                                    "Zaptec takeover: guard command outcome unknown",
                                    error);
                        }
                    }
                });

        return false;
    }

    @Override
    public synchronized boolean isTakeoverRecoveryPending() {
        return this.takeoverStoreFault
                || this.takeoverOriginalCurrentMa != null;
    }

    /**
     * Resets a completed takeover without discarding any
     * outstanding persistent restoration state.
     */
    @Override
    public synchronized void resetTakeoverGuard() {
        if (this.writePending
                || this.isTakeoverRecoveryPending()
                || this.takeoverGuardState != TakeoverGuardState.READY) {
            return;
        }

        this.takeoverGuardState = TakeoverGuardState.IDLE;

        this.takeoverGuardAcceptedAt = 0L;
        this.takeoverGuardLastWrite = 0L;
        this.takeoverGuardTimestampBeforeWrite = null;

        this.takeoverRecoveryLastPoll = 0L;
        this.takeoverRecoveryMatchingPolls = 0;
        this.takeoverRecoveryStartedAt = 0L;
        this.takeoverRestoreExternalOwner = false;

        this.takeoverRestoreLastWrite = 0L;
        this.takeoverRestoreAcceptedAt = 0L;
        this.takeoverRestoreTimestampBeforeWrite = null;

        this.cancelLocalControlPreparation();

        LOG.info("Zaptec takeover guard reset");
    }

    @Override
    public synchronized boolean completeTakeoverGuard() {
        if (this.takeoverGuardState == TakeoverGuardState.READY) {
            return !this.isTakeoverRecoveryPending()
                    && this.isInstallationCurrentConfirmed(0);
        }

        if (this.takeoverGuardState != TakeoverGuardState.LOCKED
                && this.takeoverGuardState != TakeoverGuardState.ZEROING
                && this.takeoverGuardState != TakeoverGuardState.UNLOCKING) {
            return false;
        }

        return this.restoreTakeoverGuard(false);
    }

    /**
     * Caller must establish fresh external ownership feedback.
     * With an active external owner, restore only the charger limit
     * without modifying the installation current.
     */
    @Override
    public synchronized boolean recoverTakeoverGuard(
            boolean externalOwnerActive) {
        if (this.takeoverStoreFault) {
            return false;
        }

        if (this.takeoverOriginalCurrentMa == null) {
            return true;
        }

        if (this.writePending) {
            return false;
        }

        if (this.takeoverGuardState != TakeoverGuardState.ZEROING
                && this.takeoverGuardState != TakeoverGuardState.UNLOCKING) {
            this.takeoverGuardState = TakeoverGuardState.RECOVERY;
        }

        return this.restoreTakeoverGuard(externalOwnerActive);
    }

    private boolean restoreTakeoverGuard(
            boolean externalOwnerActive) {
        if (!this.running
                || !this.isEnabled()
                || !this.externalControlActive
                || !this.controlSuspended
                || this.config == null
                || this.config.readOnly()
                || this.config.maxCurrent() < 6
                || this.takeoverStore == null
                || this.takeoverStoreFault
                || this.takeoverOriginalCurrentMa == null
                || !this.isRestCommunicationHealthy()
                || (!externalOwnerActive
                    && (!this.requireFreshInstallationState()
                    || !this.hasInstallationControlCapability()))
                || this.writePending) {
            return false;
        }

        final long now =
                this.componentManager.getClock().millis();

        final int originalMa =
                this.takeoverOriginalCurrentMa;

        if (this.takeoverRestoreExternalOwner
                != externalOwnerActive) {
            this.cancelLocalControlPreparation();
            this.takeoverGuardState = TakeoverGuardState.RECOVERY;
            this.takeoverRestoreExternalOwner = externalOwnerActive;
        }

        if (this.takeoverGuardState != TakeoverGuardState.UNLOCKING) {
            if (this.takeoverGuardState != TakeoverGuardState.ZEROING) {
                this.cancelLocalControlPreparation();
                this.takeoverGuardState = TakeoverGuardState.ZEROING;
            }

            if (externalOwnerActive) {
                this.cancelLocalControlPreparation();
            } else if (!this.prepareLocalControl()) {
                return false;
            }

            this.takeoverGuardState = TakeoverGuardState.UNLOCKING;

            this.takeoverRecoveryStartedAt = now;
            this.takeoverRecoveryLastPoll = 0L;
            this.takeoverRecoveryMatchingPolls = 0;

            this.takeoverRestoreLastWrite = 0L;
            this.takeoverRestoreAcceptedAt = 0L;
            this.takeoverRestoreTimestampBeforeWrite = null;

            LOG.info(
                    "Zaptec takeover: restoring charger limit={} mA, "
                    + "externalOwnerActive={}",
                    originalMa, externalOwnerActive);

            return false;
        }

        // Recheck the installation limit throughout restoration.
        if (!externalOwnerActive
                && !this.isInstallationCurrentConfirmed(0)) {
            this.cancelLocalControlPreparation();
            this.takeoverGuardState = TakeoverGuardState.ZEROING;
            return false;
        }

        final var snapshot = this.restControlSnapshot;

        if (!this.hasFreshRestControlSnapshot()
                || snapshot == null
                || snapshot.reportedCurrentMa() == null
                || snapshot.reportedCurrentTimestamp() == null
                || !this.isLiveChargerLimitConsistent(snapshot)) {
            this.chargerRestPollRequested = true;
            this.takeoverRecoveryMatchingPolls = 0;
            return false;
        }

        final long poll = snapshot.pollStartedAt();

        final boolean matches =
                snapshot.reportedCurrentMa() == originalMa;

        if (matches) {
            // Normal restoration: actual observation changed.
            if (this.isChargerCurrentConfirmed(
                    originalMa,
                    Math.max(
                            this.takeoverRestoreLastWrite,
                            this.takeoverRestoreAcceptedAt),
                    this.takeoverRestoreTimestampBeforeWrite)) {

                return this.finishTakeoverRestoration(externalOwnerActive);
            }

            // Already restored, e.g. after a process restart.
            // Require two distinct polls after entering restoration.
            final long barrier = Math.max(
                    this.takeoverRecoveryStartedAt,
                    Math.max(
                            this.takeoverRestoreLastWrite,
                            this.takeoverRestoreAcceptedAt));

            if (poll > barrier
                    && poll > this.takeoverRecoveryLastPoll) {
                this.takeoverRecoveryLastPoll = poll;
                this.takeoverRecoveryMatchingPolls++;
            }

            if (this.takeoverRecoveryMatchingPolls >= 2) {
                return this.finishTakeoverRestoration(externalOwnerActive);
            }

            return false;
        }

        this.takeoverRecoveryMatchingPolls = 0;
        this.takeoverRecoveryLastPoll = poll;

        final long confirmationTimeout = Math.max(
                30L, 3L * this.config.pollingIntervalSeconds())
                * 1000L;

        if (this.takeoverRestoreLastWrite > 0
                && now - this.takeoverRestoreLastWrite
                        < confirmationTimeout) {
            return false;
        }

        if (this.takeoverRestoreTimestampBeforeWrite == null) {
            this.takeoverRestoreTimestampBeforeWrite =
                    snapshot.reportedCurrentTimestamp();
        }

        this.takeoverRestoreLastWrite = now;
        this.takeoverRestoreAcceptedAt = 0L;
        this.writePending = true;

        LOG.info(
                "Zaptec takeover: restoring charger limit={} mA",
                originalMa);

        this.api.setMaxChargeCurrent(originalMa / 1000F)
                .whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;

                        if (!this.running
                                || this.takeoverGuardState
                                    != TakeoverGuardState.UNLOCKING) {
                            return;
                        }

                        if (error == null) {
                            this.takeoverRestoreAcceptedAt =
                                    this.componentManager
                                        .getClock().millis();
                        } else {
                            LOG.warn(
                                    "Zaptec takeover: restoration outcome unknown",
                                    error);
                        }
                    }
                });

        return false;
    }

    private boolean finishTakeoverRestoration(
            boolean externalOwnerActive) {
        if (!externalOwnerActive
                && (!this.isInstallationCurrentConfirmed(0)
                    || this.successfulInstallationPollStartedAt
                        <= Math.max(
                                this.takeoverRecoveryStartedAt,
                                Math.max(
                                        this.takeoverRestoreLastWrite,
                                        this.takeoverRestoreAcceptedAt)))) {
            return false;
        }

        try {
            this.takeoverStore.clear();
        } catch (IOException | RuntimeException e) {
            this.takeoverStoreFault = true;
            this.takeoverGuardState = TakeoverGuardState.FAULT;

            LOG.error(
                    "Zaptec takeover: failed to clear recovery state",
                    e);

            return false;
        }

        LOG.info(
                "Zaptec takeover: original charger limit restored={} mA",
                this.takeoverOriginalCurrentMa);

        this.takeoverOriginalCurrentMa = null;
        this.takeoverGuardState = TakeoverGuardState.READY;

        this.cancelLocalControlPreparation();

        return true;
    }

    @Override
    public synchronized boolean prepareLocalControl() {
        if (!this.running
                || !this.isEnabled()
                || !this.externalControlActive
                || !this.controlSuspended
                || this.config == null
                || this.config.readOnly()
                || this.config.maxCurrent() < 6
                || !this.isRestCommunicationHealthy()
                || (!this.requireFreshInstallationState()
                    || !this.hasInstallationControlCapability())) {
            this.cancelLocalControlPreparation();
            return false;
        }

        if (!this.preparingLocalControl) {
            this.preparingLocalControl = true;
            this.localPreparationAcceptedAt = 0L;
            this.localPreparationGeneration++;
            this.lastAcceptedCurrent = null;
            this.currentAcceptedAt = 0L;
            this.postPhaseReadyUntil = 0L;
            this.postPhaseCurrentUpdateUntil = 0L;
        }

        if (this.writePending) {
            return false;
        }

        if (this.localPreparationAcceptedAt > 0
                && this.successfulInstallationPollStartedAt
                        > this.localPreparationAcceptedAt
                && this.isInstallationCurrentConfirmed(0)) {
            return true;
        }

        final long now =
                this.componentManager.getClock().millis();

        final long confirmationTimeout = Math.max(
                30L, 3L * this.config.pollingIntervalSeconds())
                * 1000L;

        if (this.localPreparationAcceptedAt > 0
                && now - this.localPreparationAcceptedAt
                        < confirmationTimeout) {
            return false;
        }

        if (now - this.lastStopWrite < 10_000L) {
            return false;
        }

        this.lastStopWrite = now;
        this.lastWrite = now;
        this.writePending = true;
        this.localPreparationAcceptedAt = 0L;

        final long generation =
                this.localPreparationGeneration;

        LOG.info("Zaptec preparing local control: setting 0 A");

        this.api.setAvailableCurrent(
                this.config.installationId(), 0)
                .whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;
                        this.requestInstallationRestPoll();

                        if (!this.running
                                || !this.preparingLocalControl
                                || !this.externalControlActive
                                || generation
                                    != this.localPreparationGeneration) {
                            return;
                        }

                        if (error == null) {
                            this.localPreparationAcceptedAt =
                                    this.componentManager
                                        .getClock().millis();

                            LOG.info(
                                "Zaptec local control preparation accepted");
                        } else {
                            LOG.warn(
                                "Zaptec local control preparation failed",
                                error);
                        }
                    }
                });

        return false;
    }

    @Override
    public synchronized void cancelLocalControlPreparation() {
        if (this.preparingLocalControl) {
            this.localPreparationGeneration++;
        }

        this.preparingLocalControl = false;
        this.localPreparationAcceptedAt = 0L;
    }

    @Override
    public synchronized boolean prepareExternalControl() {
        if (this.isTakeoverRecoveryPending()
                || this.controlSuspended) {
            return false;
        }
        this.preparingExternalControl = true;
        this.postPhaseReadyUntil = 0L;

        if (!this.running || !this.isEnabled() || this.isReadOnly()
                || this.writePending
                || (!this.requireFreshInstallationState()
                    || !this.hasInstallationControlCapability())) {
            return false;
        }

        if (this.externalPreparationAcceptedAt > 0
                && this.successfulInstallationPollStartedAt
                        > this.externalPreparationAcceptedAt
                && this.isInstallationCurrentConfirmed(0)
                && Integer.valueOf(0).equals(
                        this.installationPhaseSwitchCurrentMa)) {
            if (this.phaseTarget != -1) {
                LOG.info("Zaptec pending phase switch cancelled for external control");
            }
            this.phaseTarget = -1;
            this.phaseAcceptedAt = 0;
            this.phaseDeadline = 0;
            this.phaseFailed = this.phaseAbortLatched;
            return true;
        }

        long now = this.componentManager.getClock().millis();

        final long confirmationTimeout = Math.max(
                30L, 3L * this.config.pollingIntervalSeconds()) * 1000L;

        if (this.externalPreparationAcceptedAt > 0
                && now - this.externalPreparationAcceptedAt < confirmationTimeout) {
            return false;
        }

        if (now - this.lastStopWrite < 10000L) {
            return false;
        }

        this.lastStopWrite = now;
        this.lastWrite = now;
        this.writePending = true;
        this.externalPreparationAcceptedAt = 0;
        this.lastAcceptedCurrent = null;

        this.api.setInstallationControl(
                this.config.installationId(), 0, false)
                .whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;
                        this.requestInstallationRestPoll();
                        if (!this.running
                                || this.externalControlActive
                                || !this.preparingExternalControl) {
                            return;
                        }
                        if (error == null) {
                            this.externalPreparationAcceptedAt =
                                    this.componentManager.getClock().millis();
                            LOG.info("Zaptec prepared for three-phase external control");
                        } else {
                            LOG.warn("Zaptec external control preparation failed", error);
                        }
                    }
                });

        return false;
    }

    @Override
    public synchronized void cancelExternalControlPreparation() {
        this.preparingExternalControl = false;
        this.externalPreparationAcceptedAt = 0;
    }

    @Override
    public synchronized void setControlSuspended(boolean suspended) {
        if (!suspended && this.isTakeoverRecoveryPending()) {
            return;
        }

        if (this.controlSuspended == suspended) {
            return;
        }

        this.controlSuspended = suspended;

        if (suspended) {
            this.postPhaseReadyUntil = 0L;
            this.postPhaseCurrentUpdateUntil = 0L;
            this.cancelExternalControlPreparation();
        }

        LOG.info("Zaptec local control suspended: {}", suspended);
    }

    @Override
    public synchronized void setExternalControlActive(boolean active) {
        if (!active && this.isTakeoverRecoveryPending()) {
            return;
        }

        if (!active) {
            this.resetTakeoverGuard();
        }

        if (active) {
            this.postPhaseReadyUntil = 0L;
            this.postPhaseCurrentUpdateUntil = 0L;
            this.cancelExternalControlPreparation();
            this.discardExternalPhaseTarget();
        }
        if (this.externalControlActive == active) return;

        final boolean amqpActive =
                this.getTelemetryMode() == TelemetryMode.AMQP_ACTIVE;

        final long existingRefreshDeadline =
                this.isExpectedInstallationRefreshPending()
                        ? this.installationRefreshDeadline
                        : 0L;

        final boolean expectedRefresh =
                amqpActive
                && this.hasKnownInstallationState()
                && this.isRestCommunicationHealthy();

        this.externalControlActive = active;
        this.lastAcceptedCurrent = null;
        this.currentAcceptedAt = 0;

        if (amqpActive) {
            this.invalidateInstallationSnapshot();

            if (existingRefreshDeadline > 0L) {
                // Preserve the original deadline across repeated
                // ownership changes. Never extend an ongoing grace period.
                this.installationRefreshDeadline =
                        existingRefreshDeadline;

            } else if (expectedRefresh) {
                this.installationRefreshDeadline =
                        this.componentManager.getClock().millis()
                        + Math.max(30L,
                                3L * this.config.pollingIntervalSeconds())
                            * 1000L;
            }
        } else {
            // Preserve REST-only ownership transition semantics.
            this.requestInstallationRestPoll();
        }

        this.chargerRestPollRequested = true;
        LOG.info("Zaptec external control active: {}", active);
    }

    private void discardExternalPhaseTarget() {
        if (this.writePending || this.phaseTarget == -1) {
            return;
        }

        LOG.info("Zaptec pending phase target discarded for external control: {}",
                this.phaseTarget);

        this.phaseTarget = -1;
        this.phaseAcceptedAt = 0;
        this.phaseDeadline = 0;
        this.phaseModeTimestampBeforeWrite = null;
        this.phaseFailed = this.phaseAbortLatched;

        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_PENDING)
                .setNextValue(false);
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_FAILED)
                .setNextValue(this.phaseFailed);
    }

    @Override
    public synchronized boolean isPhaseAbortLatched() {
        return this.phaseAbortLatched;
    }

    @Override
    public synchronized boolean isControlQuiescent() {
        // External ownership requires local writes to be quiescent.
        // Physical phase confirmation may be unavailable during an API outage.
        return this.externalControlActive && !this.writePending;
    }

    @Override
    public synchronized boolean isReadOnly() {
        return this.externalControlActive
                || this.isTakeoverRecoveryPending()
                || this.config == null
                || this.config.readOnly()
                || this.config.maxCurrent() < 6;
    }
}
