package io.openems.edge.controller.evse.cluster;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "EVSE Controller Cluster of Charge-Points", //
		description = "Controls multiple EVSE Charge-Point-Controllers")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Unique ID of this Component")
	String id() default "ctrlEvseCluster0";

	@AttributeDefinition(name = "Alias", description = "Human-readable name of this Component; defaults to Component-ID")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Is this Component enabled?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Distribution Strategy", description = "How should power be distributed in Surplus-Mode?")
	DistributionStrategy distributionStrategy() default DistributionStrategy.EQUAL_POWER;

	@AttributeDefinition(name = "Charge-Point-Controller-IDs", description = "IDs of EVSE Charge-Point-Controllers", required = true)
	String[] ctrl_ids() default { "ctrlEvseSingle0" };

	@AttributeDefinition(name = "Log-Verbosity", description = "The log verbosity.")
	LogVerbosity logVerbosity() default LogVerbosity.NONE;

	@AttributeDefinition(
            name = "Use Time-of-Use EV charging budget",
            description = "Respect the scheduled ESS charging strategy "
                    + "when distributing PV surplus to EVs")
    boolean useTouBudget() default false;

    @AttributeDefinition(
            name = "Time-of-Use Controller-ID",
            description = "ID of the Time-of-Use Tariff Controller")
    String touController_id() default "ctrlEssTimeOfUseTariff0";

    @AttributeDefinition(
            name = "ESS-ID",
            description = "ID of the battery storage system")
    String ess_id() default "batteryInverter0";

    @AttributeDefinition(
            name = "Battery priority SoC [%]",
            description = "At or above this SoC, all available PV surplus "
                    + "may be allocated to EV charging",
            min = "0", max = "100")
    int batteryPrioritySoc() default 95;

	String webconsole_configurationFactory_nameHint() default "Controller EVSE: Cluster of Charge-Points [{id}]";
}
