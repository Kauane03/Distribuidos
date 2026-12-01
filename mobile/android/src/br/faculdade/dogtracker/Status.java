package br.faculdade.dogtracker;

import android.location.Location;

/** Estado em memória compartilhado entre o serviço de rastreamento e as telas. */
final class Status {
    static volatile boolean running;
    /** null = ainda não tentou falar com o servidor. */
    static volatile Boolean serverOnline;
    static volatile String lastResult = "Ainda sem envios";
    static volatile long lastOkAt;
    static volatile int okCount;
    static volatile int errorCount;
    static volatile int queueSize;
    static volatile Location lastLocation;
    /** Distância até o centro da casa na última leitura (-1 = sem casa/sem leitura). */
    static volatile float homeDistance = -1;
    /** Distância até o centro de cada área de perigo na última leitura (id -> metros). */
    static final java.util.Map<Long, Float> dangerDistances = new java.util.concurrent.ConcurrentHashMap<>();

    private Status() {}
}
