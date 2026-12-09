package io.openems.edge.controller.evse.handover;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
@ObjectClassDefinition(name="Controller EVSE Handover")
@interface Config {
 String id() default "ctrlEvseHandover0";
 String alias() default "EVSE Handover";
 boolean enabled() default false;
 String zaptec_id() default "evseChargePointZaptec0";
 String tibber_id() default "tibberSmartCharging0";
    String stateDirectory() default "./state/evse-handover";
 String evse_id() default "ctrlEvseSingle0";
 String cluster_id() default "ctrlEvseCluster0";
 int scheduleLeadSeconds() default 120;
 String ess_id() default "batteryInverter0";
 OwnershipMode mode() default OwnershipMode.TIBBER;
 int takeoverPower() default 1500;
 int takeoverSeconds() default 180;
 int releasePower() default 1000;
 int releaseSeconds() default 600;
 int minimumOwnershipSeconds() default 900;
 int timeoutSeconds() default 120;
    int restFailureTimeoutSeconds() default 120;
    int restRecoverySeconds() default 300;
 int batteryReleaseSeconds() default 120;
 int chargingThreshold() default 100;
 String webconsole_configurationFactory_nameHint() default "EVSE Handover [{id}]";
}
