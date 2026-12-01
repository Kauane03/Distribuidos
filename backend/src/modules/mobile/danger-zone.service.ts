import type { ResultSetHeader } from "mysql2";
import { and, asc, eq, isNull } from "drizzle-orm";
import { db, pool } from "../../infrastructure/database/index.js";
import { dangerZones, deviceEvents, petTrackers } from "../../infrastructure/database/schema.js";
import { calculateDistanceMeters } from "../../infrastructure/mqtt/helpers.js";
import { clusterBroadcast } from "../../infrastructure/websocket/cluster.js";
import { nextInsideState } from "./geo-rules.js";
import type { MobileDevice } from "./mobile.controller.js";

/** Limite de áreas de perigo por coleira. */
export const MAX_DANGER_ZONES_PER_DEVICE = 20;

export type DangerTransition = "ENTER" | "LEAVE";

export interface DangerZoneView {
  id: number;
  trackerRef: string;
  petId: number;
  petNome: string;
  name: string;
  lat: number;
  lng: number;
  radiusM: number;
  isInside: boolean | null;
  lastDistanceM: number | null;
  updatedAt: string;
}

export interface DangerZoneInput {
  name: string;
  lat: number;
  lng: number;
  radiusM: number;
}

export class DangerZoneLimitError extends Error {}

type Owner = Pick<MobileDevice, "trackerRef" | "petId" | "petNome">;

function toView(z: typeof dangerZones.$inferSelect, owner: Owner): DangerZoneView {
  return {
    id: z.id,
    trackerRef: owner.trackerRef,
    petId: owner.petId,
    petNome: owner.petNome,
    name: z.name,
    lat: Number(z.centerLat),
    lng: Number(z.centerLng),
    radiusM: z.radiusM,
    isInside: z.isInside,
    lastDistanceM: z.lastDistanceM !== null ? Number(z.lastDistanceM) : null,
    updatedAt: z.updatedAt.toISOString(),
  };
}

export async function listDeviceDangerZones(device: MobileDevice): Promise<DangerZoneView[]> {
  const zones = await db.query.dangerZones.findMany({
    where: eq(dangerZones.trackerId, device.trackerId),
    orderBy: [asc(dangerZones.id)],
  });
  return zones.map((z) => toView(z, device));
}

export async function createDangerZone(device: MobileDevice, input: DangerZoneInput): Promise<DangerZoneView> {
  const existing = await db.query.dangerZones.findMany({
    where: eq(dangerZones.trackerId, device.trackerId),
    columns: { id: true },
  });
  if (existing.length >= MAX_DANGER_ZONES_PER_DEVICE) {
    throw new DangerZoneLimitError(`Limite de ${MAX_DANGER_ZONES_PER_DEVICE} áreas de perigo por coleira`);
  }

  const [created] = await db
    .insert(dangerZones)
    .values({
      trackerId: device.trackerId,
      name: input.name,
      centerLat: String(input.lat),
      centerLng: String(input.lng),
      radiusM: Math.round(input.radiusM),
    })
    .$returningId();

  const zone = await db.query.dangerZones.findFirst({ where: eq(dangerZones.id, created.id) });
  if (!zone) throw new Error("Falha ao salvar a área de perigo");
  const view = toView(zone, device);
  clusterBroadcast("DANGER_ZONE_UPDATE", view);
  return view;
}

export async function updateDangerZone(
  device: MobileDevice,
  zoneId: number,
  input: DangerZoneInput
): Promise<DangerZoneView | null> {
  const where = and(eq(dangerZones.id, zoneId), eq(dangerZones.trackerId, device.trackerId));
  const zone = await db.query.dangerZones.findFirst({ where });
  if (!zone) return null;

  await db
    .update(dangerZones)
    .set({
      name: input.name,
      centerLat: String(input.lat),
      centerLng: String(input.lng),
      radiusM: Math.round(input.radiusM),
      // A área mudou: o estado é recalculado na próxima posição
      isInside: null,
      lastDistanceM: null,
    })
    .where(where);

  const updated = await db.query.dangerZones.findFirst({ where });
  if (!updated) return null;
  const view = toView(updated, device);
  clusterBroadcast("DANGER_ZONE_UPDATE", view);
  return view;
}

export async function deleteDangerZone(device: MobileDevice, zoneId: number): Promise<boolean> {
  const [res] = await pool.execute<ResultSetHeader>("DELETE FROM danger_zones WHERE id = ? AND tracker_id = ?", [
    zoneId,
    device.trackerId,
  ]);
  if (res.affectedRows === 0) return false;
  clusterBroadcast("DANGER_ZONE_REMOVED", { id: zoneId, trackerRef: device.trackerRef });
  return true;
}

/** Todas as áreas de perigo, para o mapa do painel web. */
export async function listAllDangerZones(): Promise<DangerZoneView[]> {
  const zones = await db.query.dangerZones.findMany({ with: { tracker: true }, orderBy: [asc(dangerZones.id)] });
  if (zones.length === 0) return [];
  const links = await db.query.petTrackers.findMany({ where: isNull(petTrackers.dataFim), with: { pet: true } });
  const petByTracker = new Map(links.map((l) => [l.trackerId, l.pet]));
  return zones.flatMap((z) => {
    const pet = petByTracker.get(z.trackerId);
    if (!pet || !z.tracker) return [];
    return [toView(z, { trackerRef: z.tracker.trackerRef, petId: pet.id, petNome: pet.nome })];
  });
}

/**
 * Avalia a posição contra cada área de perigo. Como na casa, a transição é gravada com um
 * UPDATE condicional: só a réplica que mudou o estado dispara o alerta.
 */
export async function evaluateDangerZones(
  device: MobileDevice,
  lat: number,
  lng: number,
  accuracy: number | undefined
): Promise<{ zones: DangerZoneView[]; transitions: { zone: DangerZoneView; transition: DangerTransition }[] }> {
  const zones = await db.query.dangerZones.findMany({ where: eq(dangerZones.trackerId, device.trackerId) });
  const views: DangerZoneView[] = [];
  const transitions: { zone: DangerZoneView; transition: DangerTransition }[] = [];

  for (const z of zones) {
    const distance = Math.round(calculateDistanceMeters(Number(z.centerLat), Number(z.centerLng), lat, lng) * 10) / 10;
    const newState = nextInsideState(z.isInside, distance, z.radiusM, accuracy);

    if (newState !== null && newState !== z.isInside) {
      const flag = newState ? 1 : 0;
      const [res] = await pool.execute<ResultSetHeader>(
        `UPDATE danger_zones
            SET is_inside = ?, last_distance_m = ?, last_transition_at = NOW()
          WHERE id = ? AND (is_inside IS NULL OR is_inside <> ?)`,
        [flag, distance, z.id, flag]
      );
      const view = { ...toView(z, device), isInside: newState, lastDistanceM: distance };
      // Primeira leitura fora não é "saiu"; primeira leitura dentro já é alerta
      if (res.affectedRows === 1) {
        if (newState) transitions.push({ zone: view, transition: "ENTER" });
        else if (z.isInside === true) transitions.push({ zone: view, transition: "LEAVE" });
      }
      views.push(view);
    } else {
      await pool.execute("UPDATE danger_zones SET last_distance_m = ? WHERE id = ?", [distance, z.id]);
      views.push({ ...toView(z, device), lastDistanceM: distance });
    }
  }

  return { zones: views, transitions };
}

export async function emitDangerAlert(
  device: MobileDevice,
  zone: DangerZoneView,
  transition: DangerTransition,
  lat: number,
  lng: number
) {
  const entered = transition === "ENTER";
  const now = new Date();
  const type = entered ? "DANGER_ENTER" : "DANGER_LEAVE";
  const title = entered
    ? `${device.petNome} entrou em área de perigo!`
    : `${device.petNome} saiu da área de perigo`;
  const message = entered
    ? `${device.petNome} está em "${zone.name}" (raio de ${zone.radiusM} m).`
    : `${device.petNome} se afastou de "${zone.name}".`;
  const payload = {
    type,
    zoneId: zone.id,
    zoneName: zone.name,
    petId: device.petId,
    petNome: device.petNome,
    lat,
    lng,
    distanceM: Math.round(zone.lastDistanceM ?? 0),
    radiusM: zone.radiusM,
  };
  const topic = `danger/${device.trackerRef}/${zone.id}/${entered ? "enter" : "leave"}`;

  await db.insert(deviceEvents).values({
    deviceType: "tracker",
    deviceRef: device.trackerRef,
    eventType: "alert",
    topic,
    payload: JSON.stringify(payload),
    createdAt: now,
  });

  clusterBroadcast("ALERT", {
    type,
    severity: entered ? "danger" : "info",
    title,
    message,
    deviceRef: device.trackerRef,
    petId: device.petId,
    zoneId: zone.id,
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
