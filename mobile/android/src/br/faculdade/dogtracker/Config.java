package br.faculdade.dogtracker;

/** Configuração fixa do app. O build.sh pode trocar SERVER_URL (variável de ambiente SERVER_URL). */
final class Config {
    /** Endereço do servidor (nginx do frontend, que repassa /api ao load balancer). */
    static final String SERVER_URL = "http://187.53.113.161:8080";

    /** Raio padrão sugerido para a casa, em metros. */
    static final int DEFAULT_RADIUS_M = 100;
    static final int MIN_RADIUS_M = 20;
    static final int MAX_RADIUS_M = 1000;

    /** Áreas de perigo: raio padrão e limites (o backend aceita de 10 m a 2 km). */
    static final int DANGER_DEFAULT_RADIUS_M = 50;
    static final int DANGER_MIN_RADIUS_M = 10;
    static final int DANGER_MAX_RADIUS_M = 500;

    /** Margem extra para considerar que saiu (mesma regra do backend). */
    static final int EXIT_HYSTERESIS_M = 15;

    /** Leituras de GPS com precisão pior que isso não mudam o estado dentro/fora. */
    static final int MAX_ACCURACY_FOR_GEOFENCE_M = 100;

    /** Enquanto estiver fora de casa, repete o aviso a cada X ms. */
    static final long OUTSIDE_REMINDER_MS = 5 * 60 * 1000L;

    /** Posições guardadas enquanto o servidor estiver inacessível. */
    static final int MAX_OFFLINE_QUEUE = 500;

    static final int DEFAULT_INTERVAL_SEC = 10;
    static final int MIN_INTERVAL_SEC = 5;
    static final int MAX_INTERVAL_SEC = 600;

    private Config() {}

    /** Host:porta para exibir na tela. */
    static String serverLabel() {
        return SERVER_URL.replaceFirst("^https?://", "").replaceAll("/+$", "");
    }
}
