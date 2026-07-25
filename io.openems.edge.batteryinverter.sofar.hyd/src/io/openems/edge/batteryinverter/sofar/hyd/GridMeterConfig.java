package io.openems.edge.batteryinverter.sofar.hyd;

import io.openems.common.types.MeterType;
import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "Meter Sofar HYD Grid", //
		description = "Netz-Zaehler auf Basis des PCC-Registers (0x0488) des Sofar HYD.")
@interface GridMeterConfig {

	@AttributeDefinition(name = "Component-ID", description = "Eindeutige ID dieser Komponente")
	String id() default "meter0";

	@AttributeDefinition(name = "Alias", description = "Anzeigename")
	String alias() default "Netz";

	@AttributeDefinition(name = "Is enabled?", description = "Komponente aktiviert?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Modbus-ID", description = "ID der Modbus-Bridge (dieselbe wie beim Wechselrichter)")
	String modbus_id() default "modbus0";

	@AttributeDefinition(name = "Modbus Unit-ID", description = "Slave-Adresse des Wechselrichters")
	int modbusUnitId() default 1;

	@AttributeDefinition(name = "Vorzeichen invertieren?", description = ""
			+ "Sofar zaehlt am PCC die Einspeisung positiv, OpenEMS erwartet beim "
			+ "Grid-Meter den Netzbezug positiv. Daher normalerweise TRUE. "
			+ "Falls Netzbezug und Einspeisung im Dashboard vertauscht erscheinen: umstellen.")
	boolean invert() default true;

	@AttributeDefinition(name = "Meter-Type", description = "Art des Zaehlers")
	MeterType type() default MeterType.GRID;

	String webconsole_configurationFactory_nameHint() default "Meter Sofar HYD Grid [{id}]";
}
