package io.openems.edge.controller.evse.cluster;

import io.openems.common.test.AbstractComponentConfig;

@SuppressWarnings("all")
public class MyConfig extends AbstractComponentConfig implements Config {

	public static class Builder {
		private String id;
		private DistributionStrategy distributionStrategy;
		private String[] ctrlIds;
		private LogVerbosity logVerbosity;
        private boolean useTouBudget = false;
        private String touControllerId = "ctrlEssTimeOfUseTariff0";
        private String essId = "batteryInverter0";
        private int batteryPrioritySoc = 95;

		private Builder() {
		}

		public Builder setId(String id) {
			this.id = id;
			return this;
		}

		public Builder setDistributionStrategy(DistributionStrategy distributionStrategy) {
			this.distributionStrategy = distributionStrategy;
			return this;
		}

		public Builder setCtrlIds(String... ctrlIds) {
			this.ctrlIds = ctrlIds;
			return this;
		}

		public Builder setLogVerbosity(LogVerbosity logVerbosity) {
			this.logVerbosity = logVerbosity;
			return this;
		}

        public Builder setUseTouBudget(boolean value) {
            this.useTouBudget = value;
            return this;
        }

        public Builder setTouControllerId(String value) {
            this.touControllerId = value;
            return this;
        }

        public Builder setEssId(String value) {
            this.essId = value;
            return this;
        }

        public Builder setBatteryPrioritySoc(int value) {
            this.batteryPrioritySoc = value;
            return this;
        }

		public MyConfig build() {
			return new MyConfig(this);
		}
	}

	/**
	 * Create a Config builder.
	 *
	 * @return a {@link Builder}
	 */
	public static Builder create() {
		return new Builder();
	}

	private final Builder builder;

	private MyConfig(Builder builder) {
		super(Config.class, builder.id);
		this.builder = builder;
	}

	@Override
	public DistributionStrategy distributionStrategy() {
		return this.builder.distributionStrategy;
	}

	@Override
	public String[] ctrl_ids() {
		return this.builder.ctrlIds;
	}

    @Override
    public boolean useTouBudget() {
        return this.builder.useTouBudget;
    }

    @Override
    public String touController_id() {
        return this.builder.touControllerId;
    }

    @Override
    public String ess_id() {
        return this.builder.essId;
    }

    @Override
    public int batteryPrioritySoc() {
        return this.builder.batteryPrioritySoc;
    }

	@Override
	public LogVerbosity logVerbosity() {
		return this.builder.logVerbosity;
	}
}
