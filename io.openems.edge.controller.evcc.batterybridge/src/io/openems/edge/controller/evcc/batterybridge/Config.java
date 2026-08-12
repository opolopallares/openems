package io.openems.edge.controller.evcc.batterybridge;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "Controller EVCC Battery Bridge", //
		description = "Liest periodisch die Batterie-Empfehlung ('suggestion') von evcc "
				+ "(GET /api/state) aus und setzt daraus AllowedChargePower/"
				+ "AllowedDischargePower am angegebenen Ess. Ersetzt evccs eigenen, "
				+ "unzuverlaessigen 'battery mode' REST-Schreibzugriff durch einen "
				+ "reinen Lesezugriff plus lokale Umsetzung in OpenEMS.")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Eindeutige ID dieser Komponente")
	String id() default "ctrlEvccBatteryBridge0";

	@AttributeDefinition(name = "Alias", description = "Anzeigename")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled?", description = "Komponente aktiviert?")
	boolean enabled() default true;

	@AttributeDefinition(name = "Ess-ID", description = "ID der zu steuernden Ess-Komponente")
	String ess_id() default "batteryInverter0";

	@AttributeDefinition(name = "evcc Host", description = "z.B. 192.168.2.5:7070 (ohne http://)")
	String evccHost() default "192.168.2.5:7070";

	@AttributeDefinition(name = "Abfrageintervall [s]", description = ""
			+ "Wie oft evcc abgefragt wird. Nicht zu klein waehlen, um evcc "
			+ "nicht unnoetig zu belasten - 10s ist ein guter Kompromiss.")
	int pollIntervalSeconds() default 10;

	@AttributeDefinition(name = "Max Charge/Discharge Power [W]", description = ""
			+ "Obergrenze, die verwendet wird, wenn evcc KEINE aktive Einschraenkung "
			+ "vorschlaegt (normaler Betrieb). Sollte der maximalen Batterieleistung "
			+ "entsprechen.")
	int defaultMaxPower() default 10000;


	@AttributeDefinition(name = "Battery Priority SoC [%]", description = ""
			+ "Bis zu diesem SoC wird im BALANCING die maximale Batterieladeleistung "
			+ "gegenueber evcc reserviert. Bei Erreichen der Schwelle wird residualPower "
			+ "auf 0 W gesetzt. Typisch: Sommer 80 %, Winter 100 %.")
	int batteryPrioritySoc() default 80;

	@AttributeDefinition(name = "Battery Priority Resume SoC [%]", description = ""
			+ "Hysterese: Unterhalb dieses SoC wird die Batterieprioritaet nach Erreichen "
			+ "der Battery Priority SoC wieder aktiviert. Muss kleiner als Battery Priority SoC sein.")
	int batteryPriorityResumeSoc() default 78;


	@AttributeDefinition(name = "Limit Charge Headroom [W]", description = ""
			+ "Zusätzliche Reserve auf LimitChargePower, um ein Pendeln zwischen "
			+ "LIMIT_CHARGE und BALANCING an der Umschaltkante zu vermeiden.")
	int limitChargeHeadroom() default 100;

	@AttributeDefinition(name = "Priority SoC (Delay/Limit Charge) [%]")
	int touPrioritySoc() default 20;

	@AttributeDefinition(name = "Buffer SoC (Delay/Limit Charge) [%]", description = "Muss groesser als Priority SoC sein.")
	int touBufferSoc() default 30;

	@AttributeDefinition(name = "Priority SoC (Normalbetrieb) [%]")
	int normalPrioritySoc() default 85;

	@AttributeDefinition(name = "Buffer SoC (Normalbetrieb) [%]", description = "Muss groesser als Priority SoC sein.")
	int normalBufferSoc() default 95;

	String webconsole_configurationFactory_nameHint() default "Controller EVCC Battery Bridge [{id}]";
}
