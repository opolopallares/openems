package io.openems.edge.tibber.smartcharging;

import io.openems.common.test.AbstractComponentConfig;

@SuppressWarnings("all")
public class MyConfig extends AbstractComponentConfig implements Config {

    public static class Builder {
        private String id = "tibberSmartCharging0";
        private String alias = "Tibber Smart Charging";
        private boolean enabled = true;
        private boolean readOnly = true;
        private String email = "";
        private String password = "";
        private String homeId = "";
        private String vehicleId = "";
        private int pollingIntervalSeconds = 60;
        private int httpTimeoutSeconds = 15;

        public Builder setId(String id) {
            this.id = id;
            return this;
        }

        public Builder setAlias(String alias) {
            this.alias = alias;
            return this;
        }

        public Builder setEnabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder setReadOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        public Builder setEmail(String email) {
            this.email = email;
            return this;
        }

        public Builder setPassword(String password) {
            this.password = password;
            return this;
        }

        public Builder setHomeId(String homeId) {
            this.homeId = homeId;
            return this;
        }

        public Builder setVehicleId(String vehicleId) {
            this.vehicleId = vehicleId;
            return this;
        }

        public Builder setPollingIntervalSeconds(int pollingIntervalSeconds) {
            this.pollingIntervalSeconds = pollingIntervalSeconds;
            return this;
        }

        public Builder setHttpTimeoutSeconds(int httpTimeoutSeconds) {
            this.httpTimeoutSeconds = httpTimeoutSeconds;
            return this;
        }

        public MyConfig build() {
            return new MyConfig(this);
        }
    }

    public static Builder create() {
        return new Builder();
    }

    private final Builder builder;

    private MyConfig(Builder builder) {
        super(Config.class, builder.id);
        this.builder = builder;
    }

    @Override
    public String alias() {
        return this.builder.alias;
    }

    @Override
    public boolean enabled() {
        return this.builder.enabled;
    }

    @Override
    public boolean readOnly() {
        return this.builder.readOnly;
    }

    @Override
    public String email() {
        return this.builder.email;
    }

    @Override
    public String password() {
        return this.builder.password;
    }

    @Override
    public String homeId() {
        return this.builder.homeId;
    }

    @Override
    public String vehicleId() {
        return this.builder.vehicleId;
    }

    @Override
    public int pollingIntervalSeconds() {
        return this.builder.pollingIntervalSeconds;
    }

    @Override
    public int httpTimeoutSeconds() {
        return this.builder.httpTimeoutSeconds;
    }
}
