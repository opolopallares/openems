package io.openems.edge.batteryinverter.sofar.hyd;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "Battery-Inverter Sofar HYD", //
		description = "Sofar HYD 3PH Hybrid-Wechselrichter (G3). Monitoring und optionale Steuerung ueber Passive Mode.")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Eindeutige ID dieser Komponente")
	String id() default "batteryInverter0";

	@AttributeDefinition(name = "Alias", description = "Anzeigename")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Komponente aktiviert?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Read-Only mode?", description = ""
			+ "TRUE  = reines Monitoring, es werden KEINE Schreibbefehle gesendet. "
			+ "FALSE = Passive Mode wird aktiviert und applyPower() steuert die Batterie. "
			+ "WICHTIG: Vor dem Umschalten auf FALSE muessen alle anderen schreibenden "
			+ "Modbus-Master (evcc, Home Assistant, EOS Connect) deaktiviert sein!")
	boolean readOnly() default true;

	@AttributeDefinition(name = "Modbus-ID", description = "ID der Modbus-Bridge")
	String modbus_id() default "modbus0";

	@AttributeDefinition(name = "Modbus Unit-ID", description = "Slave-Adresse des Wechselrichters (Sofar-Default: 1)")
	int modbusUnitId() default 1;

	@AttributeDefinition(name = "Kapazitaet [Wh]", description = "Nutzbare Batteriekapazitaet in Wh (z.B. 15000 fuer 15 kWh)")
	int capacity() default 15000;

	@AttributeDefinition(name = "Max Apparent Power [VA]", description = "Maximale Scheinleistung des Wechselrichters (HYD 10KTL-3PH: 10000)")
	int maxApparentPower() default 10000;

	@AttributeDefinition(name = "Max Battery Charge/Discharge Power [W]", description = ""
			+ "Maximale Lade-/Entladeleistung der Batterie selbst (DC-seitig). "
			+ "Kann kleiner sein als Max Apparent Power (AC-seitige Wechselrichter-Nennleistung), "
			+ "z.B. wenn die Batterie selbst leistungsbegrenzt ist.")
	int maxBatteryPower() default 5000;

	String webconsole_configurationFactory_nameHint() default "Battery-Inverter Sofar HYD [{id}]";
}
