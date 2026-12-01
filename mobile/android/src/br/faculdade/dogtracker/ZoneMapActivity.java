package br.faculdade.dogtracker;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Mapa para marcar um círculo: a área de casa (o pet deve ficar dentro) ou uma área de perigo
 * (o pet não pode entrar). O desenho é feito em assets/home_map.html.
 */
public class ZoneMapActivity extends Activity {
    static final String EXTRA_MODE = "mode";
    static final String MODE_HOME = "home";
    static final String MODE_DANGER = "danger";
    static final String EXTRA_ZONE_ID = "zoneId";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_LAT = "lat";
    static final String EXTRA_LNG = "lng";
    static final String EXTRA_RADIUS = "radius";

    private WebView webView;
    private Prefs prefs;
    private LocationManager locationManager;
    private LocationListener oneShotListener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String mode;
    private long zoneId;

    static Intent homeIntent(Context c) {
        return new Intent(c, ZoneMapActivity.class).putExtra(EXTRA_MODE, MODE_HOME);
    }

    static Intent newDangerIntent(Context c) {
        return new Intent(c, ZoneMapActivity.class).putExtra(EXTRA_MODE, MODE_DANGER).putExtra(EXTRA_ZONE_ID, -1L);
    }

    static Intent editDangerIntent(Context c, DangerZone z) {
        return new Intent(c, ZoneMapActivity.class)
                .putExtra(EXTRA_MODE, MODE_DANGER)
                .putExtra(EXTRA_ZONE_ID, z.id)
                .putExtra(EXTRA_NAME, z.name)
                .putExtra(EXTRA_LAT, z.lat)
                .putExtra(EXTRA_LNG, z.lng)
                .putExtra(EXTRA_RADIUS, z.radiusM);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        mode = MODE_DANGER.equals(getIntent().getStringExtra(EXTRA_MODE)) ? MODE_DANGER : MODE_HOME;
        zoneId = getIntent().getLongExtra(EXTRA_ZONE_ID, -1L);

        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new Bridge(), "Android");
        setContentView(webView);

        // A base é o próprio servidor: os tiles do OpenStreetMap recebem um Referer válido
        webView.loadDataWithBaseURL(Config.SERVER_URL + "/app/mapa", readAsset("home_map.html"),
                "text/html", "utf-8", null);
    }

    @Override
    protected void onDestroy() {
        stopOneShot();
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    private boolean isDanger() { return MODE_DANGER.equals(mode); }

    private String readAsset(String name) {
        try {
            InputStream in = getAssets().open(name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            in.close();
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "<p>Erro ao abrir o mapa: " + e.getMessage() + "</p>";
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private Location bestLastKnown() {
        if (!hasLocationPermission()) return null;
        Location best = Status.lastLocation;
        try {
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location l = locationManager.getLastKnownLocation(provider);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
        } catch (SecurityException ignored) {
        }
        return best;
    }

    private void js(String code) {
        webView.evaluateJavascript(code, null);
    }

    private void sendToPage(Location l) {
        js(String.format(Locale.US, "window.onMyLocation(%.7f,%.7f,%.1f)",
                l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 0f));
    }

    private void sendErrorToPage(String message) {
        js("window.onMyLocationError(" + JSONObject.quote(message) + ")");
    }

    /** Pede uma leitura nova de GPS (até 20 s); enquanto isso usa a última conhecida. */
    private void requestFreshLocation() {
        if (!hasLocationPermission()) {
            sendErrorToPage("Sem permissão de localização. Toque no mapa para marcar.");
            return;
        }
        Location last = bestLastKnown();
        if (last != null) sendToPage(last);

        stopOneShot();
        oneShotListener = new LocationListener() {
            @Override public void onLocationChanged(Location location) {
                sendToPage(location);
                if (location.hasAccuracy() && location.getAccuracy() <= 25) stopOneShot();
            }
            @Override public void onStatusChanged(String p, int s, Bundle b) {}
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
        };
        try {
            boolean any = false;
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (locationManager.isProviderEnabled(provider)) {
                    locationManager.requestLocationUpdates(provider, 1000, 0, oneShotListener, Looper.getMainLooper());
                    any = true;
                }
            }
            if (!any) {
                sendErrorToPage("Localização do celular desligada. Ative o GPS ou toque no mapa.");
                return;
            }
        } catch (SecurityException e) {
            sendErrorToPage("Sem permissão de localização.");
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override public void run() { stopOneShot(); }
        }, 20000);
    }

    private void stopOneShot() {
        if (oneShotListener != null) {
            try { locationManager.removeUpdates(oneShotListener); } catch (Exception ignored) {}
            oneShotListener = null;
        }
    }

    private void saveHome(double lat, double lng, int radius) {
        int r = Math.max(Config.MIN_RADIUS_M, Math.min(Config.MAX_RADIUS_M, radius));
        prefs.setHome(lat, lng, r, false);
        Toast.makeText(this, "Casa salva (raio de " + r + " m)", Toast.LENGTH_SHORT).show();
        ApiClient.EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                try {
                    ApiClient.pushHome(prefs);
                } catch (Exception e) {
                    // O serviço de rastreamento tenta de novo quando a conexão voltar
                }
            }
        });
        setResult(RESULT_OK);
        finish();
    }

    /** Área de perigo precisa do servidor (fonte da verdade); sem conexão, avisa e deixa tentar de novo. */
    private void saveDanger(final String rawName, final double lat, final double lng, int radius) {
        final String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            js("window.onSaveError(" + JSONObject.quote("Dê um nome para a área (ex.: Avenida, Lagoa).") + ")");
            return;
        }
        final int r = Math.max(Config.DANGER_MIN_RADIUS_M, Math.min(Config.DANGER_MAX_RADIUS_M, radius));
        ApiClient.EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                try {
                    ApiClient.saveDangerZone(prefs, zoneId, name, lat, lng, r);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(ZoneMapActivity.this, "Área de perigo \"" + name + "\" salva",
                                    Toast.LENGTH_SHORT).show();
                            setResult(RESULT_OK);
                            finish();
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            js("window.onSaveError(" + JSONObject.quote(
                                    "Não foi possível salvar: sem conexão com o servidor. Tente de novo.") + ")");
                        }
                    });
                }
            }
        });
    }

    /** Métodos chamados pelo JavaScript do mapa (rodam fora da thread de UI). */
    private final class Bridge {
        @JavascriptInterface
        public String getInitial() {
            try {
                JSONObject o = new JSONObject().put("mode", mode).put("petName", prefs.petName());
                Location last = bestLastKnown();
                if (last != null) o.put("myLat", last.getLatitude()).put("myLng", last.getLongitude());

                // Contexto: casa e outras áreas de perigo aparecem no fundo do mapa
                if (prefs.hasHome()) {
                    o.put("home", new JSONObject().put("lat", prefs.homeLat()).put("lng", prefs.homeLng())
                            .put("radius", prefs.homeRadius()));
                }
                JSONArray others = new JSONArray();
                for (DangerZone z : prefs.dangerZones()) {
                    if (isDanger() && z.id == zoneId) continue;
                    others.put(z.toJson());
                }
                o.put("dangerZones", others);

                if (isDanger()) {
                    Intent i = getIntent();
                    boolean editing = zoneId >= 0;
                    o.put("editing", editing)
                            .put("name", editing ? i.getStringExtra(EXTRA_NAME) : "")
                            .put("radius", i.getIntExtra(EXTRA_RADIUS, Config.DANGER_DEFAULT_RADIUS_M))
                            .put("minRadius", Config.DANGER_MIN_RADIUS_M)
                            .put("maxRadius", Config.DANGER_MAX_RADIUS_M);
                    if (editing) o.put("lat", i.getDoubleExtra(EXTRA_LAT, 0)).put("lng", i.getDoubleExtra(EXTRA_LNG, 0));
                    else if (last != null) o.put("lat", last.getLatitude()).put("lng", last.getLongitude());
                } else {
                    o.put("editing", prefs.hasHome())
                            .put("radius", prefs.hasHome() ? prefs.homeRadius() : Config.DEFAULT_RADIUS_M)
                            .put("minRadius", Config.MIN_RADIUS_M)
                            .put("maxRadius", Config.MAX_RADIUS_M);
                    if (prefs.hasHome()) o.put("lat", prefs.homeLat()).put("lng", prefs.homeLng());
                    else if (last != null) o.put("lat", last.getLatitude()).put("lng", last.getLongitude());
                }
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void requestMyLocation() {
            handler.post(new Runnable() {
                @Override public void run() { requestFreshLocation(); }
            });
        }

        @JavascriptInterface
        public void save(final double lat, final double lng, final int radius, final String name) {
            handler.post(new Runnable() {
                @Override public void run() {
                    if (isDanger()) saveDanger(name, lat, lng, radius);
                    else saveHome(lat, lng, radius);
                }
            });
        }

        @JavascriptInterface
        public void cancel() {
            handler.post(new Runnable() {
                @Override public void run() { finish(); }
            });
        }
    }
}
