package io.openems.edge.tibber.smartcharging;
import org.osgi.service.metatype.annotations.*;
@ObjectClassDefinition(name = "Tibber Smart Charging", description = "Tibber app API vehicle control")
public @interface Config {
    String id() default "tibberSmartCharging0";
    String alias() default "Tibber Smart Charging";
    boolean enabled() default true;
    boolean readOnly() default true;
    String email() default "";
    @AttributeDefinition(type = AttributeType.PASSWORD)
    String password() default "";
    String homeId() default "";
    String vehicleId() default "";
    int pollingIntervalSeconds() default 60;
    int httpTimeoutSeconds() default 15;
}
