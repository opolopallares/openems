package io.openems.edge.controller.evse.handover;

import io.openems.common.test.AbstractComponentConfig;

@SuppressWarnings("all")
public class MyConfig extends AbstractComponentConfig implements Config {

    public static class Builder {
        private String id = "ctrlEvseHandover0";
        private String alias = "EVSE Handover";
        private boolean enabled = false;
        private String zaptec_id = "evseChargePointZaptec0";
        private String tibber_id = "tibberSmartCharging0";
        private String stateDirectory = "./state/evse-handover";
        private String evse_id = "ctrlEvseSingle0";
        private String cluster_id = "ctrlEvseCluster0";
        private int scheduleLeadSeconds = 120;
        private String ess_id = "batteryInverter0";
        private OwnershipMode mode = OwnershipMode.TIBBER;
        private int takeoverPower = 1500;
        private int takeoverSeconds = 180;
        private int releasePower = 1000;
        private int releaseSeconds = 600;
        private int minimumOwnershipSeconds = 900;
        private int timeoutSeconds = 120;
        private int restFailureTimeoutSeconds = 120;
        private int restRecoverySeconds = 300;
        private int batteryReleaseSeconds = 120;
        private int chargingThreshold = 100;
        private String webconsole_configurationFactory_nameHint = "EVSE Handover [{id}]";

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

        public Builder setZaptec_id(String zaptec_id) {
            this.zaptec_id = zaptec_id;
            return this;
        }

        public Builder setTibber_id(String tibber_id) {
            this.tibber_id = tibber_id;
            return this;
        }

        public Builder setStateDirectory(String stateDirectory) {
            this.stateDirectory = stateDirectory;
            return this;
        }

        public Builder setEvse_id(String evse_id) {
            this.evse_id = evse_id;
            return this;
        }

        public Builder setCluster_id(String cluster_id) {
            this.cluster_id = cluster_id;
            return this;
        }

        public Builder setScheduleLeadSeconds(int scheduleLeadSeconds) {
            this.scheduleLeadSeconds = scheduleLeadSeconds;
            return this;
        }

        public Builder setEss_id(String ess_id) {
            this.ess_id = ess_id;
            return this;
        }

        public Builder setMode(OwnershipMode mode) {
            this.mode = mode;
            return this;
        }

        public Builder setTakeoverPower(int takeoverPower) {
            this.takeoverPower = takeoverPower;
            return this;
        }

        public Builder setTakeoverSeconds(int takeoverSeconds) {
            this.takeoverSeconds = takeoverSeconds;
            return this;
        }

        public Builder setReleasePower(int releasePower) {
            this.releasePower = releasePower;
            return this;
        }

        public Builder setReleaseSeconds(int releaseSeconds) {
            this.releaseSeconds = releaseSeconds;
            return this;
        }

        public Builder setMinimumOwnershipSeconds(int minimumOwnershipSeconds) {
            this.minimumOwnershipSeconds = minimumOwnershipSeconds;
            return this;
        }

        public Builder setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
            return this;
        }

        public Builder setRestFailureTimeoutSeconds(int restFailureTimeoutSeconds) {
            this.restFailureTimeoutSeconds = restFailureTimeoutSeconds;
            return this;
        }

        public Builder setRestRecoverySeconds(int restRecoverySeconds) {
            this.restRecoverySeconds = restRecoverySeconds;
            return this;
        }

        public Builder setBatteryReleaseSeconds(int batteryReleaseSeconds) {
            this.batteryReleaseSeconds = batteryReleaseSeconds;
            return this;
        }

        public Builder setChargingThreshold(int chargingThreshold) {
            this.chargingThreshold = chargingThreshold;
            return this;
        }

        public Builder setWebconsole_configurationFactory_nameHint(String webconsole_configurationFactory_nameHint) {
            this.webconsole_configurationFactory_nameHint = webconsole_configurationFactory_nameHint;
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
    public String zaptec_id() {
        return this.builder.zaptec_id;
    }

    @Override
    public String tibber_id() {
        return this.builder.tibber_id;
    }

    @Override
    public String stateDirectory() {
        return this.builder.stateDirectory;
    }

    @Override
    public String evse_id() {
        return this.builder.evse_id;
    }

    @Override
    public String cluster_id() {
        return this.builder.cluster_id;
    }

    @Override
    public int scheduleLeadSeconds() {
        return this.builder.scheduleLeadSeconds;
    }

    @Override
    public String ess_id() {
        return this.builder.ess_id;
    }

    @Override
    public OwnershipMode mode() {
        return this.builder.mode;
    }

    @Override
    public int takeoverPower() {
        return this.builder.takeoverPower;
    }

    @Override
    public int takeoverSeconds() {
        return this.builder.takeoverSeconds;
    }

    @Override
    public int releasePower() {
        return this.builder.releasePower;
    }

    @Override
    public int releaseSeconds() {
        return this.builder.releaseSeconds;
    }

    @Override
    public int minimumOwnershipSeconds() {
        return this.builder.minimumOwnershipSeconds;
    }

    @Override
    public int timeoutSeconds() {
        return this.builder.timeoutSeconds;
    }

    @Override
    public int restFailureTimeoutSeconds() {
        return this.builder.restFailureTimeoutSeconds;
    }

    @Override
    public int restRecoverySeconds() {
        return this.builder.restRecoverySeconds;
    }

    @Override
    public int batteryReleaseSeconds() {
        return this.builder.batteryReleaseSeconds;
    }

    @Override
    public int chargingThreshold() {
        return this.builder.chargingThreshold;
    }

    @Override
    public String webconsole_configurationFactory_nameHint() {
        return this.builder.webconsole_configurationFactory_nameHint;
    }
}
