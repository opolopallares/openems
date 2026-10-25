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
 * Bruecke zwischen evcc und OpenEMS fuer die Hausbatterie-Entladesperre.
 *
 * ZWECK: Waehrend das Auto netzbasiert laedt, soll die Hausbatterie sich
 * NICHT entladen (sonst unsinniger Rundlauf Batterie -> Auto ueber das Netz).
 * Alle Lade-/Entladeentscheidungen (ob und wie viel) trifft OpenEMS selbst
 * (TimeOfUseTariff/Balancing); evcc liefert ausschliesslich das FAKTUM
 * "Auto laedt gerade netzbasiert". Es wird bewusst KEIN Leistungswert aus
 * evccs "suggestion" uebernommen - die Steuerhoheit ueber die Batterie
 * bleibt vollstaendig bei OpenEMS.
 *
 * HINTERGRUND: evccs eigener REST-Schreibzugriff auf die Batteriesteuerung
 * war in aelteren Versionen (0.312.x) unzuverlaessig (Connection Reset/EOF/
 * Timeout). Statt auf evccs POST-Mechanismus zu vertrauen, liest OpenEMS den
 * Zustand per GET /api/state (stabiler Pfad) und setzt die Sperre selbst am
 * eigenen Ess um.
 *
 * TRIGGER (Stand 2026-10-25, evcc 0.317.x):
 * Die Entladung wird gesperrt, wenn ein Loadpoint laedt (charging==true) UND
 * der Strom dabei netzbasiert/preisgetrieben kommt. Erkannt an:
 *   - mode == "now"        : Schnellladen (immer netzbasiert)
 *   - smartCostActive       : preisgetriebenes Netzladen im Smart-Mode bei
 *                             niedrigem Preis. WICHTIG: Das reine Modus-Label
 *                             "smart" allein reicht NICHT als Kriterium -
 *                             erst smartCostActive zeigt, dass evcc in diesem
 *                             Moment tatsaechlich wegen des Preises aus dem
 *                             Netz laedt (vgl. Smart-Mode in evcc 0.315+).
 *   - planActive            : aktive Zielzeit-Planung
 * Reines PV-/MinPV-Ueberschussladen (pvAction aktiv, smartCostActive==false)
 * loest die Sperre bewusst NICHT aus - da soll die Hausbatterie weiterhin
 * normal am Ausgleich teilnehmen.
 *
 * Globaler Frontend-Schalter "batteryDischargeControl" (im evcc-Frontend:
 * "Entladung der Hausbatterie im Schnell-Modus und bei geplantem Laden
 * verhindern"): steht er auf false, greift diese Bruecke gar nicht ein -
 * der Nutzer behaelt die Kontrolle ueber den Frontend-Schalter.
 *
 * UMSETZUNG - Constraints statt Channel-Ueberschreiben:
 * Der Controller meldet seine Grenzen ueber addPowerConstraintAndValidate()
 * beim Power-Solver an - demselben Mechanismus, den auch
 * ctrlGridOptimizedCharge nutzt. Der Solver kombiniert ALLE aktiven
 * Constraints automatisch zum jeweils strengsten gemeinsamen Wert,
 * unabhaengig von der Scheduler-Reihenfolge.
 * Im Sperrfall: activePower <= 0 (keine Entladung), Ladeseite bleibt voll
 * freigegeben (activePower >= -maxPower), damit OpenEMS das Laden steuern
 * kann. Ohne Sperre: beide Richtungen voll frei.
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
	 * Entladeleistung. Im Sperrfall ist dischargeW == 0 (keine Entladung),
	 * chargeW bleibt bei defaultMaxPower (Laden steuert OpenEMS selbst).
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
	 * Fragt evcc ab (GET /api/state) und ermittelt, ob die Hausbatterie-
	 * Entladung gesperrt werden soll. Wirft eine Exception bei jedem Problem
	 * (Netzwerk, Parsing) - der Aufrufer faengt das ab und behaelt den
	 * letzten Zustand bei.
	 *
	 * Es wird KEIN Leistungswert aus evccs "suggestion" uebernommen. evcc
	 * liefert nur das Faktum, ob gerade netzbasiert geladen wird (siehe
	 * Trigger-Logik im Klassenkommentar); alle Leistungsentscheidungen
	 * trifft OpenEMS. Rueckgabe:
	 *   - Sperrfall:    (maxPower, 0)        Laden frei, Entladen gesperrt
	 *   - kein Sperren: (maxPower, maxPower) beide Richtungen frei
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

		// evcc-Versionen vor v0.207 verpacken die Antwort in ein "result"-Feld.
		if (root.has("result") && root.get("result").isJsonObject()) {
			root = root.getAsJsonObject("result");
		}

		int maxPower = this.config.defaultMaxPower();

		// --- Trigger: Soll die Hausbatterie-Entladung gesperrt werden? ----------
		// Wir sperren die Entladung, wenn das Auto laedt UND der Strom dabei
		// netzbasiert/preisgetrieben kommt - NICHT bei reinem PV-Ueberschuss.
		// Signale (alle aus evcc, aber nur als Faktum, keine Leistungswerte):
		//   - mode == "now"        : Schnellladen (immer netzbasiert)
		//   - smartCostActive       : preisgetriebenes Netzladen (Smart-Mode bei
		//                             niedrigem Preis) - deckt den Fall ab, den
		//                             das reine Modus-Label "smart" NICHT zeigt
		//   - planActive            : aktive Zielzeit-Planung
		// Reines PV-/MinPV-Laden (pvAction aktiv, smartCostActive==false) loest
		// die Sperre bewusst NICHT aus - da soll die Hausbatterie mitregeln.
		//
		// Globaler Frontend-Schalter "batteryDischargeControl": steht er auf
		// false, greifen wir grundsaetzlich nicht ein (Nutzer-Override).
		boolean dischargeControlEnabled = root.has("batteryDischargeControl")
				&& root.get("batteryDischargeControl").getAsBoolean();

		boolean shouldLock = false;
		if (dischargeControlEnabled && root.has("loadpoints") && root.get("loadpoints").isJsonArray()) {
			for (JsonElement lpElement : root.getAsJsonArray("loadpoints")) {
				JsonObject lp = lpElement.getAsJsonObject();
				boolean charging = lp.has("charging") && lp.get("charging").getAsBoolean();
				String mode = lp.has("mode") ? lp.get("mode").getAsString() : "";
				boolean planActive = lp.has("planActive") && lp.get("planActive").getAsBoolean();
				boolean smartCostActive = lp.has("smartCostActive")
						&& lp.get("smartCostActive").getAsBoolean();

				if (charging && ("now".equals(mode) || smartCostActive || planActive)) {
					shouldLock = true;
					break;
				}
			}
		}

		// Laden bleibt IMMER voll freigegeben (OpenEMS entscheidet, ob und wie
		// viel geladen wird). Nur die Entladung wird im Sperrfall auf 0 gesetzt.
		if (shouldLock) {
			return new BatteryLimits(maxPower, 0); // Laden frei, Entladen gesperrt
		}
		return new BatteryLimits(maxPower, maxPower); // beides frei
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
