package io.github.tobiasyin.macalibrator;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java HTTP JSON-RPC client for stock Music Assistant 2.11+ servers.
 *
 * Uses POST /auth/login for authentication and POST /api with Bearer token
 * for Sendspin calibration commands and player config read/write.
 */
public final class MaApiClient {
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 25000;

    private final AtomicInteger msgSeq = new AtomicInteger(1);
    private volatile String baseUrl;
    private volatile String token;

    public static final class ApiException extends Exception {
        public final int httpCode;
        public ApiException(String message, int httpCode) {
            super(message);
            this.httpCode = httpCode;
        }
        public ApiException(String message, Throwable cause) {
            super(message, cause);
            this.httpCode = 0;
        }
        public boolean isAuthError() {
            return httpCode == 401 || httpCode == 403;
        }
    }

    public static final class EligiblePlayer {
        public final String playerId;
        public final String name;
        public final boolean busy;
        public final boolean adjustable; // Sendspin SET_STATIC_DELAY supported
        public final boolean silent;     // muted or volume == 0

        public String provider = "";
        public String protocolBadge = "Sendspin";
        public DelayMath.DelayKind delayKind = DelayMath.DelayKind.FIXED_MANUAL;
        public String configKey = null; // exact key for sync_adjust OR sendspin_static_delay
        public int currentDelayMs = 0;

        public EligiblePlayer(String playerId, String name, boolean busy, boolean adjustable, boolean silent) {
            this.playerId = playerId;
            this.name = name;
            this.busy = busy;
            this.adjustable = adjustable;
            this.silent = silent;
        }
    }

    public static final class SessionState {
        public final String anchorPlayerId;
        public final List<String> playerIds;
        public final String soloedPlayerId;
        public final boolean streaming;

        public SessionState(String anchorPlayerId, List<String> playerIds,
                            String soloedPlayerId, boolean streaming) {
            this.anchorPlayerId = anchorPlayerId;
            this.playerIds = playerIds;
            this.soloedPlayerId = soloedPlayerId;
            this.streaming = streaming;
        }
    }

    public MaApiClient(String baseUrl, String token) {
        setBaseUrl(baseUrl);
        this.token = token;
    }

    public void setBaseUrl(String url) {
        String clean = (url == null) ? "" : url.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        this.baseUrl = clean;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setToken(String token) {
        this.token = (token == null) ? "" : token.trim();
    }

    public String getToken() {
        return token;
    }

    public JSONObject getServerInfo() throws ApiException {
        String body = httpRequest("GET", baseUrl + "/info", null, false);
        try {
            return new JSONObject(body);
        } catch (JSONException e) {
            throw new ApiException("Failed to parse /info: " + e.getMessage(), e);
        }
    }

    public String login(String username, String password) throws ApiException {
        try {
            JSONObject creds = new JSONObject();
            creds.put("username", username);
            creds.put("password", password);
            JSONObject req = new JSONObject();
            req.put("provider_id", "builtin");
            req.put("credentials", creds);
            req.put("device_name", "MA Calibrator Android");

            String resp = httpRequest("POST", baseUrl + "/auth/login", req.toString(), false);
            JSONObject json = new JSONObject(resp);
            if (!json.optBoolean("success", false)) {
                throw new ApiException(json.optString("error", "Login failed"), 401);
            }
            String tok = json.optString("token", "");
            if (tok.isEmpty()) {
                throw new ApiException("Server did not return an auth token", 401);
            }
            this.token = tok;
            return tok;
        } catch (JSONException e) {
            throw new ApiException("Failed to parse login response: " + e.getMessage(), e);
        }
    }

    public String verifyAuth() throws ApiException {
        String resp = httpRequest("GET", baseUrl + "/auth/me", null, true);
        try {
            JSONObject json = new JSONObject(resp);
            return json.optString("display_name", json.optString("username", "Authenticated"));
        } catch (JSONException e) {
            throw new ApiException("Failed to verify auth token: " + e.getMessage(), e);
        }
    }

    public List<EligiblePlayer> getEligiblePlayersEnriched() throws ApiException {
        String raw = callCommand("sendspin/calibration/eligible_players", null);
        List<EligiblePlayer> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                EligiblePlayer p = new EligiblePlayer(
                        o.getString("player_id"),
                        o.optString("name", o.getString("player_id")),
                        o.optBoolean("busy", false),
                        o.optBoolean("adjustable", false),
                        o.optBoolean("silent", false)
                );
                enrichFromConfig(p);
                list.add(p);
            }
        } catch (JSONException e) {
            throw new ApiException("Failed to parse eligible players: " + e.getMessage(), e);
        }
        return list;
    }

    private void enrichFromConfig(EligiblePlayer p) {
        try {
            JSONObject args = new JSONObject();
            args.put("player_id", p.playerId);
            String raw = callCommand("config/players/get", args);
            JSONObject cfg = new JSONObject(raw);
            p.provider = cfg.optString("provider", "");
            JSONObject values = cfg.optJSONObject("values");

            String syncKey = null;
            int syncVal = 0;
            String staticKey = null;
            int staticVal = 0;

            if (values != null) {
                Iterator<String> it = values.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject entry = values.optJSONObject(k);
                    if (entry == null) continue;
                    if (k.equals("sync_adjust") || k.endsWith("||protocol||sync_adjust")) {
                        if (syncKey == null || k.equals("sync_adjust")) {
                            syncKey = k;
                            syncVal = readIntEntry(entry, 0);
                        }
                    } else if (k.equals("sendspin_static_delay") || k.endsWith("||protocol||sendspin_static_delay")) {
                        if (staticKey == null || k.equals("sendspin_static_delay")) {
                            staticKey = k;
                            staticVal = readIntEntry(entry, 0);
                        }
                    }
                }
            }

            if (p.adjustable) {
                p.delayKind = DelayMath.DelayKind.SENDSPIN_STATIC_DELAY;
                p.currentDelayMs = staticVal;
                p.configKey = (staticKey != null) ? staticKey : "sendspin_static_delay";
            } else if (syncKey != null) {
                p.delayKind = DelayMath.DelayKind.SYNC_ADJUST;
                p.configKey = syncKey;
                p.currentDelayMs = syncVal;
            } else {
                p.delayKind = DelayMath.DelayKind.FIXED_MANUAL;
                p.configKey = null;
                p.currentDelayMs = 0;
            }

            p.protocolBadge = formatProtocolBadge(p.provider, p.adjustable, syncKey);
        } catch (Exception ignored) {
            p.delayKind = p.adjustable
                    ? DelayMath.DelayKind.SENDSPIN_STATIC_DELAY
                    : DelayMath.DelayKind.FIXED_MANUAL;
            p.protocolBadge = p.adjustable ? "Sendspin" : "Bridged";
        }
    }

    private static int readIntEntry(JSONObject entry, int fallback) {
        if (!entry.isNull("value")) {
            return (int) Math.round(entry.optDouble("value", fallback));
        }
        if (!entry.isNull("default_value")) {
            return (int) Math.round(entry.optDouble("default_value", fallback));
        }
        return fallback;
    }

    private static String formatProtocolBadge(String provider, boolean adjustable, String syncKey) {
        String low = (provider == null) ? "" : provider.toLowerCase(Locale.US);
        if (low.startsWith("airplay")) return "AirPlay";
        if (low.startsWith("squeezelite")) return "Squeezelite";
        if (low.startsWith("chromecast")) return "Chromecast";
        if (low.startsWith("sendspin")) return adjustable ? "Sendspin" : "Sendspin (Fixed)";
        if (syncKey != null) return "Bridge";
        return provider.isEmpty() ? "Sendspin" : provider;
    }

    public SessionState getSession() throws ApiException {
        String raw = callCommand("sendspin/calibration/session", null);
        if (raw == null || raw.trim().isEmpty() || raw.trim().equals("null")) {
            return null;
        }
        return parseSessionState(raw);
    }

    public SessionState startSession(List<String> playerIds, boolean force) throws ApiException {
        try {
            JSONObject args = new JSONObject();
            JSONArray ids = new JSONArray();
            for (String id : playerIds) ids.put(id);
            args.put("player_ids", ids);
            args.put("force", force);
            String raw = callCommand("sendspin/calibration/start_session", args);
            return parseSessionState(raw);
        } catch (JSONException e) {
            throw new ApiException("Failed to build start_session request: " + e.getMessage(), e);
        }
    }

    public SessionState soloPlayer(String playerId) throws ApiException {
        try {
            JSONObject args = new JSONObject();
            args.put("player_id", playerId);
            String raw = callCommand("sendspin/calibration/solo_player", args);
            return parseSessionState(raw);
        } catch (JSONException e) {
            throw new ApiException("Failed to build solo_player request: " + e.getMessage(), e);
        }
    }

    public SessionState keepAlive() throws ApiException {
        String raw = callCommand("sendspin/calibration/keep_alive", null);
        return parseSessionState(raw);
    }

    public JSONObject applyMeasurements(Map<String, Double> offsetsMs) throws ApiException {
        try {
            JSONObject map = new JSONObject();
            for (Map.Entry<String, Double> e : offsetsMs.entrySet()) {
                map.put(e.getKey(), e.getValue());
            }
            JSONObject args = new JSONObject();
            args.put("offsets_ms", map);
            String raw = callCommand("sendspin/calibration/apply_measurements", args);
            return new JSONObject(raw);
        } catch (JSONException e) {
            throw new ApiException("apply_measurements failed: " + e.getMessage(), e);
        }
    }

    public void stopSession() throws ApiException {
        callCommand("sendspin/calibration/stop_session", null);
    }

    public JSONObject savePlayerConfigValue(String playerId, String key, int intValue) throws ApiException {
        try {
            JSONObject values = new JSONObject();
            values.put(key, intValue);
            JSONObject args = new JSONObject();
            args.put("player_id", playerId);
            args.put("values", values);
            String raw = callCommand("config/players/save", args);
            return new JSONObject(raw);
        } catch (JSONException e) {
            throw new ApiException("Failed to save player config: " + e.getMessage(), e);
        }
    }

    public int readPlayerDelayValue(String playerId, String key) throws ApiException {
        try {
            JSONObject args = new JSONObject();
            args.put("player_id", playerId);
            String raw = callCommand("config/players/get", args);
            JSONObject cfg = new JSONObject(raw);
            JSONObject values = cfg.optJSONObject("values");
            if (values != null && values.has(key)) {
                return readIntEntry(values.getJSONObject(key), 0);
            }
            if (values != null) {
                Iterator<String> it = values.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k.endsWith("||protocol||" + key)) {
                        return readIntEntry(values.getJSONObject(k), 0);
                    }
                }
            }
            return 0;
        } catch (JSONException e) {
            throw new ApiException("Failed to read player config: " + e.getMessage(), e);
        }
    }

    private SessionState parseSessionState(String raw) throws ApiException {
        try {
            JSONObject o = new JSONObject(raw);
            List<String> ids = new ArrayList<>();
            JSONArray arr = o.optJSONArray("player_ids");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    ids.add(arr.getString(i));
                }
            }
            String solo = o.isNull("soloed_player_id") ? null : o.optString("soloed_player_id", null);
            return new SessionState(
                    o.optString("anchor_player_id", ""),
                    ids,
                    solo,
                    o.optBoolean("streaming", false)
            );
        } catch (JSONException e) {
            throw new ApiException("Failed to parse calibration session state: " + e.getMessage(), e);
        }
    }

    public String callCommand(String command, JSONObject args) throws ApiException {
        try {
            JSONObject body = new JSONObject();
            body.put("message_id", String.valueOf(msgSeq.getAndIncrement()));
            body.put("command", command);
            if (args != null) {
                body.put("args", args);
            }
            return httpRequest("POST", baseUrl + "/api", body.toString(), true);
        } catch (JSONException e) {
            throw new ApiException("Failed to construct API command: " + e.getMessage(), e);
        }
    }

    private String httpRequest(String method, String urlStr, String jsonBody, boolean withAuth) throws ApiException {
        // Retry once on transient network errors (e.g. waking from Android Doze / Wi-Fi reconnect
        // or stale sockets after background freeze). Never retry HTTP 4xx/5xx responses.
        ApiException lastIoErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setRequestProperty("Accept", "application/json");
                // Avoid Android HttpURLConnection reusing half-closed keep-alive sockets after Doze
                conn.setRequestProperty("Connection", "close");
                if (withAuth && token != null && !token.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + token);
                }
                if (jsonBody != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                    }
                }

                int code = conn.getResponseCode();
                InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                String respText = readStream(is);

                if (code < 200 || code >= 300) {
                    String msg = extractErrorMessage(respText, code);
                    throw new ApiException(msg, code);
                }
                return respText;
            } catch (ApiException e) {
                throw e;
            } catch (IOException e) {
                lastIoErr = new ApiException("Network error (" + urlStr + "): " + e.getMessage(), e);
                if (attempt == 0) {
                    try {
                        Thread.sleep(600);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw lastIoErr;
                    }
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw lastIoErr;
    }

    private static String readStream(InputStream is) throws IOException {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String extractErrorMessage(String respText, int httpCode) {
        if (respText == null || respText.trim().isEmpty()) {
            return "HTTP " + httpCode;
        }
        try {
            JSONObject obj = new JSONObject(respText);
            if (obj.has("details") && !obj.isNull("details")) {
                return obj.getString("details");
            }
            if (obj.has("error") && !obj.isNull("error")) {
                return obj.getString("error");
            }
            if (obj.has("message") && !obj.isNull("message")) {
                return obj.getString("message");
            }
        } catch (JSONException ignored) {
        }
        return "HTTP " + httpCode + ": " + respText;
    }
}
