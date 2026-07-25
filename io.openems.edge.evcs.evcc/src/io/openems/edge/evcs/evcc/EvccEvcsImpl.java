package io.openems.edge.evcs.evcc;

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
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;
import org.osgi.service.event.propertytypes.EventTopics;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.common.exceptions.OpenemsException;
import io.openems.common.types.MeterType;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.event.EdgeEventConstants;
import io.openems.edge.evcs.api.ChargingType;
import io.openems.edge.evcs.api.Evcs;
import io.openems.edge.evcs.api.Status;
import io.openems.edge.meter.api.ElectricityMeter;

/**
 * Rein lesende EVCS-Bruecke zu evcc.
 *
 * HINTERGRUND: Die eigentliche Ladesteuerung (PV-Ueberschuss, Preise,
 * Fahrzeug-SoC-Ziele, Abfahrtszeiten) bleibt bewusst bei evcc - siehe die
 * fruehere Entscheidung, evcc fuers Auto und OpenEMS fuers Haus zustaendig
 * sein zu lassen. Diese Komponente implementiert daher NUR "Evcs", nicht
 * "ManagedEvcs" - es gibt keine Steuerfunktion, nur Beobachtung.
 *
 * ZWECK: Ohne diese Komponente faellt die gesamte EV-Ladeleistung in
 * _sum/UnmanagedConsumptionActivePower - das verwaesserte bisher die
 * Predictor-Modelle (v.a. ProfileClusteringModel), weil die stark
 * schwankende Autoladung wie zufaelliges Rauschen in den Tagesmustern
 * aussah. Mit MeterType.MANAGED_CONSUMPTION_METERED weiss _sum, dass dieser
 * Verbrauch erklaert ist, und UnmanagedConsumption enthaelt nur noch den
 * eigentlichen Haushaltsverbrauch - regelmaessiger und damit besser
 * prognostizierbar. Nebeneffekt: eigenes Ladepunkt-Widget im Dashboard.
 *
 * DATENQUELLE: GET http://{evccHost}/api/state, Feld loadpoints[index]:
 * { "chargePower": W, "charging": bool, "connected": bool,
 * "chargedEnergy": Wh, "vehicleTitle": string, "vehicleSoc": % }
 * Derselbe stabile Lesepfad wie bei der EvccBatteryBridge - kein Bezug zum
 * fehlerhaften evcc-POST-Client (siehe dortige Dokumentation).
 */
@Designate(ocd = Config.class, factory = true)
@Component(//
		name = "Evcs.Evcc", //
		immediate = true, //
		configurationPolicy = ConfigurationPolicy.REQUIRE //
)
@EventTopics({ //
		EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE //
})
public class EvccEvcsImpl extends AbstractOpenemsComponent
		implements Evcs, ElectricityMeter, OpenemsComponent, EventHandler {

	private final Logger log = LoggerFactory.getLogger(EvccEvcsImpl.class);
	private final HttpClient httpClient = HttpClient.newBuilder() //
			.connectTimeout(Duration.ofSeconds(5)) //
			.build();

	private Config config;
	private long lastPollMillis = 0;
	private int consecutiveErrors = 0;

	public EvccEvcsImpl() {
		super(//
				OpenemsComponent.ChannelId.values(), //
				ElectricityMeter.ChannelId.values(), //
				Evcs.ChannelId.values() //
		);
	}

	@Activate
	private void activate(ComponentContext context, Config config) {
		this.config = config;
		super.activate(context, config.id(), config.alias(), config.enabled());
		this._setChargingType(ChargingType.AC);
	}

	@Override
	@Deactivate
	protected void deactivate() {
		super.deactivate();
	}

	@Override
	public MeterType getMeterType() {
		// "Managed" bedeutet hier nur "erklaerter, bekannter Verbrauch" fuer die
		// _sum-Bilanz - NICHT, dass OpenEMS diese Ladung steuert. Siehe
		// Klassenkommentar. Analog zur goE-Charger-Implementierung verwendet.
		return MeterType.MANAGED_CONSUMPTION_METERED;
	}

	@Override
	public void handleEvent(Event event) {
		if (!this.isEnabled()) {
			return;
		}
		if (!EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE.equals(event.getTopic())) {
			return;
		}

		long now = System.currentTimeMillis();
		if (now - this.lastPollMillis < this.config.pollIntervalSeconds() * 1000L) {
			return;
		}
		this.lastPollMillis = now;

		try {
			this.updateFromEvcc();
			this.consecutiveErrors = 0;
			this.channel(Evcs.ChannelId.CHARGINGSTATION_COMMUNICATION_FAILED).setNextValue(false);
		} catch (Exception e) {
			this.consecutiveErrors++;
			this.channel(Evcs.ChannelId.CHARGINGSTATION_COMMUNICATION_FAILED).setNextValue(true);
			if (this.consecutiveErrors % 6 == 1) {
				this.logWarn(this.log, "evcc-Abfrage fehlgeschlagen (" + this.consecutiveErrors + "x in Folge): "
						+ e.getMessage());
			}
		}
	}

	private void updateFromEvcc() throws Exception {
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

		if (!root.has("loadpoints") || !root.get("loadpoints").isJsonArray()) {
			throw new Exception("kein 'loadpoints'-Feld in evcc-Antwort");
		}
		JsonArray loadpoints = root.getAsJsonArray("loadpoints");
		int idx = this.config.loadpointIndex();
		if (idx < 0 || idx >= loadpoints.size()) {
			throw new Exception("Loadpoint-Index " + idx + " existiert nicht (evcc hat " + loadpoints.size() + ")");
		}
		JsonObject lp = loadpoints.get(idx).getAsJsonObject();

		boolean connected = lp.has("connected") && lp.get("connected").getAsBoolean();
		boolean charging = lp.has("charging") && lp.get("charging").getAsBoolean();
		int chargePower = lp.has("chargePower") ? (int) Math.round(lp.get("chargePower").getAsDouble()) : 0;

		this._setActivePower(chargePower);

		// VERIFY: Status-Mapping ist eine Vereinfachung. evcc kennt feinere
		// Zustaende (z.B. "vehicleDetectionActive", "guardAction"), die hier
		// nicht abgebildet werden - fuer Dashboard-Zwecke reicht diese grobe
		// Einteilung meist aus.
		Status status;
		if (!connected) {
			status = Status.NOT_READY_FOR_CHARGING;
		} else if (charging) {
			status = Status.CHARGING;
		} else {
			status = Status.READY_FOR_CHARGING;
		}
		this._setStatus(status);

		if (lp.has("chargedEnergy")) {
			// evcc liefert chargedEnergy in Wh (Session-Energie der aktuellen Ladung).
			this.channel(Evcs.ChannelId.ENERGY_SESSION)
					.setNextValue((int) Math.round(lp.get("chargedEnergy").getAsDouble()));
		}
	}
}
