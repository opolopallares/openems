package io.openems.edge.controller.evcc.batterybridge;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.common.exceptions.OpenemsError.OpenemsNamedException;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.type.Phase.SingleOrAllPhase;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.controller.ess.timeofusetariff.StateMachine;
import io.openems.edge.controller.ess.timeofusetariff.TimeOfUseTariffController;
import io.openems.edge.ess.api.ManagedSymmetricEss;
import io.openems.edge.ess.power.api.Pwr;
import io.openems.edge.ess.power.api.Relationship;

/**
 * Bruecke zwischen evcc und OpenEMS fuer die Batteriesteuerung.
 *
 * HINTERGRUND: evccs eigener REST-Schreibzugriff auf
 * batteryInverter0/SetActivePowerLessOrEquals ist bei evcc 0.312.x
 * unzuverlaessig (Connection Reset/EOF/Timeout, dokumentiert in den
 * Journalctl-Logs vom 2026-07-25). evcc BERECHNET seine Batterie-Empfehlung
 * aber korrekt (sichtbar unter battery.devices[].suggestion in
 * GET /api/state) - sie kommt nur nicht zuverlaessig bei OpenEMS an, weil
 * evccs POST-Client dabei scheitert.
 *
 * LOESUNG: OpenEMS fragt evcc stattdessen NUR LESEND ab (GET, der stabile
 * Pfad - siehe erfolgreiche curl-Tests) und setzt die Empfehlung selbst am
 * eigenen Ess um. Kein Schreibzugriff auf evcc noetig, kein fehleranfaelliger
 * evcc-eigener Watchdog-POST mehr im Spiel.
 *
 * ERWARTETES JSON (GET http://{evccHost}/api/state), relevanter Ausschnitt:
 * {
 * "battery": {
 * "devices": [
 * {
 * "controllable": true,
 * "suggestion": { "action": "normal"|"charge"|"hold", "charge": <W>,
 * "discharge": <W>, "actionable": bool }
 * }
 * ]
 * }
 * }
 *
 * UMSETZUNG (Stand nach Praxistest 2026-07-25):
 * Urspruenglich wurde nur das "action"-Label ausgewertet (normal/charge/
 * hold). Das war zu grob: Im echten Betrieb meldete evcc "action":"normal"
 * gleichzeitig mit "discharge":0 - die Batterie sollte laut evcc also NICHT
 * entladen, obwohl das Label "normal" war. evccs eigentliche Handlungs-
 * anweisung steckt in den ZAHLENWERTEN "charge"/"discharge", nicht im Label.
 *
 * Die numerischen Werte werden DIREKT als Grenzen verwendet:
 * max. Ladeleistung = charge (W), max. Entladeleistung = discharge (W).
 *
 * WICHTIG - Constraints statt Channel-Ueberschreiben:
 * Zunaechst wurden ALLOWED_CHARGE_POWER/ALLOWED_DISCHARGE_POWER direkt per
 * setNextValue() gesetzt. Das kollidierte mit ctrlGridOptimizedCharge0, der
 * dieselben Channels ebenfalls beschreibt (z.B. um ineffizientes
 * Kleinleistungs-Laden zu vermeiden, siehe DelayChargeMaximumChargeLimit).
 * Wer zuletzt im Scheduler laeuft, hat gewonnen - je nach Reihenfolge wurde
 * entweder unsere Sperre oder GridOptimizedCharges Drosselung ignoriert.
 *
 * Stattdessen meldet dieser Controller seine Grenze ueber
 * addPowerConstraintAndValidate() beim Power-Solver an - demselben
 * Mechanismus, den auch GridOptimizedCharge intern nutzt. Der Solver
 * kombiniert ALLE aktiven Constraints automatisch zum jeweils STRENGSTEN
 * gemeinsamen Wert, unabhaengig von der Scheduler-Reihenfolge. Damit gilt
 * immer: min(evcc-Grenze, GridOptimizedCharge-Grenze, ...) - so wie es fuer
 * eine "erlaubte Leistung" korrekt ist.
 *
 * Fehlt "charge"/"discharge" im JSON (z.B. kein Batteriegeraet), wird
 * defaultMaxPower als Fallback in beide Richtungen verwendet (volle
 * Freigabe, keine zusaetzliche Einschraenkung durch diesen Controller).
 *
 * VERFEINERUNG (2026-07-27): Statt "irgendein Loadpoint laedt" als Trigger
 * zu nehmen, bilden wir jetzt evccs eigenes natives Feature
 * "batteryDischargeControl" nach (siehe GitHub-Issue #10379): Sperren nur
 * bei Schnellladen (mode=="now") ODER aktivem Zielzeit-Plan
 * (planActive==true) - NICHT bei normalem PV-/MinPV-Laden, wo die
 * Hausbatterie weiterhin normal mitregeln soll. Zusaetzlich wird das
 * globale Flag "batteryDischargeControl" respektiert: steht es im
 * evcc-Frontend auf "aus", greift diese Bruecke gar nicht erst ein - der
 * Nutzer behaelt so echte Kontrolle ueber den Frontend-Schalter, auch wenn
 * evccs eigener (fehleranfaelliger) Schreibmechanismus dabei ungenutzt
 * bleibt.
 *
 * Bei Fehlern (evcc nicht erreichbar, JSON kaputt): NICHTS aendern, den
 * zuletzt bekannten Zustand beibehalten, statt versehentlich freizugeben
 * oder zu sperren. Ein Fehlerzaehler wird geloggt.
 */
@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Controller.Evcc.BatteryBridge", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
public class ControllerEvccBatteryBridgeImpl extends AbstractOpenemsComponent
		implements Controller, OpenemsComponent {

	private Config config;
	private final Logger log = LoggerFactory.getLogger(ControllerEvccBatteryBridgeImpl.class);
	private final HttpClient httpClient = HttpClient.newBuilder() //
			.connectTimeout(Duration.ofSeconds(5)) //
			.build();

	/** Zeitpunkt (System.currentTimeMillis) des letzten evcc-Polls. */
	private long lastPollMillis = 0;

	/** Zaehler aufeinanderfolgender Fehler, nur fuer Log-Drosselung. */
	private int consecutiveErrors = 0;

	@Reference
	private ComponentManager componentManager;

	@Reference
	private TimeOfUseTariffController touController;

	private Integer lastPrioritySoc;
	private Integer lastBufferSoc;

	private Integer lastResidualPower;
	private boolean batteryPriorityActive = true;

	public ControllerEvccBatteryBridgeImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				Controller.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		this.config = config;
		super.activate(context, config.id(), config.alias(), config.enabled());
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public void run() throws OpenemsNamedException {
		if (!this.isEnabled()) {
			return;
		}

		this.updateEvccSocStrategy();
		this.updateEvccResidualPower();


		long now = System.currentTimeMillis();
		if (now - this.lastPollMillis < this.config.pollIntervalSeconds() * 1000L) {
			// Noch nicht Zeit fuer den naechsten Poll - Constraint aus dem
			// vorigen Poll bleibt ueber Power-Solver-Constraints NICHT
			// automatisch erhalten (die werden pro Cycle neu aufgebaut!),
			// daher muessen wir JEDEN Cycle die zuletzt bekannte Entscheidung
			// erneut anwenden, auch ohne evcc neu abzufragen.
			this.applyLastKnownDecision();
			return;
		}
		this.lastPollMillis = now;

		try {
			var suggestion = this.fetchBatterySuggestion();
			this.applyDecision(suggestion);
			this.consecutiveErrors = 0;
		} catch (Exception e) {
			this.consecutiveErrors++;
			// Bei Fehlern NICHT freigeben/sperren - letzten bekannten Zustand
			// beibehalten. Nur alle 6 Fehler (~1 Minute bei 10s-Intervall)
			// loggen, um das Log nicht zuzuspammen.
			if (this.consecutiveErrors % 6 == 1) {
				this.logWarn(this.log, "evcc-Abfrage fehlgeschlagen (" + this.consecutiveErrors
						+ "x in Folge): " + e.getMessage() + " - behalte letzten Zustand bei.");
			}
			this.applyLastKnownDecision();
		}
	}

	private void updateEvccSocStrategy() {
		StateMachine state = this.touController.getScheduledState();
		if (state == null) return;
		final int prioritySoc;
		final int bufferSoc;
		switch (state) {
		case DELAY_CHARGE, LIMIT_CHARGE -> {
			prioritySoc = this.config.touPrioritySoc();
			bufferSoc = this.config.touBufferSoc();
		}
		default -> {
			prioritySoc = this.config.normalPrioritySoc();
			bufferSoc = this.config.normalBufferSoc();
		}
		}
		if (prioritySoc < 0 || prioritySoc > 100 || bufferSoc < 0 || bufferSoc > 100 || bufferSoc <= prioritySoc) {
			this.logWarn(this.log, "Ungueltige evcc SoC-Konfiguration: prioritySoc=" + prioritySoc + ", bufferSoc=" + bufferSoc);
			return;
		}
		if (Integer.valueOf(prioritySoc).equals(this.lastPrioritySoc) && Integer.valueOf(bufferSoc).equals(this.lastBufferSoc)) return;
		try {
			boolean increasing = this.lastPrioritySoc == null || prioritySoc > this.lastPrioritySoc;
			if (increasing) {
				this.postEvccSoc("buffersoc", bufferSoc);
				this.postEvccSoc("prioritysoc", prioritySoc);
			} else {
				this.postEvccSoc("prioritysoc", prioritySoc);
				this.postEvccSoc("buffersoc", bufferSoc);
			}
			this.lastPrioritySoc = prioritySoc;
			this.lastBufferSoc = bufferSoc;
			this.logInfo(this.log, "ToU state=" + state + " -> evcc prioritySoc=" + prioritySoc + ", bufferSoc=" + bufferSoc);
		} catch (Exception e) {
			this.logWarn(this.log, "evcc SoC-Strategie konnte nicht gesetzt werden: " + e.getMessage());
		}
	}


	private void updateEvccResidualPower() {
		StateMachine state = this.touController.getScheduledState();
		if (state == null) {
			return;
		}

		try {
			ManagedSymmetricEss ess = this.componentManager.getComponent(this.config.ess_id());
			Integer soc = ess.getSoc().get();
			if (soc == null) {
				return;
			}

			int stopSoc = this.config.batteryPrioritySoc();
			int resumeSoc = this.config.batteryPriorityResumeSoc();
			if (stopSoc < 0 || stopSoc > 100 || resumeSoc < 0 || resumeSoc > 100 || resumeSoc >= stopSoc) {
				this.logWarn(this.log, "Ungueltige Battery-Priority-SoC-Konfiguration: stop="
						+ stopSoc + ", resume=" + resumeSoc);
				return;
			}

			// Hysterese nur fuer die normale BALANCING-Batterieprioritaet.
			if (this.batteryPriorityActive) {
				if (soc >= stopSoc) {
					this.batteryPriorityActive = false;
				}
			} else if (soc <= resumeSoc) {
				this.batteryPriorityActive = true;
			}

			final int residualPower;
			switch (state) {
			case DELAY_CHARGE:
				// OpenEMS will die Hausbatterie bewusst nicht aus PV laden.
				residualPower = 0;
				break;

			case LIMIT_CHARGE:
				// OpenEMS' berechnete Ladegrenze plus kleine Reserve, damit der
				// Regler nicht auf der Umschaltkante LIMIT_CHARGE/BALANCING pendelt.
				Integer limit = this.touController.getLimitChargePower().get();
				if (limit == null) {
					// Keinen alten LIMIT_CHARGE-Wert weiterverwenden, wenn OpenEMS
					// aktuell keinen berechnen kann.
					residualPower = 0;
				} else {
					int headroom = Math.max(0, this.config.limitChargeHeadroom());
					residualPower = Math.max(0,
							Math.min(limit + headroom, this.config.defaultMaxPower()));
				}
				break;

			case BALANCING:
				// Unterhalb der konfigurierten SoC-Grenze soll OpenEMS die Batterie
				// mit voller erlaubter Leistung laden duerfen. Oberhalb der Grenze
				// darf evcc den gesamten PV-Ueberschuss verwenden.
				residualPower = this.batteryPriorityActive ? this.config.defaultMaxPower() : 0;
				break;

			default:
				// Fuer CHARGE_GRID, DISCHARGE_* usw. keine PV-Leistung kuenstlich
				// fuer die Batterie reservieren.
				residualPower = 0;
				break;
			}

			if (Integer.valueOf(residualPower).equals(this.lastResidualPower)) {
				return;
			}

			this.postEvccResidualPower(residualPower);
			this.lastResidualPower = residualPower;
			this.logInfo(this.log, "ToU scheduled=" + state + ", SoC=" + soc
					+ " %, batteryPriority=" + this.batteryPriorityActive
					+ " -> evcc residualPower=" + residualPower + " W");

		} catch (Exception e) {
			this.logWarn(this.log, "evcc residualPower konnte nicht gesetzt werden: " + e.getMessage());
		}
	}

	private void postEvccResidualPower(int value) throws Exception {
		var request = HttpRequest.newBuilder()
				.uri(URI.create("http://" + this.config.evccHost() + "/api/residualpower/" + value))
				.timeout(Duration.ofSeconds(5))
				.POST(HttpRequest.BodyPublishers.noBody())
				.build();
		var response = this.httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new Exception("POST /api/residualpower/" + value + " -> HTTP "
					+ response.statusCode() + ": " + response.body());
		}
	}

	private void postEvccSoc(String endpoint, int value) throws Exception {
		var request = HttpRequest.newBuilder()
				.uri(URI.create("http://" + this.config.evccHost() + "/api/" + endpoint + "/" + value))
				.timeout(Duration.ofSeconds(5))
				.POST(HttpRequest.BodyPublishers.noBody())
				.build();
		var response = this.httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() < 200 || response.statusCode() >= 300)
			throw new Exception("POST /api/" + endpoint + "/" + value + " -> HTTP " + response.statusCode() + ": " + response.body());
	}

	/**
	 * Erlaubte Lade-/Entladeleistung in Watt, jeweils als positive Zahl.
	 * chargeW = maximal erlaubte Ladeleistung, dischargeW = maximal erlaubte
	 * Entladeleistung. Direkte Entsprechung von evccs "charge"/"discharge"
	 * Suggestion-Feldern.
	 */
	private record BatteryLimits(double chargeW, double dischargeW) {
	}

	// Der zuletzt ermittelte Zustand, wird jeden Cycle erneut auf das Ess
	// angewendet (Power-Constraints sind nicht persistent ueber Cycles).
	// Startwert bewusst vorsichtig (0/0), bis der erste erfolgreiche
	// evcc-Poll die echten Grenzen liefert - sicherer als versehentlich
	// mit voller Leistung zu starten, bevor evcc ueberhaupt befragt wurde.
	private BatteryLimits lastDecision = new BatteryLimits(0, 0);

	private void applyLastKnownDecision() throws OpenemsNamedException {
		this.applyDecision(this.lastDecision);
	}

	/**
	 * Fragt evcc ab und liest die Batterie-Suggestion aus - ABER NUR, wenn
	 * tatsaechlich ein Fahrzeug laedt. Wirft eine Exception bei jedem Problem
	 * (Netzwerk, Parsing, kein Batteriegeraet gefunden) - der Aufrufer faengt
	 * das ab und behaelt den letzten Zustand bei.
	 *
	 * WICHTIGER FUND (2026-07-26): evcc hat eine EIGENE, von der Autoladung
	 * unabhaengige Batterie-Planungslogik (sichtbar im "forecast"-Feld von
	 * /api/state, z.B. ein selbst gesetztes 100%-bis-17:00-Ziel). Diese
	 * Suggestion wurde live beobachtet, wie sie discharge:0 lieferte, OBWOHL
	 * kein Fahrzeug verbunden war (connected:false) und keinerlei Ladevorgang
	 * lief. Urspruenglich haben wir chargeW/dischargeW blind aus der
	 * Suggestion uebernommen - das fuehrte dazu, dass die Hausbatterie bei
	 * 2 kW Last und 83% SoC komplett stillstand und stattdessen aus dem Netz
	 * bezogen wurde, weil evccs eigener (von uns nicht gewollter) Batterie-
	 * Optimierer die Entladung sperrte.
	 *
	 * FIX: Wir pruefen zuerst ueber "loadpoints[].charging", ob irgendwo
	 * tatsaechlich geladen wird. Nur dann wird evccs Suggestion angewendet
	 * (Hauptzweck der Bridge: Batterie waehrend aktiver Autoladung nicht
	 * unnoetig entladen lassen -> Rundlaufverluste vermeiden). Laedt kein
	 * Fahrzeug, ignorieren wir evccs Suggestion komplett und geben volle
	 * Freigabe - die Batteriesteuerung bleibt dann allein bei OpenEMS
	 * (TimeOfUseTariff/Balancing), wie urspruenglich beabsichtigt.
	 */
	private BatteryLimits fetchBatterySuggestion() throws Exception {
		var request = HttpRequest.newBuilder() //
				.uri(URI.create("http://" + this.config.evccHost() + "/api/state")) //
				.timeout(Duration.ofSeconds(5)) //
				.GET() //
				.build();

		HttpResponse<String> response = this.httpClient.send(request, HttpResponse.BodyHandlers.ofString());
		if (response.statusCode() != 200) {
			throw new Exception("evcc antwortete mit HTTP " + response.statusCode());
		}

		JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();

		// VERIFY: evcc-Versionen vor v0.207 verpacken die Antwort in ein
		// zusaetzliches "result"-Feld. Beide Formate abfangen.
		if (root.has("result") && root.get("result").isJsonObject()) {
			root = root.getAsJsonObject("result");
		}

		int maxPower = this.config.defaultMaxPower();

		// --- NEU (2026-07-27): Praeziser Trigger statt "laedt irgendwie" --------
		// evcc hat ein eigenes natives Feature ("batteryDischargeControl"), das
		// laut Doku/Issue #10379 genau folgende Logik verfolgt:
		//   fuer jeden Loadpoint: wenn (charging==true) UND
		//   (mode=="now" [Schnellladen] ODER planActive==true [Zielzeit-Planung]),
		//   dann soll die Hausbatterie am Entladen gehindert werden.
		// Wir bilden das hier 1:1 nach, aber ueber GET (stabiler Lesepfad) statt
		// evccs eigenem, fehleranfaelligen POST-Mechanismus. Reines PV-/MinPV-
		// Laden loest die Sperre bewusst NICHT aus - da soll die Hausbatterie
		// weiterhin normal am Ausgleich teilnehmen.
		//
		// Zusaetzlich wird das globale Flag "batteryDischargeControl" aus dem
		// JSON-Root beachtet: steht es auf false, hat der Nutzer die Sperre im
		// evcc-Frontend bewusst deaktiviert - dann greifen wir grundsaetzlich
		// nicht ein, unabhaengig vom Ladezustand.
		boolean dischargeControlEnabled = root.has("batteryDischargeControl")
				&& root.get("batteryDischargeControl").getAsBoolean();

		boolean shouldConsiderLocking = false;
		if (dischargeControlEnabled && root.has("loadpoints") && root.get("loadpoints").isJsonArray()) {
			for (JsonElement lpElement : root.getAsJsonArray("loadpoints")) {
				JsonObject lp = lpElement.getAsJsonObject();
				boolean charging = lp.has("charging") && lp.get("charging").getAsBoolean();
				String mode = lp.has("mode") ? lp.get("mode").getAsString() : "";
				boolean planActive = lp.has("planActive") && lp.get("planActive").getAsBoolean();

				if (charging && ("now".equals(mode) || planActive)) {
					shouldConsiderLocking = true;
					break;
				}
			}
		}

		if (!shouldConsiderLocking) {
			// Kein Schnelllade-/Plan-Vorgang (oder batteryDischargeControl im
			// evcc-Frontend deaktiviert) - volle Freigabe, unabhaengig davon,
			// was evccs eigene "suggestion" gerade sagen wuerde. Siehe
			// Klassenkommentar zum urspruenglich entdeckten Bug (Sperre ohne
			// jeglichen Ladevorgang).
			return new BatteryLimits(maxPower, maxPower);
		}

		// --- Es wird geladen: evccs Suggestion normal auswerten -----------------
		if (!root.has("battery")) {
			throw new Exception("kein 'battery'-Feld in evcc-Antwort (kein Speicher konfiguriert?)");
		}
		JsonObject battery = root.getAsJsonObject("battery");
		if (!battery.has("devices") || !battery.get("devices").isJsonArray()
				|| battery.getAsJsonArray("devices").isEmpty()) {
			throw new Exception("kein Batteriegeraet in evcc-Antwort gefunden");
		}

		// Erstes steuerbares Geraet nehmen (bei dir gibt es nur eines: den Sofar).
		JsonElement firstDevice = battery.getAsJsonArray("devices").get(0);
		JsonObject device = firstDevice.getAsJsonObject();
		if (!device.has("suggestion") || !device.get("suggestion").isJsonObject()) {
			throw new Exception("kein 'suggestion'-Feld am Batteriegeraet");
		}
		JsonObject suggestion = device.getAsJsonObject("suggestion");

		// evcc liefert charge/discharge als positive Watt-Werte. Fehlen sie,
		// als Fallback volle Freigabe (maxPower) statt vorsichtshalber 0 -
		// ein fehlendes Feld soll nicht versehentlich die Batterie lahmlegen.
		double chargeW = suggestion.has("charge") && !suggestion.get("charge").isJsonNull() //
				? suggestion.get("charge").getAsDouble() //
				: maxPower;
		double dischargeW = suggestion.has("discharge") && !suggestion.get("discharge").isJsonNull() //
				? suggestion.get("discharge").getAsDouble() //
				: maxPower;

		// Auf sinnvollen Bereich begrenzen (evcc liefert theoretisch auch mal
		// Werte > maxPower, z.B. wenn evcc eine groessere Batterie vermutet).
		chargeW = Math.max(0, Math.min(chargeW, maxPower));
		dischargeW = Math.max(0, Math.min(dischargeW, maxPower));

		return new BatteryLimits(chargeW, dischargeW);
	}

	/**
	 * Setzt die zuletzt bekannte Grenze als Power-Constraints - wird JEDEN
	 * Cycle aufgerufen (Constraints werden pro Solver-Durchlauf neu
	 * aufgebaut, bleiben also nicht von selbst ueber Cycles erhalten).
	 *
	 * Zwei separate Constraints statt eines gemeinsamen Channel-Writes:
	 * - activePower >= -chargeW   (begrenzt maximale Ladeleistung)
	 * - activePower <= dischargeW (begrenzt maximale Entladeleistung)
	 * Der Power-Solver kombiniert das automatisch mit den Constraints
	 * anderer Controller (z.B. ctrlGridOptimizedCharge0) zum jeweils
	 * strengsten gemeinsamen Wert.
	 */
	private void applyDecision(BatteryLimits limits) throws OpenemsNamedException {
		this.lastDecision = limits;

		ManagedSymmetricEss ess = this.componentManager.getComponent(this.config.ess_id());

		int chargeLimit = (int) Math.round(-limits.chargeW());
		int dischargeLimit = (int) Math.round(limits.dischargeW());

		ess.addPowerConstraintAndValidate("EvccBatteryBridge: max Ladeleistung", //
				SingleOrAllPhase.ALL, Pwr.ACTIVE, Relationship.GREATER_OR_EQUALS, chargeLimit);
		ess.addPowerConstraintAndValidate("EvccBatteryBridge: max Entladeleistung", //
				SingleOrAllPhase.ALL, Pwr.ACTIVE, Relationship.LESS_OR_EQUALS, dischargeLimit);
	}
}
