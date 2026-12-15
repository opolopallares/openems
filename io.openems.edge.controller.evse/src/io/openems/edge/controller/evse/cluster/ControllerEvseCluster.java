package io.openems.edge.controller.evse.cluster;

import static io.openems.common.channel.PersistencePriority.HIGH;
import static io.openems.common.channel.Unit.WATT;
import static io.openems.common.types.OpenemsType.BOOLEAN;
import static io.openems.common.types.OpenemsType.INTEGER;

import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;

public interface ControllerEvseCluster extends OpenemsComponent {

	public enum ChannelId implements io.openems.edge.common.channel.ChannelId {
		NATIVE_EXCESS_POWER(Doc.of(INTEGER) //
                .unit(WATT) //
                .persistencePriority(HIGH) //
                .text("Native EVSE surplus budget")),

        TOU_EXCESS_POWER(Doc.of(INTEGER) //
                .unit(WATT) //
                .persistencePriority(HIGH) //
                .text("Time-of-Use EVSE surplus budget")),

        BATTERY_RESERVED_POWER(Doc.of(INTEGER) //
                .unit(WATT) //
                .persistencePriority(HIGH) //
                .text("Power reserved for ESS charging")),

        TOU_BUDGET_VALID(Doc.of(BOOLEAN) //
                .persistencePriority(HIGH) //
                .text("Time-of-Use budget calculation is valid")),

        TOU_BUDGET_ACTIVE(Doc.of(BOOLEAN) //
                .persistencePriority(HIGH) //
                .text("Time-of-Use budget allocation is enabled")),
        ;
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