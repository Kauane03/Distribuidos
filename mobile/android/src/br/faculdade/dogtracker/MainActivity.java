package br.faculdade.dogtracker;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/** Tela principal: identifica a coleira, mostra a conexão com o servidor e a situação da casa. */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 10;
    private static final int REQ_HOME = 20;
    private static final int REQ_DANGER = 30;

    private static final int PURPLE = 0xFF7C3AED;
    private static final int PURPLE_DARK = 0xFF4C1D95;
    private static final int GREEN = 0xFF059669;
    private static final int RED = 0xFFE11D48;
    private static final int ORANGE = 0xFFD97706;
    private static final int GRAY = 0xFF6B7280;
    private static final int DANGER_SOFT = 0xFFFFEDD5;
    private static final int DANGER_DARK = 0xFF9A3412;

    private Prefs prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView statusBadge, serverText, serverDetail, homeText, positionText;
    private Button toggleButton, homeButton;
    private LinearLayout dangerList;
    /** null = lista ainda não desenhada (força o primeiro desenho, inclusive vazia). */
    private String dangerListSignature = null;
    private EditText deviceInput, petInput, intervalInput;

    private boolean pendingStart;
    /** Pergunta da casa aparece uma vez por abertura do app, até a casa ser definida. */
    private boolean homePromptShown;

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        if (Build.VERSION.SDK_INT >= 21) getWindow().setStatusBarColor(PURPLE_DARK);
        setContentView(buildUi());
        requestMissingPermissions(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresher);
        registerWithServer();
        // "Sempre conectado": se estava rastreando e o serviço morreu, retoma ao abrir o app
        if (prefs.tracking() && !Status.running && hasLocationPermission()) startTrackingService();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refresher);
        super.onPause();
    }

    // ---------------------------------------------------------------- Servidor

    /** Avisa o servidor que o app abriu e recupera a casa salva lá (ex.: após reinstalar). */
    private void registerWithServer() {
        final String deviceId = prefs.deviceId();
        final String petName = prefs.petName();
        ApiClient.EXECUTOR.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject body = new JSONObject().put("deviceId", deviceId).put("petName", petName);
                    JSONObject data = ApiClient.request("POST", "/api/mobile/register", body).optJSONObject("data");
                    Status.serverOnline = true;
                    JSONObject g = data != null ? data.optJSONObject("geofence") : null;
                    if (!prefs.hasHome() && g != null) {
                        prefs.setHome(g.getDouble("lat"), g.getDouble("lng"), g.getInt("radiusM"), true);
                    } else if (prefs.hasHome() && !prefs.homeSynced()) {
                        ApiClient.pushHome(prefs);
                    }
                    JSONArray zones = data != null ? data.optJSONArray("dangerZones") : null;
                    if (zones != null) prefs.setDangerZones(zones);
                } catch (Exception e) {
                    Status.serverOnline = false;
                    Status.lastResult = "Sem conexão com o servidor (" + e.getMessage() + ")";
                }
                handler.post(new Runnable() {
                    @Override public void run() {
                        refresh();
                        maybeAskForHome();
                    }
                });
            }
        });
    }

    private void maybeAskForHome() {
        if (prefs.hasHome() || homePromptShown || isFinishing()) return;
        homePromptShown = true;
        new AlertDialog.Builder(this)
                .setTitle("Onde é a casa de " + prefs.petName() + "?")
                .setMessage("Marque no mapa a área da sua casa. Quando " + prefs.petName()
                        + " sair dela, o app manda um aviso para você e para o painel web.")
                .setPositiveButton("Definir agora", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { openHomeScreen(); }
                })
                .setNegativeButton("Depois", null)
                .show();
    }

    private void openHomeScreen() {
        startActivityForResult(ZoneMapActivity.homeIntent(this), REQ_HOME);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_HOME && resultCode == RESULT_OK) {
            refresh();
            if (!Status.running) startTracking();
        } else if (requestCode == REQ_DANGER && resultCode == RESULT_OK) {
            refresh();
        }
    }

    // ---------------------------------------------------------------- Rastreamento

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMissingPermissions(boolean forStart) {
        List<String> missing = new ArrayList<>();
        if (!hasLocationPermission()) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            pendingStart = forStart;
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != REQ_PERMISSIONS) return;
        if (!hasLocationPermission()) {
            Toast.makeText(this, "Sem a permissão de localização o app não consegue rastrear o pet",
                    Toast.LENGTH_LONG).show();
        } else if (pendingStart) {
            startTracking();
        }
        pendingStart = false;
    }

    private boolean saveForm() {
        String deviceId = deviceInput.getText().toString().trim();
        String petName = petInput.getText().toString().trim();
        if (!deviceId.matches("[A-Za-z0-9_-]{1,40}")) {
            deviceInput.setError("Use letras, números, - ou _ (até 40)");
            return false;
        }
        if (petName.isEmpty()) {
            petInput.setError("Informe o nome do pet");
            return false;
        }
        int interval;
        try {
            interval = Integer.parseInt(intervalInput.getText().toString().trim());
        } catch (NumberFormatException e) {
            interval = Config.DEFAULT_INTERVAL_SEC;
        }
        interval = Math.max(Config.MIN_INTERVAL_SEC, Math.min(Config.MAX_INTERVAL_SEC, interval));
        intervalInput.setText(String.valueOf(interval));
        prefs.saveIdentity(deviceId, petName, interval);
        return true;
    }

    private void startTracking() {
        if (!saveForm()) return;
        if (!hasLocationPermission()) {
            requestMissingPermissions(true);
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            new AlertDialog.Builder(this)
                    .setTitle("Localização desligada")
                    .setMessage("Ative a localização do celular para rastrear o pet.")
                    .setPositiveButton("Abrir configurações", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int w) {
                            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                        }
                    })
                    .setNegativeButton("Cancelar", null)
                    .show();
            return;
        }
        prefs.setTracking(true);
        startTrackingService();
        registerWithServer();
        Toast.makeText(this, "Rastreamento iniciado", Toast.LENGTH_SHORT).show();
    }

    private void startTrackingService() {
        Intent i = new Intent(this, TrackerService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    private void stopTracking() {
        prefs.setTracking(false);
        startService(new Intent(this, TrackerService.class).setAction(TrackerService.ACTION_STOP));
    }

    // ---------------------------------------------------------------- Atualização da tela

    private void refresh() {
        boolean running = Status.running;
        statusBadge.setText(running ? "● Rastreando" : "● Parado");
        statusBadge.setBackground(rounded(running ? GREEN : GRAY, 50));
        toggleButton.setText(running ? "Parar rastreamento" : "Iniciar rastreamento");
        toggleButton.setBackground(rounded(running ? RED : PURPLE, 14));
        deviceInput.setEnabled(!running);
        petInput.setEnabled(!running);
        intervalInput.setEnabled(!running);

        // Servidor
        Boolean online = Status.serverOnline;
        if (online == null) {
            serverText.setText("○ Conectando a " + Config.serverLabel() + "...");
            serverText.setTextColor(ORANGE);
        } else if (online) {
            serverText.setText("● Conectado a " + Config.serverLabel());
            serverText.setTextColor(GREEN);
        } else {
            serverText.setText("● Sem conexão com " + Config.serverLabel());
            serverText.setTextColor(RED);
        }
        StringBuilder detail = new StringBuilder();
        if (Status.lastOkAt > 0) {
            detail.append("Último envio: ")
                    .append(new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date(Status.lastOkAt)))
                    .append("\n");
        }
        detail.append("Envios: ").append(Status.okCount).append(" ok / ").append(Status.errorCount).append(" erro(s)");
        if (Status.queueSize > 0) {
            detail.append("\n").append(Status.queueSize).append(" posição(ões) guardada(s) para reenviar");
        }
        detail.append("\n").append(Status.lastResult);
        serverDetail.setText(detail.toString());

        // Casa
        if (!prefs.hasHome()) {
            homeText.setText("Casa ainda não definida.\nMarque a área da casa para receber avisos quando "
                    + prefs.petName() + " sair.");
            homeText.setTextColor(ORANGE);
            homeButton.setText("Definir onde é minha casa");
        } else {
            String state;
            int color;
            int geo = prefs.geoState();
            if (geo == Prefs.STATE_OUTSIDE) {
                state = "🚨 " + prefs.petName() + " está FORA de casa";
                color = RED;
            } else if (geo == Prefs.STATE_INSIDE) {
                state = "🏠 " + prefs.petName() + " está em casa";
                color = GREEN;
            } else {
                state = "Aguardando posição do GPS";
                color = GRAY;
            }
            StringBuilder sb = new StringBuilder(state).append("\nRaio de ").append(prefs.homeRadius()).append(" m");
            if (Status.homeDistance >= 0) {
                sb.append(" · ").append(Math.round(Status.homeDistance)).append(" m do centro");
            }
            if (!prefs.homeSynced()) sb.append("\n(ainda não enviada ao servidor)");
            homeText.setText(sb.toString());
            homeText.setTextColor(color);
            homeButton.setText("Alterar área da casa");
        }

        refreshDangerZones();

        // Posição
        Location l = Status.lastLocation;
        if (l == null) {
            positionText.setText(running ? "Aguardando sinal do GPS..." : "Inicie o rastreamento para ver a posição");
        } else {
            positionText.setText(String.format(Locale.US, "%.6f, %.6f\nPrecisão: %.0f m (%s)",
                    l.getLatitude(), l.getLongitude(), l.getAccuracy(), l.getProvider()));
        }
    }

    // ---------------------------------------------------------------- Áreas de perigo

    /** Recria a lista só quando algo muda (nome, raio, estado ou distância arredondada). */
    private void refreshDangerZones() {
        List<DangerZone> zones = prefs.dangerZones();
        StringBuilder sig = new StringBuilder();
        for (DangerZone z : zones) {
            Float d = Status.dangerDistances.get(z.id);
            sig.append(z.id).append(z.name).append(z.radiusM).append(prefs.dangerState(z.id))
                    .append(d == null ? -1 : Math.round(d / 5f)).append('|');
        }
        if (sig.toString().equals(dangerListSignature)) return;
        dangerListSignature = sig.toString();
        dangerList.removeAllViews();

        if (zones.isEmpty()) {
            TextView empty = text(dangerList, 14, GRAY);
            empty.setText("Nenhuma área cadastrada. Marque lugares onde " + prefs.petName()
                    + " não pode ir (avenida, lagoa, obra...) e receba um aviso se ele entrar.");
            return;
        }
        for (final DangerZone z : zones) {
            boolean inside = prefs.dangerState(z.id) == Prefs.STATE_INSIDE;
            Float d = Status.dangerDistances.get(z.id);
            TextView row = new TextView(this);
            StringBuilder t = new StringBuilder(inside ? "🚨 " : "⚠️ ").append(z.name)
                    .append("\nRaio de ").append(z.radiusM).append(" m");
            if (inside) t.append(" · ").append(prefs.petName()).append(" está DENTRO!");
            else if (d != null) t.append(" · ").append(prefs.petName()).append(" a ").append(Math.round(d)).append(" m");
            row.setText(t.toString());
            row.setTextSize(15);
            row.setTextColor(inside ? RED : 0xFF111827);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(rounded(inside ? 0xFFFFE4E6 : DANGER_SOFT, 10));
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showDangerZoneOptions(z); }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.setMargins(0, dp(8), 0, 0);
            dangerList.addView(row, lp);
        }
    }

    private void showDangerZoneOptions(final DangerZone z) {
        new AlertDialog.Builder(this)
                .setTitle("⚠️ " + z.name)
                .setItems(new String[]{"Editar no mapa", "Excluir área"}, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            startActivityForResult(ZoneMapActivity.editDangerIntent(MainActivity.this, z), REQ_DANGER);
                        } else {
                            confirmDeleteDangerZone(z);
                        }
                    }
                })
                .setNegativeButton("Fechar", null)
                .show();
    }

    private void confirmDeleteDangerZone(final DangerZone z) {
        new AlertDialog.Builder(this)
                .setTitle("Excluir \"" + z.name + "\"?")
                .setMessage("Você deixará de receber avisos para esta área.")
                .setPositiveButton("Excluir", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        ApiClient.EXECUTOR.execute(new Runnable() {
                            @Override public void run() {
                                String msg;
                                try {
                                    ApiClient.deleteDangerZone(prefs, z.id);
                                    msg = "Área \"" + z.name + "\" excluída";
                                } catch (Exception e) {
                                    android.util.Log.w("LocalizadorPet", "Falha ao excluir área de perigo", e);
                                    msg = e instanceof ApiClient.HttpError
                                            ? "O servidor recusou: " + e.getMessage()
                                            : "Sem conexão com o servidor. Tente de novo.";
                                }
                                final String toast = msg;
                                handler.post(new Runnable() {
                                    @Override public void run() {
                                        Toast.makeText(MainActivity.this, toast, Toast.LENGTH_SHORT).show();
                                        refresh();
                                    }
                                });
                            }
                        });
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    // ---------------------------------------------------------------- Montagem da UI

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout card(LinearLayout parent, String title) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(rounded(Color.WHITE, 16));
        if (Build.VERSION.SDK_INT >= 21) c.setElevation(dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 0, 0, dp(12));
        parent.addView(c, lp);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(12);
        t.setAllCaps(true);
        t.setTextColor(PURPLE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        c.addView(t);
        return c;
    }

    private TextView text(LinearLayout parent, float size, int color) {
        TextView t = new TextView(this);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setPadding(0, dp(6), 0, 0);
        parent.addView(t);
        return t;
    }

    private Button button(LinearLayout parent, String label, int bg, int fg, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(rounded(bg, 14));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(50));
        lp.setMargins(0, dp(10), 0, 0);
        parent.addView(b, lp);
        return b;
    }

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        TextView l = text(parent, 13, GRAY);
        l.setText(label);
        l.setPadding(0, dp(10), 0, 0);
        EditText e = new EditText(this);
        e.setText(value);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setTextSize(16);
        parent.addView(e, new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFFF4F1FB);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root);

        // Cabeçalho
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(PURPLE_DARK);
        header.setPadding(dp(18), dp(18), dp(18), dp(18));
        TextView title = new TextView(this);
        title.setText("🐶 Localizador Pet");
        title.setTextColor(Color.WHITE);
        title.setTextSize(21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        statusBadge = new TextView(this);
        statusBadge.setTextColor(Color.WHITE);
        statusBadge.setTextSize(13);
        statusBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        header.addView(statusBadge);
        root.addView(header);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(14), dp(14), dp(24));
        root.addView(body);

        TextView intro = text(body, 13, GRAY);
        intro.setText("Este celular funciona como a coleira: fica com o pet e envia a localização para o servidor.");
        intro.setPadding(dp(2), 0, dp(2), dp(12));

        // Casa
        LinearLayout home = card(body, "Área de casa");
        homeText = text(home, 15, GRAY);
        homeButton = button(home, "", 0xFFEDE9FE, PURPLE_DARK, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (saveForm()) openHomeScreen();
            }
        });

        // Áreas de perigo
        LinearLayout danger = card(body, "Áreas de perigo");
        dangerList = new LinearLayout(this);
        dangerList.setOrientation(LinearLayout.VERTICAL);
        danger.addView(dangerList);
        button(danger, "+ Adicionar área de perigo", DANGER_SOFT, DANGER_DARK, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!saveForm()) return;
                if (prefs.dangerZones().size() >= 20) {
                    Toast.makeText(MainActivity.this, "Limite de 20 áreas de perigo", Toast.LENGTH_SHORT).show();
                    return;
                }
                startActivityForResult(ZoneMapActivity.newDangerIntent(MainActivity.this), REQ_DANGER);
            }
        });

        // Servidor
        LinearLayout server = card(body, "Servidor");
        serverText = text(server, 15, GRAY);
        serverText.setTypeface(Typeface.DEFAULT_BOLD);
        serverDetail = text(server, 13, GRAY);
        button(server, "Abrir painel web", 0xFFEDE9FE, PURPLE_DARK, new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Config.SERVER_URL)));
            }
        });

        // Posição
        LinearLayout pos = card(body, "Posição atual");
        positionText = text(pos, 15, 0xFF111827);
        button(pos, "Ver posição no mapa", 0xFFEDE9FE, PURPLE_DARK, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Location l = Status.lastLocation;
                if (l == null) {
                    Toast.makeText(MainActivity.this, "Ainda sem localização", Toast.LENGTH_SHORT).show();
                    return;
                }
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(String.format(Locale.US,
                        "https://www.google.com/maps/search/?api=1&query=%.6f,%.6f", l.getLatitude(), l.getLongitude()))));
            }
        });

        // Coleira
        LinearLayout collar = card(body, "Coleira");
        deviceInput = field(collar, "Identificador da coleira", prefs.deviceId(), InputType.TYPE_CLASS_TEXT);
        petInput = field(collar, "Nome do pet", prefs.petName(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        intervalInput = field(collar, "Intervalo de envio (segundos)", String.valueOf(prefs.intervalSec()),
                InputType.TYPE_CLASS_NUMBER);

        toggleButton = button(body, "", PURPLE, Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (Status.running) stopTracking();
                else startTracking();
                handler.postDelayed(new Runnable() {
                    @Override public void run() { refresh(); }
                }, 300);
            }
        });
        ((LinearLayout.LayoutParams) toggleButton.getLayoutParams()).height = dp(56);

        TextView tip = text(body, 12, GRAY);
        tip.setText("Dica: o envio continua com a tela apagada. Se parar sozinho, vá em Configurações > Apps > "
                + "Localizador Pet > Bateria e escolha \"Sem restrições\".");
        tip.setPadding(dp(2), dp(14), dp(2), 0);

        refreshSafe();
        return scroll;
    }

    private void refreshSafe() {
        handler.post(new Runnable() {
            @Override public void run() { refresh(); }
        });
    }
}
