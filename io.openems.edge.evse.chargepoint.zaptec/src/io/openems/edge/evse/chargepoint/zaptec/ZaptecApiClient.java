package io.openems.edge.evse.chargepoint.zaptec;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.openems.common.bridge.http.api.BridgeHttp;
import io.openems.common.types.HttpStatus;

public class ZaptecApiClient {

    private static final String BASE_URL = "https://api.zaptec.com";

    private final BridgeHttp http;
    private final String username;
    private final String password;
    private final String chargerId;
    private final int timeoutMs;

    private volatile String accessToken;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;
    private CompletableFuture<String> pendingLogin;

    private final AtomicLong restGetCount = new AtomicLong();
    private final AtomicLong restPostCount = new AtomicLong();
    private final AtomicLong restAuthCount = new AtomicLong();
    private final AtomicLong restErrorCount = new AtomicLong();

    public long getRestGetCount() {
        return this.restGetCount.get();
    }

    public long getRestPostCount() {
        return this.restPostCount.get();
    }

    public long getRestAuthCount() {
        return this.restAuthCount.get();
    }

    public long getRestErrorCount() {
        return this.restErrorCount.get();
    }

    private <T> CompletableFuture<T> trackResult(
            CompletableFuture<T> future) {
        return future.whenComplete((result, error) -> {
            if (error != null) {
                this.restErrorCount.incrementAndGet();
            }
        });
    }

    public ZaptecApiClient(BridgeHttp http, String username,
            String password, String chargerId, int timeoutSeconds) {
        this.http = http;
        this.username = username;
        this.password = password;
        this.chargerId = chargerId;
        this.timeoutMs = Math.max(1, timeoutSeconds) * 1000;
    }

    public boolean isTokenValid() {
        return this.accessToken != null
                && Instant.now().isBefore(this.tokenExpiresAt);
    }

    private synchronized CompletableFuture<String> getToken() {
        if (this.isTokenValid()) {
            return CompletableFuture.completedFuture(this.accessToken);
        }

        if (this.pendingLogin != null) {
            return this.pendingLogin;
        }

        var endpoint = BridgeHttp.create(BASE_URL + "/oauth/token")
                .setBodyFormEncoded(Map.of(
                        "grant_type", "password",
                        "username", this.username,
                        "password", this.password))
                .setConnectTimeout(this.timeoutMs)
                .setReadTimeout(this.timeoutMs)
                .build();

        this.restAuthCount.incrementAndGet();

        var login = this.trackResult(
                this.http.requestJson(endpoint).thenApply(response -> {
            if (response.status() != HttpStatus.OK) {
                throw new CompletionException(
                        new IllegalStateException("Zaptec OAuth failed"));
            }

            JsonObject json = response.data().getAsJsonObject();
            String token = json.get("access_token").getAsString();
            long expiresIn = json.get("expires_in").getAsLong();

            this.accessToken = token;
            this.tokenExpiresAt = Instant.now()
                    .plusSeconds(Math.max(1, expiresIn - 60));

            return token;
        }));

        this.pendingLogin = login;
        login.whenComplete((result, error) -> {
            synchronized (this) {
                if (this.pendingLogin == login) {
                    this.pendingLogin = null;
                }
            }
        });

        return login;
    }

    public CompletableFuture<JsonArray> getChargerState() {
        return this.getToken().thenCompose(token -> {
            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/chargers/" + this.chargerId + "/state")
                    .setHeader("Authorization", "Bearer " + token)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restGetCount.incrementAndGet();
            return this.trackResult(
                    this.http.requestJson(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK) {
                    throw new CompletionException(
                            new IllegalStateException(
                                    "Zaptec state request failed"));
                }

                return response.data().getAsJsonArray();
            }));
        });
    }

    /** Reads the charger details without changing its configuration. */
    public CompletableFuture<JsonObject> getChargerSettings() {
        return this.getToken().thenCompose(token -> {
            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/chargers/" + this.chargerId)
                    .setHeader("Authorization", "Bearer " + token)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restGetCount.incrementAndGet();
            return this.trackResult(
                    this.http.requestJson(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK) {
                    throw new CompletionException(new IllegalStateException(
                            "Zaptec settings request failed: " + response.status()));
                }
                return response.data().getAsJsonObject();
            }));
        });
    }

    /**
     * Sets the charger-specific current limit in amperes.
     * Completion confirms API acceptance, not physical application.
     * The caller must enforce write permission and rate limiting.
     */
    public CompletableFuture<Void> setMaxChargeCurrent(float amps) {
        if (!Float.isFinite(amps) || amps < 0 || amps > 32) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Invalid Zaptec charging current: " + amps));
        }

        return this.getToken().thenCompose(token -> {
            var body = new JsonObject();
            body.addProperty("maxChargeCurrent", amps);

            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/chargers/" + this.chargerId + "/update")
                    .setHeader("Authorization", "Bearer " + token)
                    .setBodyJson(body)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restPostCount.incrementAndGet();
            return this.trackResult(
                    this.http.request(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK
                        && response.status() != HttpStatus.NO_CONTENT) {
                    throw new CompletionException(new IllegalStateException(
                            "Zaptec current update failed: " + response.status()));
                }
                return (Void) null;
            }));
        });
    }
    public CompletableFuture<Void> resumeCharging() {
        return this.getToken().thenCompose(token -> {
            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/chargers/" + this.chargerId + "/sendCommand/507")
                    .setHeader("Authorization", "Bearer " + token)
                    .setBodyJson(new JsonObject())
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();
            this.restPostCount.incrementAndGet();
            return this.trackResult(
                    this.http.request(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK && response.status() != HttpStatus.NO_CONTENT) {
                    throw new CompletionException(new IllegalStateException("Zaptec resume failed: " + response.status()));
                }
                return (Void) null;
            }));
        });
    }


    /**
     * Reads installation settings without modifying them.
     */
    public CompletableFuture<JsonObject> getInstallationSettings(
            String installationId) {
        return this.getToken().thenCompose(token -> {
            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/installation/" + installationId)
                    .setHeader("Authorization", "Bearer " + token)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restGetCount.incrementAndGet();
            return this.trackResult(
                    this.http.requestJson(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK) {
                    throw new CompletionException(
                            new IllegalStateException(
                                    "Zaptec installation request failed: "
                                    + response.status()));
                }
                return response.data().getAsJsonObject();
            }));
        });
    }

    /**
     * Sets the installation-wide available current in amperes.
     */
    public CompletableFuture<Void> setAvailableCurrent(
            String installationId, float amps) {
        return this.setInstallationControl(
                installationId, amps, null);
    }

    /**
     * Updates the installation current budget and optionally
     * the phase switching threshold in a single request.
     *
     * Completion confirms API acceptance, not physical application.
     * The caller must enforce ownership, installation limits
     * and rate limiting.
     */
    public CompletableFuture<Void> setInstallationControl(
            String installationId, float amps, Boolean singlePhase) {

        if (!Float.isFinite(amps) || amps < 0 || amps > 32) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException(
                            "Invalid Zaptec installation current: " + amps));
        }

        if (installationId == null || installationId.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException(
                            "Missing Zaptec installation ID"));
        }

        return this.getToken().thenCompose(token -> {
            var body = new JsonObject();
            body.addProperty("availableCurrent", amps);

            if (singlePhase != null) {
                body.addProperty("threeToOnePhaseSwitchCurrent",
                        singlePhase ? 32 : 0);
            }

            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/installation/" + installationId + "/update")
                    .setHeader("Authorization", "Bearer " + token)
                    .setBodyJson(body)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restPostCount.incrementAndGet();
            return this.trackResult(
                    this.http.request(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK
                        && response.status() != HttpStatus.NO_CONTENT) {
                    throw new CompletionException(
                            new IllegalStateException(
                                    "Zaptec installation update failed: "
                                    + response.status()));
                }
                return (Void) null;
            }));
        });
    }

    public CompletableFuture<Void> setPhaseMode(String installationId, boolean singlePhase) {
        return this.getToken().thenCompose(token -> {
            var body = new JsonObject();
            body.addProperty("threeToOnePhaseSwitchCurrent", singlePhase ? 32 : 0);

            var endpoint = BridgeHttp.create(BASE_URL
                    + "/api/installation/" + installationId + "/update")
                    .setHeader("Authorization", "Bearer " + token)
                    .setBodyJson(body)
                    .setConnectTimeout(this.timeoutMs)
                    .setReadTimeout(this.timeoutMs)
                    .build();

            this.restPostCount.incrementAndGet();
            return this.trackResult(
                    this.http.request(endpoint).thenApply(response -> {
                if (response.status() != HttpStatus.OK
                        && response.status() != HttpStatus.NO_CONTENT) {
                    throw new CompletionException(new IllegalStateException(
                            "Zaptec phase update failed: " + response.status()));
                }
                return (Void) null;
            }));
        });
    }
}
