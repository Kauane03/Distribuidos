import type { FastifyPluginAsync } from "fastify";
import { z } from "zod";
import {
  deleteGeofence,
  ensureMobileDevice,
  getGeofence,
  ingestMobileLocation,
  listGeofences,
  setGeofence,
} from "./mobile.controller.js";
import {
  createDangerZone,
  DangerZoneLimitError,
  deleteDangerZone,
  listAllDangerZones,
  listDeviceDangerZones,
  updateDangerZone,
} from "./danger-zone.service.js";

// Identificador digitado no app (vira o tracker APP-<ID>)
const deviceIdSchema = z
  .string()
  .trim()
  .min(1, "deviceId é obrigatório")
  .max(40)
  .regex(/^[A-Za-z0-9_-]+$/, "Use apenas letras, números, - e _");

const petNameSchema = z.string().trim().max(100).optional();
const latSchema = z.number().min(-90).max(90);
const lngSchema = z.number().min(-180).max(180);

const dangerZoneSchema = z.object({
  name: z.string().trim().min(1, "Dê um nome para a área").max(80),
  lat: latSchema,
  lng: lngSchema,
  radiusM: z.number().min(10, "Raio mínimo de 10 m").max(2000, "Raio máximo de 2 km"),
});

const zoneIdSchema = z.coerce.number().int().positive();

const registerSchema = z.object({ deviceId: deviceIdSchema, petName: petNameSchema });

const locationSchema = z.object({
  deviceId: deviceIdSchema,
  petName: petNameSchema,
  lat: latSchema,
  lng: lngSchema,
  accuracy: z.number().min(0).optional(),
  speed: z.number().min(0).optional(),
  battery: z.number().min(-1).max(100).optional(),
  capturedAt: z.string().optional(),
});

const geofenceSchema = z.object({
  lat: latSchema,
  lng: lngSchema,
  radiusM: z.number().min(20, "Raio mínimo de 20 m").max(5000, "Raio máximo de 5 km"),
  petName: petNameSchema,
});

export const mobileRoutes: FastifyPluginAsync = async (fastify) => {
  // App abriu: registra o celular como coleira e devolve a cerca salva (se houver)
  fastify.post("/mobile/register", async (request, reply) => {
    const parse = registerSchema.safeParse(request.body);
    if (!parse.success) {
      return reply.status(400).send({ success: false, errors: parse.error.format() });
    }
    const device = await ensureMobileDevice(parse.data.deviceId, parse.data.petName);
    const geofence = await getGeofence(parse.data.deviceId);
    const dangerZones = await listDeviceDangerZones(device);
    return reply.send({ success: true, data: { ...device, geofence, dangerZones } });
  });

  fastify.post("/mobile/location", async (request, reply) => {
    const parse = locationSchema.safeParse(request.body);
    if (!parse.success) {
      return reply.status(400).send({ success: false, errors: parse.error.format() });
    }
    const data = await ingestMobileLocation(parse.data);
    return reply.send({ success: true, data });
  });

  fastify.get("/mobile/geofence/:deviceId", async (request, reply) => {
    const parse = deviceIdSchema.safeParse((request.params as { deviceId: string }).deviceId);
    if (!parse.success) {
      return reply.status(400).send({ success: false, errors: parse.error.format() });
    }
    const data = await getGeofence(parse.data);
    return reply.send({ success: true, data });
  });

  fastify.put("/mobile/geofence/:deviceId", async (request, reply) => {
    const id = deviceIdSchema.safeParse((request.params as { deviceId: string }).deviceId);
    const body = geofenceSchema.safeParse(request.body);
    if (!id.success || !body.success) {
      return reply.status(400).send({
        success: false,
        errors: { deviceId: id.error?.format(), body: body.error?.format() },
      });
    }
    const data = await setGeofence(id.data, body.data);
    return reply.send({ success: true, data });
  });

  fastify.delete("/mobile/geofence/:deviceId", async (request, reply) => {
    const parse = deviceIdSchema.safeParse((request.params as { deviceId: string }).deviceId);
    if (!parse.success) {
      return reply.status(400).send({ success: false, errors: parse.error.format() });
    }
    const removed = await deleteGeofence(parse.data);
    if (!removed) {
      return reply.status(404).send({ success: false, message: "Nenhuma cerca cadastrada" });
    }
    return reply.send({ success: true, message: "Cerca removida" });
  });

  // ---- Áreas de perigo (onde o pet não pode entrar) ----
  fastify.get("/mobile/danger-zones/:deviceId", async (request, reply) => {
    const id = deviceIdSchema.safeParse((request.params as { deviceId: string }).deviceId);
    if (!id.success) return reply.status(400).send({ success: false, errors: id.error.format() });
    const device = await ensureMobileDevice(id.data);
    return reply.send({ success: true, data: await listDeviceDangerZones(device) });
  });

  fastify.post("/mobile/danger-zones/:deviceId", async (request, reply) => {
    const id = deviceIdSchema.safeParse((request.params as { deviceId: string }).deviceId);
    const body = dangerZoneSchema.safeParse(request.body);
    if (!id.success || !body.success) {
      return reply.status(400).send({
        success: false,
        errors: { deviceId: id.error?.format(), body: body.error?.format() },
      });
    }
    try {
      const device = await ensureMobileDevice(id.data);
      return reply.status(201).send({ success: true, data: await createDangerZone(device, body.data) });
    } catch (err) {
      if (err instanceof DangerZoneLimitError) {
        return reply.status(400).send({ success: false, message: err.message });
      }
      throw err;
    }
  });

  fastify.put("/mobile/danger-zones/:deviceId/:zoneId", async (request, reply) => {
    const params = request.params as { deviceId: string; zoneId: string };
    const id = deviceIdSchema.safeParse(params.deviceId);
    const zoneId = zoneIdSchema.safeParse(params.zoneId);
    const body = dangerZoneSchema.safeParse(request.body);
    if (!id.success || !zoneId.success || !body.success) {
      return reply.status(400).send({ success: false, errors: { body: body.error?.format() } });
    }
    const device = await ensureMobileDevice(id.data);
    const updated = await updateDangerZone(device, zoneId.data, body.data);
    if (!updated) return reply.status(404).send({ success: false, message: "Área de perigo não encontrada" });
    return reply.send({ success: true, data: updated });
  });

  fastify.delete("/mobile/danger-zones/:deviceId/:zoneId", async (request, reply) => {
    const params = request.params as { deviceId: string; zoneId: string };
    const id = deviceIdSchema.safeParse(params.deviceId);
    const zoneId = zoneIdSchema.safeParse(params.zoneId);
    if (!id.success || !zoneId.success) return reply.status(400).send({ success: false });
    const device = await ensureMobileDevice(id.data);
    const removed = await deleteDangerZone(device, zoneId.data);
    if (!removed) return reply.status(404).send({ success: false, message: "Área de perigo não encontrada" });
    return reply.send({ success: true, message: "Área de perigo removida" });
  });

  fastify.get("/danger-zones", async (_request, reply) => {
    return reply.send({ success: true, data: await listAllDangerZones() });
  });

  // Lista de cercas para o mapa do painel web
  fastify.get("/geofences", async (_request, reply) => {
    const data = await listGeofences();
    return reply.send({ success: true, data });
  });
};
