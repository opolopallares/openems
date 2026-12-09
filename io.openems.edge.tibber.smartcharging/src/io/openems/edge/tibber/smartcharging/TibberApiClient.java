package io.openems.edge.tibber.smartcharging;

import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.openems.common.bridge.http.api.BridgeHttp;
import io.openems.common.types.HttpStatus;

public final class TibberApiClient {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TibberApiClient.class);
    private static final String BASE = "https://app.tibber.com";
    private static final String QUERY = "query($id: String!) { me { vehicle(id: $id) { id chargingStatus smartChargingStatus battery { level } userSettings { key value } actionButtons { enabled action } } } }";
    private static final String MUTATION = "mutation($vehicleId: String!, $homeId: String!, $settings: [SettingsItemInput!]) { me { setVehicleSettings(id: $vehicleId, homeId: $homeId, settings: $settings) { id } } }";
    private final BridgeHttp http;
    private final String email, password, homeId, vehicleId;
    private final int timeout;

    private final Object mutationLock = new Object();
    private boolean mutationsAllowed = true;

    void disableMutations() {
        synchronized (this.mutationLock) {
            this.mutationsAllowed = false;
        }
    }
    private String token;
    private Instant expiry = Instant.EPOCH;

    public TibberApiClient(BridgeHttp http, String email, String password, String homeId, String vehicleId, int timeoutSeconds) {
        this.http = http; this.email = email; this.password = password;
        this.homeId = homeId; this.vehicleId = vehicleId;
        this.timeout = Math.max(1, timeoutSeconds) * 1000;
    }

    // Calls are serialized by the component; never log credentials or responses.
    private CompletableFuture<String> token() {
        if (this.token != null && Instant.now().isBefore(this.expiry)) {
            return CompletableFuture.completedFuture(this.token);
        }
        var body = new JsonObject();
        body.addProperty("email", this.email); body.addProperty("password", this.password);
        var endpoint = BridgeHttp.create(BASE + "/v1/login.credentials").setBodyJson(body)
                .setConnectTimeout(this.timeout).setReadTimeout(this.timeout).build();
        return this.http.requestJson(endpoint).thenApply(r -> {
            if (r.status() != HttpStatus.OK) throw new IllegalStateException("Tibber login failed");
            String t = r.data().getAsJsonObject().get("token").getAsString();
            var claims = JsonParser.parseString(new String(Base64.getUrlDecoder().decode(t.split("\\.")[1]), java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            this.expiry = Instant.ofEpochSecond(claims.get("exp").getAsLong()).minusSeconds(60);
            this.token = t;
            return t;
        });
    }

    private CompletableFuture<JsonObject> gql(
            String query, JsonObject variables) {
        return this.gql(query, variables, null);
    }

    private CompletableFuture<JsonObject> gql(
            String query,
            JsonObject variables,
            java.util.function.Consumer<TibberCommandException.Outcome> tracking) {

        var body = new JsonObject();
        body.addProperty("query", query);
        body.add("variables", variables);

        return this.token().thenCompose(t -> {
            var endpoint = BridgeHttp.create(BASE + "/v4/gql")
                    .setHeader("Authorization", "Bearer " + t)
                    .setBodyJson(body)
                    .setConnectTimeout(this.timeout)
                    .setReadTimeout(this.timeout)
                    .build();

            if (tracking == null) {
                return this.http.requestJson(endpoint);
            }

            synchronized (this.mutationLock) {
                if (!this.mutationsAllowed) {
                    return CompletableFuture.failedFuture(
                            new IllegalStateException(
                                    "Tibber client lifecycle ended"));
                }

                tracking.accept(
                        TibberCommandException.Outcome.OUTCOME_UNKNOWN);

                LOG.info("Tibber GraphQL mutation started");

                return this.http.requestJson(endpoint);
            }
        })
                .thenApply(r -> {
                    if (r.status() != HttpStatus.OK) throw new IllegalStateException("Tibber HTTP failure");
                    var root = r.data().getAsJsonObject();
                    if (root.has("errors") && !root.get("errors").isJsonNull() && root.getAsJsonArray("errors").size() > 0)
                        throw new IllegalStateException("Tibber GraphQL failure");
                    return root.getAsJsonObject("data").getAsJsonObject("me");
                }).whenComplete((v,e) -> { if (e != null) { this.token = null; this.expiry = Instant.EPOCH; } });
    }

    public CompletableFuture<JsonObject> status() {
        var vars = new JsonObject(); vars.addProperty("id", this.vehicleId);
        return this.gql(QUERY, vars).thenApply(me -> {
            var v = me.getAsJsonObject("vehicle");
            if (!this.vehicleId.equals(v.get("id").getAsString())) throw new IllegalStateException("Unexpected vehicle");
            return v;
        });
    }

    public static String settingKey(JsonObject v) {
        String key = null;
        for (var item : v.getAsJsonArray("userSettings")) {
            String k = item.getAsJsonObject().get("key").getAsString();
            if (k.equals("offline.vehicle.smartCharging.isEnabled") || k.equals("online.vehicle.smartCharging.isEnabled")) {
                if (key != null) throw new IllegalStateException("Ambiguous Smart Charging setting");
                key = k;
            }
        }
        if (key == null) throw new IllegalStateException("Missing Smart Charging setting");
        return key;
    }

    public static boolean enabled(JsonObject v) {
        String key = settingKey(v);
        for (var item : v.getAsJsonArray("userSettings")) {
            var s = item.getAsJsonObject();
            if (key.equals(s.get("key").getAsString())) {
                var value = s.get("value");
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalStateException("Invalid setting");
                return value.getAsBoolean();
            }
        }
        throw new IllegalStateException("Missing setting");
    }

    public static String resumeAction(JsonObject v) {
        if (!v.has("actionButtons") || v.get("actionButtons").isJsonNull()) return null;
        for (var item : v.getAsJsonArray("actionButtons")) {
            var b = item.getAsJsonObject();
            if (b.has("enabled") && !b.get("enabled").isJsonNull() && b.get("enabled").getAsBoolean() && b.has("action") && !b.get("action").isJsonNull()) {
                String a = b.get("action").getAsString();
                if (a.startsWith("grpc.vehicle.enableSmartCharging:")) return a;
            }
        }
        return null;
    }

    private CompletableFuture<JsonObject> write(
            String key, JsonPrimitive value) {
        return this.write(key, value, outcome -> {});
    }

    private CompletableFuture<JsonObject> write(
            String key,
            JsonPrimitive value,
            java.util.function.Consumer<TibberCommandException.Outcome> tracking) {

        var vars = new JsonObject();
        vars.addProperty("vehicleId", this.vehicleId);
        vars.addProperty("homeId", this.homeId);

        var setting = new JsonObject();
        setting.addProperty("key", key);
        setting.add("value", value);

        var settings = new JsonArray();
        settings.add(setting);
        vars.add("settings", settings);

        return this.gql(MUTATION, vars, tracking).thenCompose(me -> {
            if (!this.vehicleId.equals(
                    me.getAsJsonObject("setVehicleSettings")
                            .get("id").getAsString())) {
                throw new IllegalStateException("Mutation not confirmed");
            }

            tracking.accept(
                    TibberCommandException.Outcome.ACKNOWLEDGED);

            LOG.info("Tibber GraphQL mutation acknowledged");

            return this.status();
        });
    }

    record DisableResponse(
            TibberSmartCharging.DisableResult result,
            JsonObject vehicle) {
    }

    CompletableFuture<DisableResponse> disableForHandover() {
        var outcome = new java.util.concurrent.atomic.AtomicReference<>(
                TibberCommandException.Outcome.NOT_EXECUTED);

        return this.status().thenCompose(v -> {
            String status = v.get("smartChargingStatus").getAsString();
            boolean enabled = enabled(v);

            if (!enabled && "off".equals(status)) {
                return CompletableFuture.completedFuture(
                        new DisableResponse(
                                TibberSmartCharging.DisableResult.ALREADY_DISABLED,
                                v));
            }

            if (enabled && "suspended".equals(status)) {
                return CompletableFuture.completedFuture(
                        new DisableResponse(
                                TibberSmartCharging.DisableResult.SUSPENDED,
                                v));
            }

            if (!enabled || !"on".equals(status)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Unexpected Tibber state"));
            }

            return this.write(settingKey(v), new JsonPrimitive(false), outcome::set)
                    .thenApply(after -> {
                        if (enabled(after)
                                || !"off".equals(after.get("smartChargingStatus").getAsString())) {
                            throw new IllegalStateException(
                                    "Tibber disable not confirmed");
                        }

                        return new DisableResponse(
                                TibberSmartCharging.DisableResult.DISABLED_BY_REQUEST,
                                after);
                    });
        }).exceptionallyCompose(error ->
                CompletableFuture.failedFuture(
                        new TibberCommandException(
                                outcome.get(),
                                TibberCommandException.unwrap(error))));
    }


    public CompletableFuture<JsonObject> setEnabled(boolean desired) {
        return this.status().thenCompose(v -> enabled(v) == desired ? CompletableFuture.completedFuture(v) : this.write(settingKey(v), new JsonPrimitive(desired)))
                .thenApply(v -> { LOG.info("Tibber readback: desired={}, enabled={}, status={}", desired, enabled(v), v.get("smartChargingStatus")); if (enabled(v) != desired) throw new IllegalStateException("Setting not confirmed"); return v; });
    }

    public CompletableFuture<JsonObject> resume() {
        return this.status().thenCompose(v -> {
            if (enabled(v) && "on".equals(v.get("smartChargingStatus").getAsString())) return CompletableFuture.completedFuture(v);
            String action = resumeAction(v);
            if (!enabled(v) || action == null) throw new IllegalStateException("Resume unavailable");
            return this.write("action", new JsonPrimitive(action));
        }).thenApply(v -> { if (!"on".equals(v.get("smartChargingStatus").getAsString())) throw new IllegalStateException("Resume not confirmed"); return v; });
    }
}
