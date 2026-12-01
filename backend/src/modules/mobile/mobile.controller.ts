import type { ResultSetHeader } from "mysql2";
import { and, desc, eq, isNull, like } from "drizzle-orm";
import { db, pool } from "../../infrastructure/database/index.js";
import {
  deviceEvents,
  geofences,
  pets,
  petTrackers,
  rastreios,
  trackers,
} from "../../infrastructure/database/schema.js";
import { calculateDistanceMeters } from "../../infrastructure/mqtt/helpers.js";
import { clusterBroadcast } from "../../infrastructure/websocket/cluster.js";
import { nextInsideState } from "./geo-rules.js";
import {
  emitDangerAlert,
  evaluateDangerZones,
  type DangerTransition,
  type DangerZoneView,
} from "./danger-zone.service.js";

/** Prefixo dos trackers que são celulares rodando o app Localizador Pet. */
export const MOBILE_TRACKER_PREFIX = "APP-";

/** Distância mínima (m) para gravar um novo ponto no histórico; abaixo disso só atualiza o horário. */
const MIN_MOVE_TO_STORE_M = 3;

export type GeofenceTransition = "EXIT" | "RETURN" | null;

export interface MobileDevice {
  trackerId: number;
  trackerRef: string;
  petId: number;
  petNome: string;
  petFoto: string | null;
}

export interface GeofenceView {
  trackerRef: string;
  petId: number;
  petNome: string;
  lat: number;
  lng: number;
  radiusM: number;
  isInside: boolean | null;
  lastDistanceM: number | null;
  updatedAt: string;
}

export function toTrackerRef(deviceId: string): string {
  return MOBILE_TRACKER_PREFIX + deviceId.trim().toUpperCase();
}

function accuracyToQuality(accuracy?: number | null): "Excelente" | "Bom" | "Fraco" {
  if (accuracy === undefined || accuracy === null) return "Bom";
  if (accuracy <= 15) return "Excelente";
  if (accuracy <= 50) return "Bom";
  return "Fraco";
}

/**
 * Garante que o celular exista como tracker e esteja vinculado a um pet.
 * Na primeira conexão cria o tracker APP-<ID> e um pet com o nome informado.
 */
export async function ensureMobileDevice(deviceId: string, petName?: string): Promise<MobileDevice> {
  const trackerRef = toTrackerRef(deviceId);
  const now = new Date();

  let tracker = await db.query.trackers.findFirst({ where: eq(trackers.trackerRef, trackerRef) });
  if (!tracker) {
    try {
      await db.insert(trackers).values({ trackerRef, status: true, isOnline: true, lastSeen: now });
    } catch (err: any) {
      // Outra réplica pode ter criado o mesmo tracker ao mesmo tempo
      if (err?.code !== "ER_DUP_ENTRY") throw err;
    }
    tracker = await db.query.trackers.findFirst({ where: eq(trackers.trackerRef, trackerRef) });
  }
  if (!tracker) throw new Error(`Falha ao registrar o tracker ${trackerRef}`);

  const desiredName = petName?.trim() || `Pet ${deviceId.trim().toUpperCase()}`;

  let link = await db.query.petTrackers.findFirst({
    where: and(eq(petTrackers.trackerId, tracker.id), isNull(petTrackers.dataFim)),
    with: { pet: true },
  });

  if (!link || !link.pet) {
    const [newPet] = await db
      .insert(pets)
      .values({ nome: desiredName, raca: "Coleira via celular", status: true })
      .$returningId();
    await db.insert(petTrackers).values({ petId: newPet.id, trackerId: tracker.id, dataInicio: now });
    link = await db.query.petTrackers.findFirst({
      where: and(eq(petTrackers.trackerId, tracker.id), isNull(petTrackers.dataFim)),
      with: { pet: true },
    });
  } else if (petName?.trim() && link.pet.nome !== petName.trim()) {
    await db.update(pets).set({ nome: petName.trim() }).where(eq(pets.id, link.pet.id));
    link.pet.nome = petName.trim();
  }

  if (!link?.pet) throw new Error(`Falha ao vincular pet ao tracker ${trackerRef}`);

  return {
    trackerId: tracker.id,
    trackerRef,
    petId: link.pet.id,
    petNome: link.pet.nome,
    petFoto: link.pet.pathFoto,
  };
}

function toGeofenceView(
  g: typeof geofences.$inferSelect,
  device: Pick<MobileDevice, "trackerRef" | "petId" | "petNome">
): GeofenceView {
  return {
    trackerRef: device.trackerRef,
    petId: device.petId,
    petNome: device.petNome,
    lat: Number(g.centerLat),
    lng: Number(g.centerLng),
    radiusM: g.radiusM,
    isInside: g.isInside,
    lastDistanceM: g.lastDistanceM !== null ? Number(g.lastDistanceM) : null,
    updatedAt: g.updatedAt.toISOString(),
  };
}

export async function getGeofence(deviceId: string, petName?: string): Promise<GeofenceView | null> {
  const device = await ensureMobileDevice(deviceId, petName);
  const g = await db.query.geofences.findFirst({ where: eq(geofences.trackerId, device.trackerId) });
  return g ? toGeofenceView(g, device) : null;
}

export async function setGeofence(
  deviceId: string,
  data: { lat: number; lng: number; radiusM: number; petName?: string }
): Promise<GeofenceView> {
  const device = await ensureMobileDevice(deviceId, data.petName);
  const values = {
    centerLat: String(data.lat),
    centerLng: String(data.lng),
    radiusM: Math.round(data.radiusM),
    // A casa mudou: o estado volta a ser desconhecido e a próxima posição recalcula
    isInside: null,
    lastDistanceM: null,
  };

  await db
    .insert(geofences)
    .values({ trackerId: device.trackerId, ...values })
    .onDuplicateKeyUpdate({ set: values });

  const g = await db.query.geofences.findFirst({ where: eq(geofences.trackerId, device.trackerId) });
  if (!g) throw new Error("Falha ao salvar a cerca");

  const view = toGeofenceView(g, device);
  clusterBroadcast("GEOFENCE_UPDATE", view);
  return view;
}

export async function deleteGeofence(deviceId: string): Promise<boolean> {
  const device = await ensureMobileDevice(deviceId);
  const [res] = await pool.execute<ResultSetHeader>("DELETE FROM geofences WHERE tracker_id = ?", [
    device.trackerId,
  ]);
  if (res.affectedRows > 0) {
    clusterBroadcast("GEOFENCE_REMOVED", { trackerRef: device.trackerRef, petId: device.petId });
    return true;
  }
  return false;
}

export async function listGeofences(): Promise<GeofenceView[]> {
  const all = await db.query.geofences.findMany({ with: { tracker: true } });
  if (all.length === 0) return [];

  const links = await db.query.petTrackers.findMany({
    where: isNull(petTrackers.dataFim),
    with: { pet: true },
  });
  const petByTracker = new Map(links.map((l) => [l.trackerId, l.pet]));

  return all.flatMap((g) => {
    const pet = petByTracker.get(g.trackerId);
    if (!pet || !g.tracker) return [];
    return [toGeofenceView(g, { trackerRef: g.tracker.trackerRef, petId: pet.id, petNome: pet.nome })];
  });
}

/**
 * Avalia a posição contra a cerca e grava a transição de forma atômica:
 * o UPDATE só afeta a linha se o estado mudou, então apenas uma réplica
 * dispara o alerta mesmo com requisições concorrentes.
 */
async function evaluateGeofence(
  device: MobileDevice,
  lat: number,
  lng: number,
  accuracy: number | undefined
): Promise<{ geofence: GeofenceView | null; transition: GeofenceTransition }> {
  const g = await db.query.geofences.findFirst({ where: eq(geofences.trackerId, device.trackerId) });
  if (!g) return { geofence: null, transition: null };

  const distance = calculateDistanceMeters(Number(g.centerLat), Number(g.centerLng), lat, lng);
  const roundedDistance = Math.round(distance * 10) / 10;

  const newState = nextInsideState(g.isInside, distance, g.radiusM, accuracy);

  let transition: GeofenceTransition = null;
  if (newState !== null && newState !== g.isInside) {
    const [res] = await pool.execute<ResultSetHeader>(
      `UPDATE geofences
          SET is_inside = ?, last_distance_m = ?, last_transition_at = NOW()
        WHERE id = ? AND (is_inside IS NULL OR is_inside <> ?)`,
      [newState ? 1 : 0, roundedDistance, g.id, newState ? 1 : 0]
    );
    if (res.affectedRows === 1) {
      // Primeira leitura dentro de casa não é "voltou"; primeira leitura fora já é alerta
      if (!newState) transition = "EXIT";
      else if (g.isInside === false) transition = "RETURN";
    }
  } else {
    await pool.execute("UPDATE geofences SET last_distance_m = ? WHERE id = ?", [roundedDistance, g.id]);
  }

  return {
    geofence: {
      ...toGeofenceView(g, device),
      isInside: newState,
      lastDistanceM: roundedDistance,
    },
    transition,
  };
}

async function emitGeofenceAlert(
  device: MobileDevice,
  transition: Exclude<GeofenceTransition, null>,
  geofence: GeofenceView,
  lat: number,
  lng: number
) {
  const distance = Math.round(geofence.lastDistanceM ?? 0);
  const isExit = transition === "EXIT";
  const title = isExit ? `${device.petNome} saiu de casa!` : `${device.petNome} voltou para casa`;
  const message = isExit
    ? `${device.petNome} está a ${distance} m de casa (limite de ${geofence.radiusM} m).`
    : `${device.petNome} está de volta dentro da área de casa.`;
  const now = new Date();
  const payload = {
    type: isExit ? "GEOFENCE_EXIT" : "GEOFENCE_RETURN",
    petId: device.petId,
    petNome: device.petNome,
    lat,
    lng,
    distanceM: distance,
    radiusM: geofence.radiusM,
  };
  const topic = `geofence/${device.trackerRef}/${isExit ? "exit" : "return"}`;

  await db.insert(deviceEvents).values({
    deviceType: "tracker",
    deviceRef: device.trackerRef,
    eventType: "alert",
    topic,
    payload: JSON.stringify(payload),
    createdAt: now,
  });

  clusterBroadcast("ALERT", {
    type: payload.type,
    severity: isExit ? "danger" : "info",
    title,
    message,
    deviceRef: device.trackerRef,
    petId: device.petId,
    lat,
    lng,
    timestamp: now.toISOString(),
  });

  clusterBroadcast("DEVICE_EVENT", {
    deviceRef: device.trackerRef,
    messageType: "alert",
    topic,
    payload: { t_id: device.trackerRef, ...payload },
    receivedAt: now.toISOString(),
  });
}

export interface MobileLocationInput {
  deviceId: string;
  petName?: string;
  lat: number;
  lng: number;
  accuracy?: number;
  speed?: number;
  battery?: number;
  capturedAt?: string;
}

export async function ingestMobileLocation(input: MobileLocationInput) {
  const device = await ensureMobileDevice(input.deviceId, input.petName);
  const now = new Date();

  // Pontos enviados da fila offline chegam com o horário real da leitura
  let capturedAt = now;
  if (input.capturedAt) {
    const parsed = new Date(input.capturedAt);
    if (!isNaN(parsed.getTime()) && parsed.getTime() <= now.getTime() + 60_000) capturedAt = parsed;
  }
  const isLive = now.getTime() - capturedAt.getTime() < 2 * 60_000;

  const battery =
    input.battery !== undefined && input.battery >= 0 ? Math.min(100, Math.round(input.battery)) : null;

  await db
    .update(trackers)
    .set({
      isOnline: true,
      lastSeen: now,
      ...(battery !== null ? { bateria: String(battery) } : {}),
    })
    .where(eq(trackers.id, device.trackerId));

  const last = await db.query.rastreios.findFirst({
    where: eq(rastreios.trackerId, device.trackerId),
    orderBy: [desc(rastreios.capturedAt)],
  });

  let moved = true;
  if (last && isLive) {
    const dist = calculateDistanceMeters(Number(last.lat), Number(last.long), input.lat, input.lng);
    if (dist < MIN_MOVE_TO_STORE_M) {
      moved = false;
      await db
        .update(rastreios)
        .set({ capturedAt, ...(battery !== null ? { bateriaTracker: String(battery) } : {}) })
        .where(eq(rastreios.id, last.id));
    }
  }

  if (moved) {
    await db.insert(rastreios).values({
      trackerId: device.trackerId,
      petId: device.petId,
      stickId: null,
      lat: String(input.lat),
      long: String(input.lng),
      rssi: null,
      bateriaTracker: battery !== null ? String(battery) : null,
      bateriaStick: null,
      capturedAt,
    });
  }

  // A fila offline pode mandar pontos antigos: só os recentes mexem na cerca e no mapa ao vivo
  let geofence: GeofenceView | null = null;
  let transition: GeofenceTransition = null;
  let dangerZones: DangerZoneView[] = [];
  let dangerTransitions: { zone: DangerZoneView; transition: DangerTransition }[] = [];
  if (isLive) {
    ({ geofence, transition } = await evaluateGeofence(device, input.lat, input.lng, input.accuracy));
    ({ zones: dangerZones, transitions: dangerTransitions } = await evaluateDangerZones(
      device,
      input.lat,
      input.lng,
      input.accuracy
    ));

    clusterBroadcast("LOCATION_UPDATE", {
      id: device.petId,
      petId: device.petId,
      petNome: device.petNome,
      petFoto: device.petFoto,
      raca: "Coleira via celular",
      trackerId: device.trackerId,
      trackerRef: device.trackerRef,
      stickId: null,
      stickRef: null,
      lat: input.lat,
      lng: input.lng,
      rssi: null,
      qualidadeSinal: accuracyToQuality(input.accuracy),
      bateriaTracker: battery,
      bateriaStick: null,
      capturedAt: capturedAt.toISOString(),
      isMoving: (input.speed ?? 0) > 0.5,
    });

    clusterBroadcast("DEVICE_STATUS", {
      deviceType: "tracker",
      deviceRef: device.trackerRef,
      isOnline: true,
      bateria: battery,
      lastSeen: now.toISOString(),
    });

    if (transition && geofence) {
      await emitGeofenceAlert(device, transition, geofence, input.lat, input.lng);
    }
    for (const t of dangerTransitions) {
      await emitDangerAlert(device, t.zone, t.transition, input.lat, input.lng);
    }
  }

  return {
    success: true,
    trackerRef: device.trackerRef,
    petId: device.petId,
    petNome: device.petNome,
    stored: moved,
    geofence,
    alert: transition,
    dangerZones,
    dangerAlerts: dangerTransitions.map((t) => ({ zoneId: t.zone.id, name: t.zone.name, transition: t.transition })),
  };
}

/** Última posição de cada celular, para mesclar com o cache do InterSCity no mapa. */
export async function getMobileLatestLocations() {
  const mobileTrackers = await db
    .select()
    .from(trackers)
    .where(like(trackers.trackerRef, `${MOBILE_TRACKER_PREFIX}%`));

  const result = [];
  for (const trk of mobileTrackers) {
    const last = await db.query.rastreios.findFirst({
      where: eq(rastreios.trackerId, trk.id),
      orderBy: [desc(rastreios.capturedAt)],
      with: { pet: true },
    });
    if (!last || !last.pet) continue;
    result.push({
      id: last.pet.id,
      petId: last.pet.id,
      petNome: last.pet.nome,
      petFoto: last.pet.pathFoto,
      raca: last.pet.raca,
      trackerId: trk.id,
      trackerRef: trk.trackerRef,
      stickId: null,
      stickRef: null,
      lat: Number(last.lat),
      lng: Number(last.long),
      rssi: null,
      qualidadeSinal: "Bom" as const,
      bateriaTracker: last.bateriaTracker ? Number(last.bateriaTracker) : null,
      bateriaStick: null,
      capturedAt: last.capturedAt.toISOString(),
      isMoving: false,
    });
  }
  return result;
}
