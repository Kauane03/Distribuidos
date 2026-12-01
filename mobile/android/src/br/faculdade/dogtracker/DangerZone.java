package br.faculdade.dogtracker;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/** Área onde o pet não pode entrar (cópia local da lista salva no servidor). */
final class DangerZone {
    final long id;
    final String name;
    final double lat;
    final double lng;
    final int radiusM;

    DangerZone(long id, String name, double lat, double lng, int radiusM) {
        this.id = id;
        this.name = name;
        this.lat = lat;
        this.lng = lng;
        this.radiusM = radiusM;
    }

    static DangerZone fromJson(JSONObject o) throws Exception {
        return new DangerZone(o.getLong("id"), o.getString("name"), o.getDouble("lat"), o.getDouble("lng"),
                o.getInt("radiusM"));
    }

    JSONObject toJson() throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("lat", lat).put("lng", lng).put("radiusM", radiusM);
    }

    static List<DangerZone> listFromJson(JSONArray arr) {
        List<DangerZone> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            try { list.add(fromJson(arr.getJSONObject(i))); } catch (Exception ignored) {}
        }
        return list;
    }
}
