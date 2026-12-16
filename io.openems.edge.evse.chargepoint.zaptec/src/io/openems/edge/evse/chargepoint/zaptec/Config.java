
package io.openems.edge.evse.chargepoint.zaptec;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;


@ObjectClassDefinition(
    name = "EVSE ChargePoint Zaptec",
    description = "Zaptec Cloud API ChargePoint for OpenEMS"
)
public @interface Config {

    @AttributeDefinition(name = "Component-ID")
    String id() default "evseChargePointZaptec0";

    @AttributeDefinition(name = "Alias")
    String alias() default "Zaptec Go 2";

    @AttributeDefinition(name = "Enabled")
    boolean enabled() default true;

    @AttributeDefinition(name = "Read-only")
    boolean readOnly() default true;

    @AttributeDefinition(name = "Start with external control", description = "Block local writes on activation until explicitly released")
    boolean startWithExternalControl() default false;

    @AttributeDefinition(name = "Resume external charging stop", description = "Allow OpenEMS to resume a stopped charger when requesting positive current")
    boolean resumeExternalStop() default false;

    @AttributeDefinition(name = "Zaptec username")
    String username() default "";

    @AttributeDefinition(name = "Zaptec password", type = org.osgi.service.metatype.annotations.AttributeType.PASSWORD)
    String password() default "";

    @AttributeDefinition(name = "Charger ID")
    String chargerId() default "";

    @AttributeDefinition(name = "Installation ID")
    String installationId() default "";

    @AttributeDefinition(
        name = "Enable Service Bus",
        description = "Receive Zaptec observations via AMQP"
    )
    boolean enableServiceBus() default false;

    @AttributeDefinition(name = "Service Bus host")
    String serviceBusHost() default "";

    @AttributeDefinition(name = "Service Bus topic")
    String serviceBusTopic() default "";

    @AttributeDefinition(name = "Service Bus subscription")
    String serviceBusSubscription() default "default";

    @AttributeDefinition(name = "Service Bus username")
    String serviceBusUsername() default "";

    @AttributeDefinition(
        name = "Service Bus password",
        type = org.osgi.service.metatype.annotations.AttributeType.PASSWORD
    )
    String serviceBusPassword() default "";

    @AttributeDefinition(name = "Polling interval [s]")
    int pollingIntervalSeconds() default 10;

    @AttributeDefinition(name = "Minimum current update interval [s]", description = "Minimum interval between installation-wide charging current adjustments")
    int currentUpdateIntervalSeconds() default 120;

    @AttributeDefinition(name = "Minimum phase switch interval [s]")
    int phaseSwitchIntervalSeconds() default 300;

    @AttributeDefinition(name = "Enable installation-wide phase switching")
    boolean phaseSwitchEnabled() default false;

    @AttributeDefinition(name = "Phase switch confirmation timeout [s]")
    int phaseSwitchTimeoutSeconds() default 240;

    @AttributeDefinition(
        name = "Phase switch abort timeout [s]",
        description = "Abort charging if phase switching remains unconfirmed"
    )
    int phaseSwitchAbortTimeoutSeconds() default 600;

    @AttributeDefinition(name = "HTTP timeout [s]")
    int httpTimeoutSeconds() default 15;

    @AttributeDefinition(name = "Maximum charging current [A]")
    int maxCurrent() default 16;

    @AttributeDefinition(
        name = "Takeover state directory",
        description = "Persistent storage for charger current limit recovery"
    )
    String takeoverStateDirectory() default "/var/lib/openems/zaptec-takeover";
}
