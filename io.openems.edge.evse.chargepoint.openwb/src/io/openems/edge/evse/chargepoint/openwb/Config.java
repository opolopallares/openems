package io.openems.edge.evse.chargepoint.openwb;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

import io.openems.edge.common.type.Phase.SingleOrThreePhase;
import io.openems.edge.meter.api.PhaseRotation;

@ObjectClassDefinition(//
		name = "EVSE Charge-Point openWB", //
		description = "openWB Software 2.x charge point via Modbus TCP Secondary mode")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Unique ID of this Component")
	String id() default "evseChargePoint0";

	@AttributeDefinition(name = "Alias", description = "Human-readable name of this Component")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Is this Component enabled?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Read only", description = "Disable all Modbus writes")
	boolean readOnly() default false;

	@AttributeDefinition(//
			name = "Enable Modbus heartbeat", //
			description = "Enables the openWB watchdog. Charging stops after 60 seconds without successful Modbus communication.")
	boolean enableHeartbeat() default true;

	@AttributeDefinition(//
			name = "Supports phase switching", //
			description = "Enable only for openWB hardware with one-/three-phase switching.")
	boolean supportsPhaseSwitching() default true;

	@AttributeDefinition(name = "Hardware wiring")
	SingleOrThreePhase wiring() default SingleOrThreePhase.THREE_PHASE;

	@AttributeDefinition(name = "Minimum charging current [mA]")
	int minimumCurrent() default 6000;

	@AttributeDefinition(name = "Maximum charging current [mA]")
	int maximumCurrent() default 32000;

	@AttributeDefinition(name = "Phase Rotation")
	PhaseRotation phaseRotation() default PhaseRotation.L1_L2_L3;

	@AttributeDefinition(name = "Modbus-ID", description = "ID of Modbus bridge")
	String modbus_id() default "modbus0";

	@AttributeDefinition(name = "Modbus Unit-ID", description = "The Unit-ID of the Modbus device")
	int modbusUnitId() default 1;

	String webconsole_configurationFactory_nameHint() default "EVSE Charge-Point openWB [{id}]";
}
