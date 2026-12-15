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
        CONTROL_PILOT_CURRENT(Doc.of(OpenemsType.INTEGER)),
        TEMPERATURE_MAX(Doc.of(OpenemsType.FLOAT)),
        DIAGNOSTIC_INFO(Doc.of(OpenemsType.STRING)),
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
