package br.faculdade.dogtracker;

import android.location.Location;

/** Regra de cerca (igual à do backend em geo-rules.ts). */
final class Geo {
    private Geo() {}

    /** Entra com distância <= raio; sai com distância > raio + margem; no meio mantém o estado. */
    static int nextState(int previous, float distanceM, int radiusM, Location l) {
        if (l.hasAccuracy() && l.getAccuracy() > Config.MAX_ACCURACY_FOR_GEOFENCE_M) return previous;
        if (distanceM <= radiusM) return Prefs.STATE_INSIDE;
        if (distanceM > radiusM + Config.EXIT_HYSTERESIS_M) return Prefs.STATE_OUTSIDE;
        return previous;
    }

    static float distance(double lat1, double lng1, double lat2, double lng2) {
        float[] r = new float[1];
        Location.distanceBetween(lat1, lng1, lat2, lng2, r);
        return r[0];
    }
}
