package io.openems.edge.controller.evse.handover;
import io.openems.common.types.OpenemsType;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;
public interface ControllerEvseHandover extends OpenemsComponent {
 enum ChannelId implements io.openems.edge.common.channel.ChannelId {
  ACTIVE_OWNER(Doc.of(OpenemsType.STRING)), HANDOVER_STATE(Doc.of(OpenemsType.STRING)),
  HANDOVER_REASON(Doc.of(OpenemsType.STRING)), AVAILABLE_PV_SURPLUS(Doc.of(OpenemsType.INTEGER)),
  EFFECTIVE_PV_BUDGET(Doc.of(OpenemsType.INTEGER)),
  NEXT_SCHEDULED_CHARGE(Doc.of(OpenemsType.STRING)),
  SCHEDULED_CHARGE_POWER(Doc.of(OpenemsType.INTEGER)),
  SCHEDULE_TAKEOVER_REQUESTED(Doc.of(OpenemsType.BOOLEAN)),
  SCHEDULE_OBSERVER_STATUS(Doc.of(OpenemsType.STRING)),
  REST_FAILOVER_STATE(Doc.of(OpenemsType.STRING)),
  REST_FAILOVER_REQUIRED(Doc.of(OpenemsType.BOOLEAN)),
  REST_LOCAL_CONTROL_ALLOWED(Doc.of(OpenemsType.BOOLEAN)),
  ESS_DISCHARGE_BLOCKED(Doc.of(OpenemsType.BOOLEAN)), HANDOVER_FAILED(Doc.of(OpenemsType.BOOLEAN));
  private final Doc doc;
  ChannelId(Doc doc) { this.doc=doc; }
  public Doc doc() { return this.doc; }
 }
}
