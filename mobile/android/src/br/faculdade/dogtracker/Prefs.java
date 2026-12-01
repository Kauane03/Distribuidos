package br.faculdade.dogtracker;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

/** Preferências persistidas do app (identificação da coleira, casa e estado da cerca). */
final class Prefs {
    static final int STATE_UNKNOWN = -1;
    static final int STATE_OUTSIDE = 0;
    static final int STATE_INSIDE = 1;

    private final SharedPreferences sp;

    Prefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences("PREFS", Context.MODE_PRIVATE);
    }

    String deviceId() { return sp.getString("deviceId", "rex-01"); }
    String petName() { return sp.getString("petName", "Rex"); }
    int intervalSec() { return sp.getInt("intervalSec", Config.DEFAULT_INTERVAL_SEC); }

    void saveIdentity(String deviceId, String petName, int intervalSec) {
        boolean idChanged = !deviceId.equals(deviceId());
        SharedPreferences.Editor e = sp.edit()
                .putString("deviceId", deviceId)
                .putString("petName", petName)
                .putInt("intervalSec", intervalSec);
        // Outro identificador = outro tracker no servidor: a casa precisa ser enviada de novo
        // e as áreas de perigo do identificador antigo deixam de valer
        if (idChanged) e.putBoolean("homeSynced", false).putString("dangerZones", "[]").putString("dangerStates", "{}");
        e.apply();
    }

    boolean tracking() { return sp.getBoolean("tracking", false); }
    void setTracking(boolean value) { sp.edit().putBoolean("tracking", value).apply(); }

    boolean hasHome() { return sp.contains("homeLat") && sp.contains("homeLng"); }
    double homeLat() { return Double.parseDouble(sp.getString("homeLat", "0")); }
    double homeLng() { return Double.parseDouble(sp.getString("homeLng", "0")); }
    int homeRadius() { return sp.getInt("homeRadius", Config.DEFAULT_RADIUS_M); }
    boolean homeSynced() { return sp.getBoolean("homeSynced", false); }

    void setHome(double lat, double lng, int radius, boolean synced) {
        sp.edit()
                .putString("homeLat", Double.toString(lat))
                .putString("homeLng", Double.toString(lng))
                .putInt("homeRadius", radius)
                .putBoolean("homeSynced", synced)
                .putInt("geoState", STATE_UNKNOWN)
                .apply();
    }

    void setHomeSynced(boolean synced) { sp.edit().putBoolean("homeSynced", synced).apply(); }

    int geoState() { return sp.getInt("geoState", STATE_UNKNOWN); }
    void setGeoState(int state) { sp.edit().putInt("geoState", state).apply(); }

    // ---- Áreas de perigo: cópia local da lista do servidor + estado dentro/fora de cada uma

    List<DangerZone> dangerZones() {
        try {
            return DangerZone.listFromJson(new JSONArray(sp.getString("dangerZones", "[]")));
        } catch (Exception e) {
            return DangerZone.listFromJson(null);
        }
    }

    /** Substitui a lista local, mantendo o estado das áreas que continuam iguais. */
    synchronized void setDangerZones(JSONArray serverList) {
        List<DangerZone> fresh = DangerZone.listFromJson(serverList);
        Set<String> keep = new HashSet<>();
        for (DangerZone z : fresh) keep.add(String.valueOf(z.id));
        JSONObject states = dangerStates();
        JSONObject kept = new JSONObject();
        for (String id : keep) {
            if (states.has(id)) {
                try { kept.put(id, states.getInt(id)); } catch (Exception ignored) {}
            }
        }
        JSONArray arr = new JSONArray();
        for (DangerZone z : fresh) {
            try { arr.put(z.toJson()); } catch (Exception ignored) {}
        }
        sp.edit().putString("dangerZones", arr.toString()).putString("dangerStates", kept.toString()).apply();
    }

    private JSONObject dangerStates() {
        try {
            return new JSONObject(sp.getString("dangerStates", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    int dangerState(long zoneId) {
        return dangerStates().optInt(String.valueOf(zoneId), STATE_UNKNOWN);
    }

    synchronized void setDangerState(long zoneId, int state) {
        JSONObject states = dangerStates();
        try { states.put(String.valueOf(zoneId), state); } catch (Exception ignored) {}
        sp.edit().putString("dangerStates", states.toString()).apply();
    }

    synchronized void resetDangerState(long zoneId) {
        JSONObject states = dangerStates();
        states.remove(String.valueOf(zoneId));
        sp.edit().putString("dangerStates", states.toString()).apply();
    }

    String offlineQueue() { return sp.getString("offlineQueue", "[]"); }
    void setOfflineQueue(String json) { sp.edit().putString("offlineQueue", json).apply(); }
}
