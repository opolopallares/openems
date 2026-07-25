package io.openems.edge.evcs.evcc;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(//
		name = "EVCS EVCC Bridge (read-only)", //
		description = "Liest den Ladepunkt-Status von evcc (GET /api/state) aus und "
				+ "meldet ihn als EVCS-Komponente (Status, Ladeleistung, Session-Energie). "
				+ "REIN LESEND - die eigentliche Ladesteuerung bleibt bei evcc. Zweck: "
				+ "korrekte Einordnung des EV-Verbrauchs in _sum (managed statt unmanaged) "
				+ "fuer bessere Predictor-Prognosen und ein eigenes Dashboard-Widget.")
@interface Config {

	@AttributeDefinition(name = "Component-ID", description = "Eindeutige ID dieser Komponente")
	String id() default "evcs0";

	@AttributeDefinition(name = "Alias", description = "Anzeigename")
	String alias() default "EV3 Ladepunkt";

	@AttributeDefinition(name = "Is enabled?", description = "Komponente aktiviert?")
	boolean enabled() default true;

	@AttributeDefinition(name = "evcc Host", description = "z.B. 192.168.2.5:7070 (ohne http://)")
	String evccHost() default "192.168.2.5:7070";

	@AttributeDefinition(name = "Loadpoint-Index", description = ""
			+ "Index in evccs loadpoints-Array, beginnend bei 0. Bei nur einem "
			+ "Ladepunkt (dein Fall) bleibt das auf 0.")
	int loadpointIndex() default 0;

	@AttributeDefinition(name = "Abfrageintervall [s]", description = "Wie oft evcc abgefragt wird.")
	int pollIntervalSeconds() default 10;

	String webconsole_configurationFactory_nameHint() default "EVCS EVCC Bridge [{id}]";
}
