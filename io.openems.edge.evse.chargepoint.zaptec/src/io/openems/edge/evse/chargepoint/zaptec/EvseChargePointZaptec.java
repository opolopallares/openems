package io.openems.edge.evse.chargepoint.zaptec;

import io.openems.common.types.OpenemsType;
import io.openems.common.channel.AccessMode;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.evse.api.chargepoint.EvseChargePoint;

public interface EvseChargePointZaptec extends EvseChargePoint {

    void setExternalControlActive(boolean active);

    void setControlSuspended(boolean suspended);

    boolean isControlQuiescent();

    boolean isRestCommunicationHealthy();

    boolean isPhaseAbortLatched();

    boolean prepareExternalControl();

    boolean isPreparingExternalControl();

    void cancelExternalControlPreparation();

    boolean prepareTakeoverGuard();

    boolean isTakeoverRecoveryPending();

    boolean completeTakeoverGuard();

    boolean recoverTakeoverGuard(boolean externalOwnerActive);

    void resetTakeoverGuard();

    boolean prepareLocalControl();

    void cancelLocalControlPreparation();


    public enum ChannelId implements io.openems.edge.common.channel.ChannelId {

        EXTERNAL_CONTROL_ACTIVE(Doc.of(OpenemsType.BOOLEAN)),
        CONTROL_SUSPENDED(Doc.of(OpenemsType.BOOLEAN)),
        CONTROL_QUIESCENT(Doc.of(OpenemsType.BOOLEAN)),
        SET_EXTERNAL_CONTROL_ACTIVE(Doc.of(OpenemsType.BOOLEAN).accessMode(AccessMode.WRITE_ONLY)),
        CHARGER_STATE(Doc.of(OpenemsType.INTEGER)),
        CHARGE_POWER(Doc.of(OpenemsType.FLOAT)),
        FINAL_STOP_ACTIVE(Doc.of(OpenemsType.BOOLEAN)),
        PHASE_MODE(Doc.of(OpenemsType.INTEGER)),
        MAX_CHARGE_CURRENT(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_AVAILABLE_CURRENT(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_AVAILABLE_CURRENT_L1(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_AVAILABLE_CURRENT_L2(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_AVAILABLE_CURRENT_L3(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_MAX_CURRENT(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_CHARGER_COUNT(Doc.of(OpenemsType.INTEGER)),
        INSTALLATION_STATE_FRESH(Doc.of(OpenemsType.BOOLEAN)),
        ASSIGNED_CURRENT(Doc.of(OpenemsType.INTEGER)),
        API_CONNECTED(Doc.of(OpenemsType.BOOLEAN)),
        REST_COMMUNICATION_HEALTHY(Doc.of(OpenemsType.BOOLEAN)),
        TOKEN_VALID(Doc.of(OpenemsType.BOOLEAN)),
        SERVICE_BUS_CONNECTED(Doc.of(OpenemsType.BOOLEAN)),
        SERVICE_BUS_SYNCHRONIZED(Doc.of(OpenemsType.BOOLEAN)),
        SERVICE_BUS_RECEIVED_MESSAGES(Doc.of(OpenemsType.LONG)),
        SERVICE_BUS_REJECTED_MESSAGES(Doc.of(OpenemsType.LONG)),
        SERVICE_BUS_CONNECTION_GENERATION(Doc.of(OpenemsType.LONG)),
        TELEMETRY_MODE(Doc.of(OpenemsType.STRING)),
        REST_GET_COUNT(Doc.of(OpenemsType.LONG)),
        REST_POST_COUNT(Doc.of(OpenemsType.LONG)),
        REST_AUTH_COUNT(Doc.of(OpenemsType.LONG)),
        REST_ERROR_COUNT(Doc.of(OpenemsType.LONG)),
        LAST_CHARGER_SNAPSHOT_AGE(Doc.of(OpenemsType.LONG)),
        LAST_INSTALLATION_SNAPSHOT_AGE(Doc.of(OpenemsType.LONG)),
        LAST_SERVICE_BUS_MESSAGE_AGE(Doc.of(OpenemsType.LONG)),
        CONTROL_PILOT_CURRENT(Doc.of(OpenemsType.INTEGER)),
        TEMPERATURE_MAX(Doc.of(OpenemsType.FLOAT)),
        DIAGNOSTIC_INFO(Doc.of(OpenemsType.STRING)),
        WARNING_MASK(Doc.of(OpenemsType.STRING)),
        WARNING_CODES(Doc.of(OpenemsType.STRING)),
        WARNING_COUNT(Doc.of(OpenemsType.INTEGER)),
        WARNINGS_ACTIVE(Doc.of(OpenemsType.BOOLEAN)),
        WARNINGS_KNOWN(Doc.of(OpenemsType.BOOLEAN)),
        NOTIFICATION_MASK(Doc.of(OpenemsType.STRING)),
        MID_FAULT_FLAGS(Doc.of(OpenemsType.STRING)),
        CLOUD_CONNECTION_STATUS(Doc.of(OpenemsType.STRING)),
        PHASE_SWITCH_PENDING(Doc.of(OpenemsType.BOOLEAN)),
        PHASE_SWITCH_FAILED(Doc.of(OpenemsType.BOOLEAN)),
        PHASE_SWITCH_AVAILABLE(Doc.of(OpenemsType.BOOLEAN)),
        PHASE_SWITCH_REMAINING_SECONDS(Doc.of(OpenemsType.INTEGER)),
        PHASE_SWITCH_BLOCKED_REASON(Doc.of(OpenemsType.STRING)),
        RESUME_ATTEMPTS(Doc.of(OpenemsType.INTEGER)),
        RESUME_FAILED(Doc.of(OpenemsType.BOOLEAN));

        private final Doc doc;

        private ChannelId(Doc doc) {
            this.doc = doc;
        }

        @Override
        public Doc doc() {
            return this.doc;
        }
    }
}
