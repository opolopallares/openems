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

	String webconsole_configurationFactory_nameHint() default "Controller EVCC Battery Bridge [{id}]";
}
