package io.openems.edge.evse.chargepoint.zaptec;

import static org.osgi.service.component.annotations.ConfigurationPolicy.REQUIRE;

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

    private BridgeHttp httpBridge;
    private ZaptecApiClient api;
    private volatile Config config;
    private volatile boolean running;
    private volatile boolean requestPending;
    private volatile long lastPoll;
    private volatile int chargerState = -1;
    private volatile long lastSuccessfulPoll;

    private volatile boolean installationRequestPending;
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
    private volatile boolean externalControlActive;
    private int phaseMode = -1;
    private int phaseTarget = -1;
    private long phaseDeadline;
    private long phaseAcceptedAt;
    private long lastPhaseWrite = System.currentTimeMillis();
    private boolean phaseFailed;
    private static final Pattern CP = Pattern.compile("\\bCP:\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern TEMP = Pattern.compile("T_EM:\\s*([-0-9.]+)\\s+([-0-9.]+)\\s+([-0-9.]+)\\s+T_M:\\s*([-0-9.]+)\\s+([-0-9.]+)");
    private long lastWrite;
    private Integer lastAcceptedCurrent;
    private Integer reportedCurrentMa;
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
    private void activate(ComponentContext context, Config config) {
        super.activate(context, config.id(), config.alias(), config.enabled());
        this.config = config;
        this.externalControlActive = config.startWithExternalControl();
        this.httpBridge = this.httpBridgeFactory.get();
        this.api = new ZaptecApiClient(
                this.httpBridge,
                config.username(),
                config.password(),
                config.chargerId(),
                config.httpTimeoutSeconds());
        this.running = true;
    }

    @Deactivate
    protected void deactivate() {
        this.running = false;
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

        this.updatePhaseDiagnostics();
        this.updateInstallationDiagnostics();
        this.channel(EvseChargePointZaptec.ChannelId.EXTERNAL_CONTROL_ACTIVE).setNextValue(this.externalControlActive);
        this.channel(EvseChargePointZaptec.ChannelId.CONTROL_QUIESCENT).setNextValue(this.isControlQuiescent());
        long now = System.currentTimeMillis();
        if (this.requestPending
                || now - this.lastPoll
                        < this.config.pollingIntervalSeconds() * 1000L) {
            return;
        }

        this.requestPending = true;
        this.lastPoll = now;
        this.pollInstallation();

        CompletableFuture<JsonArray> future = this.api.getChargerState();

        future.whenComplete((states, error) -> {
            try {
                if (!this.running) {
                    return;
                }
                if (error != null) {
                    this.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED)
                            .setNextValue(false);
                    return;
                }
                this.channel(EvseChargePointZaptec.ChannelId.API_CONNECTED)
                        .setNextValue(true);
                this.processStates(states);
                this.lastSuccessfulPoll = System.currentTimeMillis();
            } finally {
                this.requestPending = false;
            }
        });
    }

    private synchronized void pollInstallation() {
        if (this.installationRequestPending
                || this.config.installationId().isBlank()) {
            return;
        }

        this.installationRequestPending = true;
        this.installationPollStartedAt = System.currentTimeMillis();

        this.api.getInstallationSettings(this.config.installationId())
                .whenComplete((settings, error) -> {
                    synchronized (this) {
                        try {
                            if (!this.running) {
                                return;
                            }

                            if (error != null) {
                                this.lastSuccessfulInstallationPoll = 0;
                                LOG.warn("Zaptec installation poll failed: "
                                        + error.getClass().getSimpleName());
                                return;
                            }

                            this.processInstallationSettings(settings);
                        } catch (RuntimeException e) {
                            this.lastSuccessfulInstallationPoll = 0;
                            LOG.warn("Invalid Zaptec installation settings");
                        } finally {
                            this.installationRequestPending = false;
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
        this.lastSuccessfulInstallationPoll = System.currentTimeMillis();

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

    private synchronized void updateInstallationDiagnostics() {
        boolean fresh = this.hasFreshInstallationState();

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_STATE_FRESH)
                .setNextValue(fresh);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT)
                .setNextValue(fresh ? this.installationAvailableCurrentMa : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L1)
                .setNextValue(fresh ? this.installationAvailableCurrentL1Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L2)
                .setNextValue(fresh ? this.installationAvailableCurrentL2Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_AVAILABLE_CURRENT_L3)
                .setNextValue(fresh ? this.installationAvailableCurrentL3Ma : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_MAX_CURRENT)
                .setNextValue(fresh ? this.installationMaxCurrentMa : null);

        this.channel(EvseChargePointZaptec.ChannelId.INSTALLATION_CHARGER_COUNT)
                .setNextValue(fresh ? this.installationChargerCount : null);
    }

    private boolean hasInstallationControlCapability() {
        return this.hasFreshInstallationState()
                && this.installationCurrentMode == 0
                && this.installationChargerCount == 1
                && this.installationMaxCurrentMa != null
                && this.installationMaxCurrentMa >= 6000;
    }

    private boolean isInstallationCurrentConfirmed(int amps) {
        int ma = amps * 1000;
        return this.hasFreshInstallationState()
                && java.util.Objects.equals(this.installationAvailableCurrentMa, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL1Ma, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL2Ma, ma)
                && java.util.Objects.equals(this.installationAvailableCurrentL3Ma, ma);
    }

    private boolean hasFreshInstallationState() {
        return this.config != null
                && this.lastSuccessfulInstallationPoll > 0
                && System.currentTimeMillis()
                        - this.lastSuccessfulInstallationPoll
                        <= Math.max(30L,
                                3L * this.config.pollingIntervalSeconds()) * 1000L;
    }

    private synchronized void processStates(JsonArray states) {
        this.phaseMode = -1;
        this.finalStopActive = null;
        this.reportedCurrentMa = null;
        this.chargerState = -1;
        for (var element : states) {
            var state = element.getAsJsonObject();
            if (!state.has("StateId") || !state.has("ValueAsString")
                    || state.get("ValueAsString").isJsonNull()) {
                continue;
            }

            int id = state.get("StateId").getAsInt();
            String value = state.get("ValueAsString").getAsString();

            try {
                switch (id) {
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
                case 710 -> {
                    int chargerState = Integer.parseInt(value);
                    this.chargerState = chargerState;

                    this.channel(EvseChargePointZaptec.ChannelId.CHARGER_STATE)
                            .setNextValue(chargerState);

                    this.channel(EvseChargePoint.ChannelId.IS_READY_FOR_CHARGING)
                            .setNextValue(chargerState == 2 || chargerState == 3);
                }
                case 718 -> {
                    this.finalStopActive = Integer.parseInt(value) != 0;
                    this.channel(EvseChargePointZaptec.ChannelId.FINAL_STOP_ACTIVE)
                            .setNextValue(this.finalStopActive);
                }
                case 510 -> {
                    this.reportedCurrentMa = (int) Math.round(Double.parseDouble(value) * 1000);
                    this.channel(EvseChargePointZaptec.ChannelId.MAX_CHARGE_CURRENT)
                            .setNextValue(this.reportedCurrentMa);
                }
                case 519 -> {
                    this.phaseMode = Integer.parseInt(value);
                    this.channel(EvseChargePointZaptec.ChannelId.PHASE_MODE).setNextValue(this.phaseMode);
                }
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
            } catch (NumberFormatException ignored) {
                // Keep other valid states if one value is malformed.
            }
        }

        this.resumeStatePoll = this.lastPoll;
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
            if (this.phaseMode == this.phaseTarget
                    && (this.isInstallationCurrentConfirmed(6)
                            || this.isInstallationCurrentConfirmed(0))
                    && this.phaseAcceptedAt > 0
                    && this.successfulInstallationPollStartedAt > this.phaseAcceptedAt
                    && this.resumeStatePoll > this.phaseAcceptedAt) {
                LOG.info("Zaptec phase switch confirmed: {}", this.phaseTarget);
                this.phaseTarget = -1;
                this.phaseFailed = false;
            } else if (System.currentTimeMillis() >= this.phaseDeadline) {
                this.phaseTarget = -1;
                this.phaseFailed = true;
            }
        }
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_PENDING).setNextValue(this.phaseTarget != -1);
        this.channel(EvseChargePointZaptec.ChannelId.PHASE_SWITCH_FAILED).setNextValue(this.phaseFailed);
        this.channel(EvseChargePointZaptec.ChannelId.TOKEN_VALID)
                .setNextValue(this.api.isTokenValid());
    }
    private boolean hasConfiguredControlCapability() {
        return this.config != null
                && !this.config.readOnly()
                && this.config.maxCurrent() >= 6;
    }
    @Override
    public synchronized ChargePointAbilities getChargePointAbilities() {
        int chargerState = this.chargerState;

        var builder = ChargePointAbilities.create()
                .setIsEvConnected(chargerState == 2 || chargerState == 3 || chargerState == 5)
                .setIsReadyForCharging(this.getIsReadyForCharging()
                        || (this.config != null && this.config.resumeExternalStop()
                            && this.hasConfiguredControlCapability() && this.hasFreshState()
                            && chargerState == 5 && Boolean.TRUE.equals(this.finalStopActive)
                            && !this.resumeFailed));
        if (this.hasConfiguredControlCapability()
                && this.hasFreshState()
                && this.hasInstallationControlCapability()
                && this.maxCurrent() >= 6
                && (this.phaseMode == 1 || this.phaseMode == 4)) {
            boolean single = this.phaseMode == 1;
            builder.setApplySetPoint(new ApplySetPoint.Ability.Ampere(
                    single ? SingleOrThreePhase.SINGLE_PHASE : SingleOrThreePhase.THREE_PHASE, 6, this.maxCurrent()));
            if (this.canSwitchPhase()) {
                int phases = single ? 3 : 1;
                builder.setPhaseSwitchManualWithoutZeroSetPoint(
                        single ? PhaseSwitchDirection.TO_THREE_PHASE : PhaseSwitchDirection.TO_SINGLE_PHASE,
                        new ApplySetPoint.Ability.Watt(single ? SingleOrThreePhase.THREE_PHASE : SingleOrThreePhase.SINGLE_PHASE,
                                6 * 230 * phases, this.maxCurrent() * 230 * phases, 230 * phases));
            }
        }
        return builder.build();
    }

    @Override
    public synchronized void apply(ChargePointActions actions) {
        if (!this.running || !this.isEnabled() || this.isReadOnly()
                || !this.hasFreshState()
                || !this.hasInstallationControlCapability()
                || this.writePending || actions == null
                || (this.phaseMode != 1 && this.phaseMode != 4)) {
            return;
        }
        if (this.chargerState != 2 && this.chargerState != 3 && this.chargerState != 5) {
            this.lastAcceptedCurrent = null;
            return;
        }
        if (!(actions.applySetPoint() instanceof ApplySetPoint.Action.Ampere action)) {
            return;
        }

        int requested = action.value();

        // Block positive current changes while switching phases.
        // A charging stop must remain possible.
        if (this.phaseTarget != -1 && requested >= 6) {
            return;
        }

        if (actions.phaseSwitch() != null) {
            LOG.info("Zaptec phase switch requested: direction={}, requested={} A, idealPower={} W, currentPhase={}, canSwitch={}",
                    actions.phaseSwitch().direction(), requested,
                    actions.idealSetPointInWatt(), this.phaseMode,
                    this.canSwitchPhase());
        }

        if (actions.phaseSwitch() != null && requested >= 6) {
            var direction = actions.phaseSwitch().direction();
            if (direction != null && this.canSwitchPhase()) {
                int target = direction == PhaseSwitchDirection.TO_SINGLE_PHASE ? 1 : 4;
                if (target != this.phaseMode) {
                    this.phaseTarget = target;
                    this.phaseAcceptedAt = 0;
                    this.lastPhaseWrite = System.currentTimeMillis();
                    this.lastWrite = this.lastPhaseWrite;
                    this.lastAcceptedCurrent = null;
                    this.currentAcceptedAt = 0;
                    this.phaseDeadline = this.lastPhaseWrite + Math.max(30, this.config.phaseSwitchTimeoutSeconds()) * 1000L;
                    this.writePending = true;
                    this.api.setInstallationControl(
                            this.config.installationId(), 6, target == 1).whenComplete((result, error) -> {
                        synchronized (this) {
                            this.writePending = false;
                            if (error != null) {
                                this.phaseTarget = -1;
                                this.phaseFailed = true;
                                this.lastAcceptedCurrent = null;
                                LOG.warn("Zaptec phase switch request failed");
                            } else if (this.running) {
                                this.lastAcceptedCurrent =
                                        this.externalControlActive ? null : 6;
                                this.currentAcceptedAt = System.currentTimeMillis();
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
        long now = System.currentTimeMillis();
        // Resume only on a live positive action, after a successful current write
        // and a subsequent poll confirming a positive limit and the stop flag.
        if (amps >= 6 && this.config.resumeExternalStop() && this.chargerState == 5
                && Boolean.TRUE.equals(this.finalStopActive) && this.lastAcceptedCurrent != null
                && this.lastAcceptedCurrent == amps && this.currentAcceptedAt > 0
                && this.resumeStatePoll > this.currentAcceptedAt
                && this.isInstallationCurrentConfirmed(amps)
                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
            if (!this.resumeFailed && this.resumeAttempts < 3 && now - this.lastResume >= 60000L) {
                this.lastResume = now;
                this.resumeAttempts++;
                this.writePending = true;
                this.api.resumeCharging().whenComplete((result, error) -> {
                    synchronized (this) {
                        this.writePending = false;
                        if (error != null) LOG.warn("Zaptec resume request failed: " + error.getClass().getSimpleName());
                    }
                });
            }
            return;
        }
        if (this.lastAcceptedCurrent != null && this.lastAcceptedCurrent == amps
                && this.isInstallationCurrentConfirmed(amps)
                && this.successfulInstallationPollStartedAt > this.currentAcceptedAt) {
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
        } else if (now - this.lastWrite
                < Math.max(1, this.config.currentUpdateIntervalSeconds()) * 1000L) {
            return;
        }
        this.writePending = true;
        this.lastWrite = now;
        this.api.setAvailableCurrent(
                this.config.installationId(), amps).whenComplete((result, error) -> {
            synchronized (this) {
                this.writePending = false;
                if (!this.running) {
                    return;
                }
                if (error == null) {
                    this.lastAcceptedCurrent =
                            this.externalControlActive ? null : amps;
                    this.currentAcceptedAt = System.currentTimeMillis();
                    LOG.info("Zaptec accepted installation current: {} A", amps);
                } else {
                    this.lastAcceptedCurrent = null;
                    LOG.warn("Zaptec current update failed: " + error.getClass().getSimpleName());
                }
            }
        });
    }

    private long phaseSwitchRemainingSeconds() {
        long remaining = Math.max(0L, Math.max(1, this.config.phaseSwitchIntervalSeconds()) * 1000L
                - (System.currentTimeMillis() - this.lastPhaseWrite));
        return (remaining + 999L) / 1000L;
    }

    private String phaseSwitchBlockedReason() {
        if (!this.running || !this.isEnabled()) return "DISABLED";
        if (this.isReadOnly()) return "READ_ONLY";
        if (!this.config.phaseSwitchEnabled()) return "PHASE_SWITCH_DISABLED";
        if (!this.hasInstallationControlCapability()) return "INSTALLATION_NOT_READY";
        if (this.maxCurrent() < 6) return "INSUFFICIENT_CURRENT";
        if (this.config.installationId().isBlank()) return "MISSING_INSTALLATION_ID";
        if (!this.hasFreshState()) return "STALE_STATE";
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

    private boolean hasFreshState() {
        return this.config != null && this.lastSuccessfulPoll > 0
                && System.currentTimeMillis() - this.lastSuccessfulPoll
                        <= Math.max(30L, 3L * this.config.pollingIntervalSeconds()) * 1000L;
    }

    @Override
    public PhaseRotation getPhaseRotation() {
        return PhaseRotation.L1_L2_L3;
    }

    @Override
    public synchronized void setExternalControlActive(boolean active) {
        if (this.externalControlActive == active) return;
        this.externalControlActive = active;
        this.lastAcceptedCurrent = null;
        this.currentAcceptedAt = 0;
        LOG.info("Zaptec external control active: {}", active);
    }

    @Override
    public synchronized boolean isControlQuiescent() {
        return this.externalControlActive && !this.writePending && this.phaseTarget == -1;
    }

    @Override
    public boolean isReadOnly() {
        return this.externalControlActive || this.config == null || this.config.readOnly() || this.config.maxCurrent() < 6;
    }
}
