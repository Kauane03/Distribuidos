package br.faculdade.dogtracker;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Serviço em primeiro plano: lê o GPS, envia a posição para o servidor (guardando numa fila
 * quando não há conexão) e avisa no celular quando o pet sai da área de casa.
 */
public class TrackerService extends Service implements LocationListener {
    static final String ACTION_STOP = "br.faculdade.dogtracker.STOP";

    private static final String CHANNEL_TRACKING = "rastreamento";
    private static final String CHANNEL_ALERTS = "alertas_casa";
    private static final int NOTIF_TRACKING = 1;
    private static final int NOTIF_ALERT = 2;
    /** Cada área de perigo tem sua notificação: 1000 + id da área. */
    private static final int NOTIF_DANGER_BASE = 1000;

    private Prefs prefs;
    private LocationManager locationManager;
    private NotificationManager notificationManager;
    private PowerManager.WakeLock wakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** Fila de posições que não chegaram ao servidor; só é acessada pela thread de rede. */
    private final ArrayDeque<JSONObject> queue = new ArrayDeque<>();
    private long lastSendAttempt;
    private long lastOutsideAlertAt;
    private final Map<Long, Long> lastDangerAlertAt = new HashMap<>();
    private volatile boolean networkBusy;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            periodic();
            handler.postDelayed(this, 1000L * intervalSec());
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new Prefs(this);
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannels();
        loadQueue();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            prefs.setTracking(false);
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_TRACKING, buildTrackingNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else {
                startForeground(NOTIF_TRACKING, buildTrackingNotification());
            }
        } catch (RuntimeException e) {
            // Android 12+ não deixa iniciar rastreamento a partir do segundo plano sem permissão
            Status.lastResult = "Abra o app para retomar o rastreamento";
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!Status.running) {
            Status.running = true;
            prefs.setTracking(true);
            acquireWakeLock();
            startLocationUpdates();
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Status.running = false;
        handler.removeCallbacks(tick);
        try { locationManager.removeUpdates(this); } catch (Exception ignored) {}
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private int intervalSec() {
        return Math.max(Config.MIN_INTERVAL_SEC, Math.min(Config.MAX_INTERVAL_SEC, prefs.intervalSec()));
    }

    // ---------------------------------------------------------------- GPS

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startLocationUpdates() {
        if (!hasLocationPermission()) {
            Status.lastResult = "Sem permissão de localização";
            return;
        }
        long minTime = Math.max(2000L, intervalSec() * 500L);
        try {
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (locationManager.getProvider(provider) == null) continue;
                locationManager.requestLocationUpdates(provider, minTime, 0f, this, Looper.getMainLooper());
                Location last = locationManager.getLastKnownLocation(provider);
                if (last != null && isBetter(last)) Status.lastLocation = last;
            }
        } catch (SecurityException e) {
            Status.lastResult = "Sem permissão de localização";
        }
    }

    /** Prefere GPS: ignora leitura de rede menos precisa se houver GPS recente. */
    private boolean isBetter(Location candidate) {
        Location current = Status.lastLocation;
        if (current == null) return true;
        if (candidate.getTime() < current.getTime()) return false;
        boolean candidateIsNetwork = !LocationManager.GPS_PROVIDER.equals(candidate.getProvider());
        boolean currentIsGps = LocationManager.GPS_PROVIDER.equals(current.getProvider());
        long age = candidate.getTime() - current.getTime();
        return !(candidateIsNetwork && currentIsGps && age < 30000
                && current.getAccuracy() < candidate.getAccuracy());
    }

    @Override
    public void onLocationChanged(Location location) {
        if (!isBetter(location)) return;
        Status.lastLocation = location;
        checkGeofence(location);
        checkDangerZones(location);
        if (System.currentTimeMillis() - lastSendAttempt >= intervalSec() * 1000L - 300) {
            send(location);
        }
        updateTrackingNotification();
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    @Override public void onProviderEnabled(String provider) {}
    @Override public void onProviderDisabled(String provider) {}

    // ---------------------------------------------------------------- Envio ao servidor

    /** A cada intervalo: reenvia a última posição (mantém o pet online) e drena a fila. */
    private void periodic() {
        Location last = Status.lastLocation;
        if (last != null && System.currentTimeMillis() - lastSendAttempt >= intervalSec() * 1000L - 300) {
            send(last);
        } else if (!networkBusy && (!queue.isEmpty() || !prefs.homeSynced())) {
            send(null);
        }
        updateTrackingNotification();
    }

    private void send(Location location) {
        if (networkBusy) return;
        lastSendAttempt = System.currentTimeMillis();
        final JSONObject payload = location != null ? buildPayload(location) : null;
        networkBusy = true;
        ApiClient.EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (prefs.hasHome() && !prefs.homeSynced()) {
                        try { ApiClient.pushHome(prefs); } catch (Exception ignored) {}
                    }
                    boolean online = flushQueue();
                    if (payload != null) {
                        if (online && post(payload)) {
                            Status.serverOnline = true;
                        } else {
                            enqueue(payload);
                        }
                    }
                    saveQueue();
                } finally {
                    Status.queueSize = queue.size();
                    networkBusy = false;
                    handler.post(new Runnable() {
                        @Override public void run() { updateTrackingNotification(); }
                    });
                }
            }
        });
    }

    /** Envia as posições pendentes em ordem; para no primeiro erro de conexão. */
    private boolean flushQueue() {
        while (!queue.isEmpty()) {
            try {
                ApiClient.request("POST", "/api/mobile/location", queue.peekFirst());
                queue.pollFirst();
                Status.queueSize = queue.size();
            } catch (ApiClient.HttpError e) {
                if (e.status >= 400 && e.status < 500) {
                    queue.pollFirst(); // dado rejeitado pelo servidor: descarta
                } else {
                    markOffline(e);
                    return false;
                }
            } catch (Exception e) {
                markOffline(e);
                return false;
            }
        }
        return true;
    }

    private boolean post(JSONObject payload) {
        try {
            ApiClient.request("POST", "/api/mobile/location", payload);
            Status.okCount++;
            Status.lastOkAt = System.currentTimeMillis();
            Status.lastResult = "Posição recebida pelo servidor";
            return true;
        } catch (ApiClient.HttpError e) {
            if (e.status >= 400 && e.status < 500) {
                Status.errorCount++;
                Status.lastResult = "Servidor recusou: " + e.getMessage();
                return true; // não adianta guardar na fila
            }
            markOffline(e);
            return false;
        } catch (Exception e) {
            markOffline(e);
            return false;
        }
    }

    private void markOffline(Exception e) {
        Status.serverOnline = false;
        Status.errorCount++;
        String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        Status.lastResult = "Sem conexão com o servidor (" + msg + ")";
    }

    private void enqueue(JSONObject payload) {
        while (queue.size() >= Config.MAX_OFFLINE_QUEUE) queue.pollFirst();
        queue.addLast(payload);
    }

    private void loadQueue() {
        try {
            JSONArray arr = new JSONArray(prefs.offlineQueue());
            for (int i = 0; i < arr.length(); i++) queue.addLast(arr.getJSONObject(i));
        } catch (Exception ignored) {
        }
        Status.queueSize = queue.size();
    }

    private void saveQueue() {
        JSONArray arr = new JSONArray();
        for (JSONObject o : queue) arr.put(o);
        prefs.setOfflineQueue(arr.toString());
    }

    private JSONObject buildPayload(Location l) {
        JSONObject o = new JSONObject();
        try {
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
            iso.setTimeZone(TimeZone.getTimeZone("UTC"));
            o.put("deviceId", prefs.deviceId());
            o.put("petName", prefs.petName());
            o.put("lat", l.getLatitude());
            o.put("lng", l.getLongitude());
            if (l.hasAccuracy()) o.put("accuracy", l.getAccuracy());
            if (l.hasSpeed()) o.put("speed", l.getSpeed());
            int battery = batteryLevel();
            if (battery >= 0) o.put("battery", battery);
            o.put("capturedAt", iso.format(new Date(l.getTime())));
        } catch (Exception ignored) {
        }
        return o;
    }

    private int batteryLevel() {
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
        return bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
    }

    // ---------------------------------------------------------------- Cerca (casa)

    /** Mesma regra do backend: sai com raio + margem, volta com distância <= raio. */
    private void checkGeofence(Location l) {
        if (!prefs.hasHome()) {
            Status.homeDistance = -1;
            return;
        }
        float distance = Geo.distance(prefs.homeLat(), prefs.homeLng(), l.getLatitude(), l.getLongitude());
        Status.homeDistance = distance;

        int radius = prefs.homeRadius();
        int state = prefs.geoState();
        int newState = Geo.nextState(state, distance, radius, l);

        long now = System.currentTimeMillis();
        if (newState != state) {
            prefs.setGeoState(newState);
            if (newState == Prefs.STATE_OUTSIDE) {
                lastOutsideAlertAt = now;
                showAlert(NOTIF_ALERT, prefs.petName() + " saiu de casa!",
                        prefs.petName() + " está a " + Math.round(distance) + " m de casa (limite de " + radius + " m).",
                        true);
            } else if (state == Prefs.STATE_OUTSIDE) {
                showAlert(NOTIF_ALERT, prefs.petName() + " voltou para casa",
                        prefs.petName() + " está de volta dentro da área de casa.", false);
            }
        } else if (newState == Prefs.STATE_OUTSIDE && now - lastOutsideAlertAt >= Config.OUTSIDE_REMINDER_MS) {
            lastOutsideAlertAt = now;
            showAlert(NOTIF_ALERT, prefs.petName() + " continua fora de casa",
                    "Agora a " + Math.round(distance) + " m de casa.", true);
        }
    }

    /** Áreas de perigo: avisa ao ENTRAR (o contrário da casa). */
    private void checkDangerZones(Location l) {
        List<DangerZone> zones = prefs.dangerZones();
        Status.dangerDistances.keySet().retainAll(idsOf(zones));
        long now = System.currentTimeMillis();
        String pet = prefs.petName();

        for (DangerZone z : zones) {
            float distance = Geo.distance(z.lat, z.lng, l.getLatitude(), l.getLongitude());
            Status.dangerDistances.put(z.id, distance);
            int state = prefs.dangerState(z.id);
            int newState = Geo.nextState(state, distance, z.radiusM, l);
            int notifId = NOTIF_DANGER_BASE + (int) z.id;

            if (newState != state) {
                prefs.setDangerState(z.id, newState);
                if (newState == Prefs.STATE_INSIDE) {
                    lastDangerAlertAt.put(z.id, now);
                    showAlert(notifId, pet + " entrou em área de perigo!",
                            pet + " está em \"" + z.name + "\" (raio de " + z.radiusM + " m).", true);
                } else if (state == Prefs.STATE_INSIDE) {
                    showAlert(notifId, pet + " saiu da área de perigo",
                            pet + " se afastou de \"" + z.name + "\".", false);
                }
            } else if (newState == Prefs.STATE_INSIDE) {
                Long last = lastDangerAlertAt.get(z.id);
                if (last == null || now - last >= Config.OUTSIDE_REMINDER_MS) {
                    lastDangerAlertAt.put(z.id, now);
                    showAlert(notifId, pet + " continua em área de perigo",
                            pet + " ainda está em \"" + z.name + "\".", true);
                }
            }
        }
    }

    private static java.util.Set<Long> idsOf(List<DangerZone> zones) {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (DangerZone z : zones) ids.add(z.id);
        return ids;
    }

    /** Nome da área de perigo em que o pet está agora (ou null). */
    private String currentDangerZoneName() {
        for (DangerZone z : prefs.dangerZones()) {
            if (prefs.dangerState(z.id) == Prefs.STATE_INSIDE) return z.name;
        }
        return null;
    }

    // ---------------------------------------------------------------- Notificações

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel tracking = new NotificationChannel(CHANNEL_TRACKING, "Rastreamento ativo",
                NotificationManager.IMPORTANCE_LOW);
        tracking.setDescription("Mostra que o celular está enviando a localização do pet");
        notificationManager.createNotificationChannel(tracking);

        NotificationChannel alerts = new NotificationChannel(CHANNEL_ALERTS, "Pet saiu de casa",
                NotificationManager.IMPORTANCE_HIGH);
        alerts.setDescription("Avisa quando o pet sai ou volta da área de casa");
        alerts.enableVibration(true);
        alerts.setVibrationPattern(new long[]{0, 600, 250, 600, 250, 600});
        notificationManager.createNotificationChannel(alerts);
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getActivity(this, 0, i, flags);
    }

    @SuppressWarnings("deprecation")
    private Notification.Builder builder(String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, channel) : new Notification.Builder(this);
    }

    private String trackingText() {
        StringBuilder sb = new StringBuilder();
        String danger = currentDangerZoneName();
        if (danger != null) {
            sb.append("EM ÁREA DE PERIGO: ").append(danger);
        } else if (!prefs.hasHome()) {
            sb.append("Casa não definida");
        } else if (prefs.geoState() == Prefs.STATE_OUTSIDE) {
            sb.append("FORA DE CASA");
            if (Status.homeDistance >= 0) sb.append(" (").append(Math.round(Status.homeDistance)).append(" m)");
        } else if (prefs.geoState() == Prefs.STATE_INSIDE) {
            sb.append("Em casa");
        } else {
            sb.append("Aguardando GPS");
        }
        sb.append(" · ");
        if (Boolean.FALSE.equals(Status.serverOnline)) {
            sb.append("sem conexão");
            if (Status.queueSize > 0) sb.append(", ").append(Status.queueSize).append(" na fila");
        } else {
            sb.append("enviando a cada ").append(intervalSec()).append(" s");
        }
        return sb.toString();
    }

    private Notification buildTrackingNotification() {
        return builder(CHANNEL_TRACKING)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setContentTitle("Localizador Pet ativo — " + prefs.petName())
                .setContentText(trackingText())
                .setContentIntent(openAppIntent())
                .setOngoing(true)
                .build();
    }

    private void updateTrackingNotification() {
        if (Status.running) notificationManager.notify(NOTIF_TRACKING, buildTrackingNotification());
    }

    @SuppressWarnings("deprecation")
    private void showAlert(int notificationId, String title, String text, boolean urgent) {
        Notification.Builder b = builder(CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_paw)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setColor(urgent ? 0xFFE11D48 : 0xFF059669);
        if (Build.VERSION.SDK_INT < 26) {
            b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        }
        notificationManager.notify(notificationId, b.build());
    }

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dogtracker:gps");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }
}
