package io.openems.edge.batteryinverter.sofar.hyd;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import io.openems.common.types.MeterType;

@ObjectClassDefinition(//
		name = "Meter Sofar HYD PV", //
		description = "PV-Erzeugungszaehler auf Basis der PV-Gesamtleistung (0x05C4) des Sofar HYD.")
@interface PvMeterConfig {

	@AttributeDefinition(name = "Component-ID", description = "Eindeutige ID dieser Komponente")
	String id() default "meter1";

	@AttributeDefinition(name = "Alias", description = "Anzeigename")
	String alias() default "PV";

	@AttributeDefinition(name = "Is enabled?", description = "Komponente aktiviert?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Modbus-ID", description = "ID der Modbus-Bridge (dieselbe wie beim Wechselrichter)")
	String modbus_id() default "modbus0";

	@AttributeDefinition(name = "Modbus Unit-ID", description = "Slave-Adresse des Wechselrichters")
	int modbusUnitId() default 1;

	@AttributeDefinition(name = "Meter-Type", description = "Art des Zaehlers")
	MeterType type() default MeterType.PRODUCTION;

	String webconsole_configurationFactory_nameHint() default "Meter Sofar HYD PV [{id}]";
}
