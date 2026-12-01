import {
  mysqlTable,
  int,
  varchar,
  date,
  boolean,
  decimal,
  timestamp,
  text,
} from "drizzle-orm/mysql-core";
import { relations } from "drizzle-orm";

export const pets = mysqlTable("pets", {
  id: int("id").primaryKey().autoincrement(),
  nome: varchar("nome", { length: 255 }).notNull(),
  raca: varchar("raca", { length: 255 }),
  dataNascimento: date("data_nascimento", { mode: "string" }),
  status: boolean("status").notNull().default(true),
  pathFoto: varchar("path_foto", { length: 500 }),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().onUpdateNow().notNull(),
});

export const sticks = mysqlTable("sticks", {
  id: int("id").primaryKey().autoincrement(),
  stickRef: varchar("stick_ref", { length: 100 }).notNull().unique(),
  status: boolean("status").notNull().default(true),
  bateria: decimal("bateria", { precision: 5, scale: 2 }),
  isOnline: boolean("is_online").notNull().default(false),
  lastSeen: timestamp("last_seen"),
  wifiSsid: varchar("wifi_ssid", { length: 255 }),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().onUpdateNow().notNull(),
});

export const trackers = mysqlTable("trackers", {
  id: int("id").primaryKey().autoincrement(),
  trackerRef: varchar("tracker_ref", { length: 100 }).notNull().unique(),
  status: boolean("status").notNull().default(true),
  bateria: decimal("bateria", { precision: 5, scale: 2 }),
  isOnline: boolean("is_online").notNull().default(false),
  lastSeen: timestamp("last_seen"),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().onUpdateNow().notNull(),
});

export const petTrackers = mysqlTable("pet_trackers", {
  id: int("id").primaryKey().autoincrement(),
  petId: int("pet_id").notNull().references(() => pets.id, { onDelete: "cascade" }),
  trackerId: int("tracker_id").notNull().references(() => trackers.id, { onDelete: "cascade" }),
  dataInicio: timestamp("data_inicio").defaultNow().notNull(),
  dataFim: timestamp("data_fim"),
});

export const rastreios = mysqlTable("rastreios", {
  id: int("id").primaryKey().autoincrement(),
  trackerId: int("tracker_id").notNull().references(() => trackers.id, { onDelete: "cascade" }),
  petId: int("pet_id").notNull().references(() => pets.id, { onDelete: "cascade" }),
  stickId: int("stick_id").references(() => sticks.id, { onDelete: "set null" }),
  lat: decimal("lat", { precision: 10, scale: 8 }).notNull(),
  long: decimal("long", { precision: 11, scale: 8 }).notNull(),
  rssi: decimal("rssi", { precision: 6, scale: 2 }),
  bateriaStick: decimal("bateria_stick", { precision: 5, scale: 2 }),
  bateriaTracker: decimal("bateria_tracker", { precision: 5, scale: 2 }),
  capturedAt: timestamp("captured_at").defaultNow().notNull(),
});

export const deviceEvents = mysqlTable("device_events", {
  id: int("id").primaryKey().autoincrement(),
  deviceType: varchar("device_type", { length: 50 }).notNull(), // 'tracker' | 'stick'
  deviceRef: varchar("device_ref", { length: 100 }).notNull(),
  eventType: varchar("event_type", { length: 50 }).notNull(), // 'telemetry' | 'status' | 'alert' | 'config'
  topic: varchar("topic", { length: 255 }).notNull(),
  payload: text("payload").notNull(),
  createdAt: timestamp("created_at").defaultNow().notNull(),
});

// Cerca virtual (área de casa) de um tracker. O estado dentro/fora fica no banco
// para que todas as réplicas do backend atrás do load balancer enxerguem o mesmo valor.
export const geofences = mysqlTable("geofences", {
  id: int("id").primaryKey().autoincrement(),
  trackerId: int("tracker_id")
    .notNull()
    .unique()
    .references(() => trackers.id, { onDelete: "cascade" }),
  centerLat: decimal("center_lat", { precision: 10, scale: 8 }).notNull(),
  centerLng: decimal("center_lng", { precision: 11, scale: 8 }).notNull(),
  radiusM: int("radius_m").notNull(),
  isInside: boolean("is_inside"),
  lastDistanceM: decimal("last_distance_m", { precision: 10, scale: 1 }),
  lastTransitionAt: timestamp("last_transition_at"),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().onUpdateNow().notNull(),
});

// Áreas de perigo: lugares onde o pet NÃO pode entrar (alerta ao entrar). Várias por tracker.
export const dangerZones = mysqlTable("danger_zones", {
  id: int("id").primaryKey().autoincrement(),
  trackerId: int("tracker_id")
    .notNull()
    .references(() => trackers.id, { onDelete: "cascade" }),
  name: varchar("name", { length: 80 }).notNull(),
  centerLat: decimal("center_lat", { precision: 10, scale: 8 }).notNull(),
  centerLng: decimal("center_lng", { precision: 11, scale: 8 }).notNull(),
  radiusM: int("radius_m").notNull(),
  isInside: boolean("is_inside"),
  lastDistanceM: decimal("last_distance_m", { precision: 10, scale: 1 }),
  lastTransitionAt: timestamp("last_transition_at"),
  createdAt: timestamp("created_at").defaultNow().notNull(),
  updatedAt: timestamp("updated_at").defaultNow().onUpdateNow().notNull(),
});

// Relationships
export const dangerZonesRelations = relations(dangerZones, ({ one }) => ({
  tracker: one(trackers, {
    fields: [dangerZones.trackerId],
    references: [trackers.id],
  }),
}));

export const geofencesRelations = relations(geofences, ({ one }) => ({
  tracker: one(trackers, {
    fields: [geofences.trackerId],
    references: [trackers.id],
  }),
}));

export const petsRelations = relations(pets, ({ many }) => ({
  petTrackers: many(petTrackers),
  rastreios: many(rastreios),
}));

export const trackersRelations = relations(trackers, ({ many }) => ({
  petTrackers: many(petTrackers),
  rastreios: many(rastreios),
}));

export const sticksRelations = relations(sticks, ({ many }) => ({
  rastreios: many(rastreios),
}));

export const petTrackersRelations = relations(petTrackers, ({ one }) => ({
  pet: one(pets, {
    fields: [petTrackers.petId],
    references: [pets.id],
  }),
  tracker: one(trackers, {
    fields: [petTrackers.trackerId],
    references: [trackers.id],
  }),
}));

export const rastreiosRelations = relations(rastreios, ({ one }) => ({
  pet: one(pets, {
    fields: [rastreios.petId],
    references: [pets.id],
  }),
  tracker: one(trackers, {
    fields: [rastreios.trackerId],
    references: [trackers.id],
  }),
  stick: one(sticks, {
    fields: [rastreios.stickId],
    references: [sticks.id],
  }),
}));
