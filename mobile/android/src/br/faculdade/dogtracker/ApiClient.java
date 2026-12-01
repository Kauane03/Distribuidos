package br.faculdade.dogtracker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONObject;

/** Cliente HTTP do app. Todas as chamadas de rede passam por uma única thread, em ordem. */
final class ApiClient {
    static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    /** Erro HTTP com o código de status (4xx = dado rejeitado, 5xx = servidor com problema). */
    static final class HttpError extends IOException {
        final int status;
        HttpError(int status, String body) {
            super("HTTP " + status + (body.isEmpty() ? "" : ": " + body));
            this.status = status;
        }
    }

    private ApiClient() {}

    static JSONObject request(String method, String path, JSONObject body) throws Exception {
        // O HttpURLConnection do Android manda um Content-Type próprio em DELETE sem corpo,
        // que o Fastify recusa (415). Toda requisição que não é GET vai com JSON explícito.
        if (body == null && !"GET".equals(method)) body = new JSONObject();
        HttpURLConnection conn = (HttpURLConnection) new URL(Config.SERVER_URL + path).openConnection();
        try {
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] bytes = body.toString().getBytes("UTF-8");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream out = conn.getOutputStream();
                try { out.write(bytes); } finally { out.close(); }
            }
            int status = conn.getResponseCode();
            String text = readAll(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (status < 200 || status >= 300) {
                throw new HttpError(status, text.length() > 120 ? text.substring(0, 120) : text);
            }
            return text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) buf.write(chunk, 0, n);
            return buf.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    // ---- Áreas de perigo (executar fora da thread de UI). O servidor é a fonte da verdade.

    static void refreshDangerZones(Prefs prefs) throws Exception {
        JSONObject resp = request("GET", "/api/mobile/danger-zones/" + prefs.deviceId(), null);
        prefs.setDangerZones(resp.optJSONArray("data"));
    }

    /** Cria (zoneId < 0) ou altera uma área e atualiza a lista local. */
    static void saveDangerZone(Prefs prefs, long zoneId, String name, double lat, double lng, int radius)
            throws Exception {
        JSONObject body = new JSONObject().put("name", name).put("lat", lat).put("lng", lng).put("radiusM", radius);
        String base = "/api/mobile/danger-zones/" + prefs.deviceId();
        if (zoneId < 0) {
            request("POST", base, body);
        } else {
            request("PUT", base + "/" + zoneId, body);
            prefs.resetDangerState(zoneId);
        }
        refreshDangerZones(prefs);
    }

    static void deleteDangerZone(Prefs prefs, long zoneId) throws Exception {
        try {
            request("DELETE", "/api/mobile/danger-zones/" + prefs.deviceId() + "/" + zoneId, null);
        } catch (HttpError e) {
            if (e.status != 404) throw e; // já não existia: só atualiza a lista
        }
        refreshDangerZones(prefs);
    }

    /** Envia a casa salva no celular para o servidor (executar fora da thread de UI). */
    static void pushHome(Prefs prefs) throws Exception {
        if (!prefs.hasHome()) return;
        JSONObject body = new JSONObject()
                .put("lat", prefs.homeLat())
                .put("lng", prefs.homeLng())
                .put("radiusM", prefs.homeRadius())
                .put("petName", prefs.petName());
        request("PUT", "/api/mobile/geofence/" + prefs.deviceId(), body);
        prefs.setHomeSynced(true);
    }
}
