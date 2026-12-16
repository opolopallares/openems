package io.openems.edge.evse.chargepoint.zaptec;

import io.openems.common.test.AbstractComponentConfig;

@SuppressWarnings("all")
public class MyConfig extends AbstractComponentConfig implements Config {

    public static class Builder {
        private String id = "evseChargePointZaptec0";
        private String alias = "Zaptec Go 2";
        private boolean enabled = true;
        private boolean readOnly = true;
        private boolean startWithExternalControl = false;
        private boolean resumeExternalStop = false;
        private String username = "";
        private String password = "";
        private String chargerId = "";
        private String installationId = "";
        private boolean enableServiceBus = false;
        private String serviceBusHost = "";
        private String serviceBusTopic = "";
        private String serviceBusSubscription = "default";
        private String serviceBusUsername = "";
        private String serviceBusPassword = "";
        private int pollingIntervalSeconds = 10;
        private int currentUpdateIntervalSeconds = 120;
        private int phaseSwitchIntervalSeconds = 300;
        private boolean phaseSwitchEnabled = false;
        private int phaseSwitchTimeoutSeconds = 240;
        private int phaseSwitchAbortTimeoutSeconds = 600;
        private int httpTimeoutSeconds = 15;
        private int maxCurrent = 16;
        private String takeoverStateDirectory =
                java.nio.file.Path.of(
                        System.getProperty("java.io.tmpdir"),
                        "openems-zaptec-test-"
                                + java.util.UUID.randomUUID())
                        .toString();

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

        public Builder setStartWithExternalControl(boolean startWithExternalControl) {
            this.startWithExternalControl = startWithExternalControl;
            return this;
        }

        public Builder setResumeExternalStop(boolean resumeExternalStop) {
            this.resumeExternalStop = resumeExternalStop;
            return this;
        }

        public Builder setUsername(String username) {
            this.username = username;
            return this;
        }

        public Builder setPassword(String password) {
            this.password = password;
            return this;
        }

        public Builder setChargerId(String chargerId) {
            this.chargerId = chargerId;
            return this;
        }

        public Builder setInstallationId(String installationId) {
            this.installationId = installationId;
            return this;
        }

        public Builder setPollingIntervalSeconds(int pollingIntervalSeconds) {
            this.pollingIntervalSeconds = pollingIntervalSeconds;
            return this;
        }

        public Builder setCurrentUpdateIntervalSeconds(int currentUpdateIntervalSeconds) {
            this.currentUpdateIntervalSeconds = currentUpdateIntervalSeconds;
            return this;
        }

        public Builder setPhaseSwitchIntervalSeconds(int phaseSwitchIntervalSeconds) {
            this.phaseSwitchIntervalSeconds = phaseSwitchIntervalSeconds;
            return this;
        }

        public Builder setPhaseSwitchEnabled(boolean phaseSwitchEnabled) {
            this.phaseSwitchEnabled = phaseSwitchEnabled;
            return this;
        }

        public Builder setPhaseSwitchTimeoutSeconds(int phaseSwitchTimeoutSeconds) {
            this.phaseSwitchTimeoutSeconds = phaseSwitchTimeoutSeconds;
            return this;
        }

        public Builder setPhaseSwitchAbortTimeoutSeconds(int phaseSwitchAbortTimeoutSeconds) {
            this.phaseSwitchAbortTimeoutSeconds = phaseSwitchAbortTimeoutSeconds;
            return this;
        }

        public Builder setHttpTimeoutSeconds(int httpTimeoutSeconds) {
            this.httpTimeoutSeconds = httpTimeoutSeconds;
            return this;
        }

        public Builder setMaxCurrent(int maxCurrent) {
            this.maxCurrent = maxCurrent;
            return this;
        }

        public Builder setTakeoverStateDirectory(String directory) {
            this.takeoverStateDirectory = directory;
            return this;
        }

        public Builder setEnableServiceBus(boolean enableServiceBus) {
            this.enableServiceBus = enableServiceBus;
            return this;
        }

        public Builder setServiceBusHost(String serviceBusHost) {
            this.serviceBusHost = serviceBusHost;
            return this;
        }

        public Builder setServiceBusTopic(String serviceBusTopic) {
            this.serviceBusTopic = serviceBusTopic;
            return this;
        }

        public Builder setServiceBusSubscription(String serviceBusSubscription) {
            this.serviceBusSubscription = serviceBusSubscription;
            return this;
        }

        public Builder setServiceBusUsername(String serviceBusUsername) {
            this.serviceBusUsername = serviceBusUsername;
            return this;
        }

        public Builder setServiceBusPassword(String serviceBusPassword) {
            this.serviceBusPassword = serviceBusPassword;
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
    public boolean startWithExternalControl() {
        return this.builder.startWithExternalControl;
    }

    @Override
    public boolean resumeExternalStop() {
        return this.builder.resumeExternalStop;
    }

    @Override
    public String username() {
        return this.builder.username;
    }

    @Override
    public String password() {
        return this.builder.password;
    }

    @Override
    public String chargerId() {
        return this.builder.chargerId;
    }

    @Override
    public String installationId() {
        return this.builder.installationId;
    }

    @Override
    public boolean enableServiceBus() {
        return this.builder.enableServiceBus;
    }

    @Override
    public String serviceBusHost() {
        return this.builder.serviceBusHost;
    }

    @Override
    public String serviceBusTopic() {
        return this.builder.serviceBusTopic;
    }

    @Override
    public String serviceBusSubscription() {
        return this.builder.serviceBusSubscription;
    }

    @Override
    public String serviceBusUsername() {
        return this.builder.serviceBusUsername;
    }

    @Override
    public String serviceBusPassword() {
        return this.builder.serviceBusPassword;
    }

    @Override
    public int pollingIntervalSeconds() {
        return this.builder.pollingIntervalSeconds;
    }

    @Override
    public int currentUpdateIntervalSeconds() {
        return this.builder.currentUpdateIntervalSeconds;
    }

    @Override
    public int phaseSwitchIntervalSeconds() {
        return this.builder.phaseSwitchIntervalSeconds;
    }

    @Override
    public boolean phaseSwitchEnabled() {
        return this.builder.phaseSwitchEnabled;
    }

    @Override
    public int phaseSwitchTimeoutSeconds() {
        return this.builder.phaseSwitchTimeoutSeconds;
    }

    @Override
    public int phaseSwitchAbortTimeoutSeconds() {
        return this.builder.phaseSwitchAbortTimeoutSeconds;
    }

    @Override
    public int httpTimeoutSeconds() {
        return this.builder.httpTimeoutSeconds;
    }

    @Override
    public int maxCurrent() {
        return this.builder.maxCurrent;
    }

    @Override
    public String takeoverStateDirectory() {
        return this.builder.takeoverStateDirectory;
    }
}
