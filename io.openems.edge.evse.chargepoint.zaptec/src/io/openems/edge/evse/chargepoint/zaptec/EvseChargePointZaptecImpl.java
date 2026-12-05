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
    private boolean writePending;
    private volatile boolean externalControlActive;
    private int phaseMode = -1;
    private int phaseTarget = -1;
    private long phaseDeadline;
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

    private synchronized void processStates(JsonArray states) {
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
            if (this.phaseMode == this.phaseTarget) {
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
        if (this.hasConfiguredControlCapability() && this.hasFreshState() && (this.phaseMode == 1 || this.phaseMode == 4)) {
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
                || !this.hasFreshState() || this.writePending || actions == null
                || this.phaseTarget != -1 || (this.phaseMode != 1 && this.phaseMode != 4)) {
            return;
        }
        if (this.chargerState != 2 && this.chargerState != 3 && this.chargerState != 5) {
            this.lastAcceptedCurrent = null;
            return;
        }
        if (actions.phaseSwitch() != null) {
            var direction = actions.phaseSwitch().direction();
            if (direction != null && this.canSwitchPhase()) {
                int target = direction == PhaseSwitchDirection.TO_SINGLE_PHASE ? 1 : 4;
                if (target != this.phaseMode) {
                    this.phaseTarget = target;
                    this.lastPhaseWrite = System.currentTimeMillis();
                    this.phaseDeadline = this.lastPhaseWrite + Math.max(30, this.config.phaseSwitchTimeoutSeconds()) * 1000L;
                    this.writePending = true;
                    this.api.setPhaseMode(this.config.installationId(), target == 1).whenComplete((result, error) -> {
                        synchronized (this) {
                            this.writePending = false;
                            if (error != null) {
                                this.phaseTarget = -1;
                                this.phaseFailed = true;
                            }
                        }
                    });
                }
            }
            return;
        }
        if (!(actions.applySetPoint() instanceof ApplySetPoint.Action.Ampere action)) return;
        int requested = action.value();
        // Never round an insufficient charging budget up to 6 A.
        int amps = requested < 6 ? 0 : Math.min(requested, this.maxCurrent());
        long now = System.currentTimeMillis();
        // Resume only on a live positive action, after a successful current write
        // and a subsequent poll confirming a positive limit and the stop flag.
        if (amps >= 6 && this.config.resumeExternalStop() && this.chargerState == 5
                && Boolean.TRUE.equals(this.finalStopActive) && this.lastAcceptedCurrent != null
                && this.lastAcceptedCurrent == amps && this.currentAcceptedAt > 0
                && this.resumeStatePoll > this.currentAcceptedAt
                && this.reportedCurrentMa != null && this.reportedCurrentMa == amps * 1000) {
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
                && this.reportedCurrentMa != null && this.reportedCurrentMa == amps * 1000) {
            return;
        }
        if (now - this.lastWrite < Math.max(1, this.config.currentUpdateIntervalSeconds()) * 1000L) {
            return;
        }
        this.writePending = true;
        this.lastWrite = now;
        this.api.setMaxChargeCurrent(amps).whenComplete((result, error) -> {
            synchronized (this) {
                this.writePending = false;
                if (!this.running) {
                    return;
                }
                if (error == null) {
                    this.lastAcceptedCurrent = amps;
                    this.currentAcceptedAt = System.currentTimeMillis();
                    LOG.info("Zaptec accepted current limit: " + amps + " A");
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
        return Math.max(6, Math.min(16, this.config.maxCurrent()));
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
