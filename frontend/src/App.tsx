import React, { useState, useEffect, useCallback } from "react";
import { Navbar } from "./components/Navbar";
import { Sidebar, type NavTab } from "./components/Sidebar";
import { AlertBanner } from "./components/AlertBanner";
import { DashboardView } from "./features/dashboard/DashboardView";
import { LiveMapView } from "./features/map/LiveMapView";
import { LivePetRouteView } from "./features/map/LivePetRouteView";
import { ClusterMonitorView } from "./features/servers/ClusterMonitorView";
import { PetsView } from "./features/pets/PetsView";
import { TrackersView } from "./features/trackers/TrackersView";
import { SticksView } from "./features/sticks/SticksView";
import { HistoryView } from "./features/history/HistoryView";
import { EventsView } from "./features/events/EventsView";

import { api } from "./services/api";
import { useWebSocket, wsClient } from "./services/websocket";
import type {
  Pet,
  Tracker,
  Stick,
  LocationPoint,
  DeviceEvent,
  DashboardStats,
  Geofence,
  DangerZone,
} from "./types";

export const App: React.FC = () => {
  const [currentTab, setCurrentTab] = useState<NavTab>("dashboard");
  const [focusedPetId, setFocusedPetId] = useState<number | undefined>(undefined);
  const [isLoading, setIsLoading] = useState(false);

  // Estados principais
  const [stats, setStats] = useState<DashboardStats | null>(null);
  const [pets, setPets] = useState<Pet[]>([]);
  const [trackers, setTrackers] = useState<Tracker[]>([]);
  const [availableTrackers, setAvailableTrackers] = useState<Tracker[]>([]);
  const [sticks, setSticks] = useState<Stick[]>([]);
  const [locations, setLocations] = useState<LocationPoint[]>([]);
  const [events, setEvents] = useState<DeviceEvent[]>([]);
  const [historyTrails, setHistoryTrails] = useState<Record<number, [number, number][]>>({});
  const [geofences, setGeofences] = useState<Geofence[]>([]);
  const [dangerZones, setDangerZones] = useState<DangerZone[]>([]);

  // WebSocket hook
  const {
    connected: wsConnected,
    lastEvent,
    alerts,
    dismissAlert,
  } = useWebSocket();

  // Carrega dados iniciais da API
  const loadAllData = useCallback(async () => {
    try {
      setIsLoading(true);
      const [statsData, petsData, trackersData, availTrackers, sticksData, locationsData, eventsData, geofencesData, dangerData] =
        await Promise.all([
          api.getDashboardStats().catch(() => null),
          api.getPets().catch(() => []),
          api.getTrackers().catch(() => []),
          api.getAvailableTrackers().catch(() => []),
          api.getSticks().catch(() => []),
          api.getLatestLocations().catch(() => []),
          api.getEvents(60).catch(() => []),
          api.getGeofences().catch(() => []),
          api.getDangerZones().catch(() => []),
        ]);

      if (statsData) setStats(statsData);
      setPets(petsData);
      setTrackers(trackersData);
      setAvailableTrackers(availTrackers);
      setSticks(sticksData);
      setLocations(locationsData);
      setEvents(eventsData);
      setGeofences(geofencesData);
      setDangerZones(dangerData);

      // Constrói trilhas iniciais a partir das localizações
      const initialTrails: Record<number, [number, number][]> = {};
      locationsData.forEach((loc) => {
        if (loc.petId) {
          initialTrails[loc.petId] = [[loc.lat, loc.lng]];
        }
      });
      setHistoryTrails(initialTrails);
    } catch (err) {
      console.error("Erro ao carregar dados iniciais:", err);
    } finally {
      setIsLoading(false);
    }
  }, []);

  useEffect(() => {
    loadAllData();
  }, [loadAllData]);

  // Cercas virtuais definidas/removidas pelo app do celular
  useEffect(() => {
    const unsubUpdate = wsClient.on("GEOFENCE_UPDATE", (g: Geofence) => {
      setGeofences((prev) => [g, ...prev.filter((x) => x.trackerRef !== g.trackerRef)]);
    });
    const unsubRemoved = wsClient.on("GEOFENCE_REMOVED", (d: { trackerRef: string }) => {
      setGeofences((prev) => prev.filter((x) => x.trackerRef !== d.trackerRef));
    });
    const unsubDangerUpdate = wsClient.on("DANGER_ZONE_UPDATE", (z: DangerZone) => {
      setDangerZones((prev) => [...prev.filter((x) => x.id !== z.id), z]);
    });
    const unsubDangerRemoved = wsClient.on("DANGER_ZONE_REMOVED", (d: { id: number }) => {
      setDangerZones((prev) => prev.filter((x) => x.id !== d.id));
    });
    const unsubAlert = wsClient.on("ALERT", (a: { type?: string; deviceRef?: string; zoneId?: number }) => {
      if (a.type === "DANGER_ENTER" || a.type === "DANGER_LEAVE") {
        const inside = a.type === "DANGER_ENTER";
        setDangerZones((prev) => prev.map((z) => (z.id === a.zoneId ? { ...z, isInside: inside } : z)));
        return;
      }
      if (a.type !== "GEOFENCE_EXIT" && a.type !== "GEOFENCE_RETURN") return;
      const inside = a.type === "GEOFENCE_RETURN";
      setGeofences((prev) =>
        prev.map((g) => (g.trackerRef === a.deviceRef ? { ...g, isInside: inside } : g))
      );
    });
    return () => {
      unsubUpdate();
      unsubRemoved();
      unsubDangerUpdate();
      unsubDangerRemoved();
      unsubAlert();
    };
  }, []);

  // Posições e status via WebSocket, aplicados em lotes a cada 500 ms.
  // São centenas de mensagens por segundo (1500 pets virtuais): um re-render por mensagem
  // travava o mapa e fazia atualizações (inclusive a do celular) se perderem.
  useEffect(() => {
    const pendingLocations = new Map<number, LocationPoint>();
    const pendingTrackerStatus = new Map<string, any>();
    const pendingStickStatus = new Map<string, any>();
    let receivedLocations = 0;

    const unsubLoc = wsClient.on("LOCATION_UPDATE", (loc: LocationPoint) => {
      if (!loc || loc.petId === undefined || loc.petId === null) return;
      receivedLocations++;
      pendingLocations.set(loc.petId, loc);
    });
    const unsubStatus = wsClient.on("DEVICE_STATUS", (st: any) => {
      if (!st?.deviceRef) return;
      if (st.deviceType === "tracker") pendingTrackerStatus.set(st.deviceRef, st);
      else if (st.deviceType === "stick") pendingStickStatus.set(st.deviceRef, st);
    });

    const flush = () => {
      if (pendingLocations.size > 0) {
        const batch = [...pendingLocations.values()];
        const count = receivedLocations;
        pendingLocations.clear();
        receivedLocations = 0;

        setLocations((prev) => {
          const ids = new Set(batch.map((l) => l.petId));
          return [...batch, ...prev.filter((l) => !ids.has(l.petId))];
        });
        setHistoryTrails((prev) => {
          const next = { ...prev };
          for (const l of batch) {
            const pid = l.petId as number;
            next[pid] = [[l.lat, l.lng] as [number, number], ...(prev[pid] || []).slice(0, 40)];
          }
          return next;
        });
        setStats((prev) =>
          prev
            ? { ...prev, telemetry: { ...prev.telemetry, totalLocations: prev.telemetry.totalLocations + count } }
            : null
        );
      }

      if (pendingTrackerStatus.size > 0) {
        const updates = new Map(pendingTrackerStatus);
        pendingTrackerStatus.clear();
        setTrackers((prev) =>
          prev.map((t) => {
            const st = updates.get(t.trackerRef);
            return st
              ? { ...t, isOnline: st.isOnline, bateria: st.bateria ?? t.bateria, lastSeen: st.lastSeen }
              : t;
          })
        );
      }

      if (pendingStickStatus.size > 0) {
        const updates = new Map(pendingStickStatus);
        pendingStickStatus.clear();
        setSticks((prev) =>
          prev.map((s) => {
            const st = updates.get(s.stickRef);
            return st
              ? {
                  ...s,
                  isOnline: st.isOnline,
                  bateria: st.bateria ?? s.bateria,
                  wifiSsid: st.wifiSsid || s.wifiSsid,
                  lastSeen: st.lastSeen,
                }
              : s;
          })
        );
      }
    };

    const timer = window.setInterval(flush, 500);
    return () => {
      window.clearInterval(timer);
      unsubLoc();
      unsubStatus();
    };
  }, []);

  // Trata novos eventos brutos no barramento MQTT
  useEffect(() => {
    if (!lastEvent) return;
    setEvents((prev) => [lastEvent, ...prev.slice(0, 99)]);
    setStats((prev) => {
      if (!prev) return null;
      return {
        ...prev,
        telemetry: {
          ...prev.telemetry,
          totalEvents: prev.telemetry.totalEvents + 1,
        },
      };
    });
  }, [lastEvent]);

  // CRUD Handlers
  const handleCreatePet = async (data: any) => {
    await api.createPet(data);
    await loadAllData();
  };

  const handleUpdatePet = async (id: number, data: any) => {
    await api.updatePet(id, data);
    await loadAllData();
  };

  const handleDeletePet = async (id: number) => {
    if (!window.confirm("Deseja realmente remover este pet?")) return;
    await api.deletePet(id);
    await loadAllData();
  };

  const handleUnlinkTracker = async (linkId: number) => {
    await api.unlinkPetTracker(linkId);
    await loadAllData();
  };

  const handleCreateTracker = async (data: { trackerRef: string }) => {
    await api.createTracker(data);
    await loadAllData();
  };

  const handleDeleteTracker = async (id: number) => {
    if (!window.confirm("Deseja realmente remover este tracker?")) return;
    await api.deleteTracker(id);
    await loadAllData();
  };

  const handleCreateStick = async (data: { stickRef: string; wifiSsid?: string }) => {
    await api.createStick(data);
    await loadAllData();
  };

  const handleDeleteStick = async (id: number) => {
    if (!window.confirm("Deseja realmente remover este stick gateway?")) return;
    await api.deleteStick(id);
    await loadAllData();
  };

  const handleConfigureWifi = async (id: number, config: { ssid: string; password?: string }) => {
    await api.configureStickWifi(id, config);
    await loadAllData();
  };

  const onlineTrackersCount = trackers.filter((t) => t.isOnline).length;

  return (
    <div className="flex flex-col h-screen overflow-hidden bg-slate-950 font-sans">
      {/* Top Navbar */}
      <Navbar stats={stats} wsConnected={wsConnected} />

      {/* Main Container */}
      <div className="flex flex-1 overflow-hidden">
        {/* Sidebar */}
        <Sidebar
          currentTab={currentTab}
          onSelectTab={setCurrentTab}
          onlineTrackersCount={onlineTrackersCount}
        />

        {/* Content Area */}
        <main className="flex-1 overflow-y-auto p-6 bg-slate-900/60">
          <div className="max-w-7xl mx-auto">
            {currentTab === "dashboard" && (
              <DashboardView
                stats={stats}
                locations={locations}
                recentEvents={events}
                onNavigateToMap={() => setCurrentTab("map")}
                onNavigateToPetRoute={(petId) => {
                  setFocusedPetId(petId);
                  setCurrentTab("pet-route");
                }}
                onRefresh={loadAllData}
                isLoading={isLoading}
              />
            )}

            {currentTab === "map" && (
              <LiveMapView
                locations={locations}
                historyTrails={historyTrails}
                geofences={geofences}
                dangerZones={dangerZones}
              />
            )}

            {currentTab === "servers" && <ClusterMonitorView />}

            {currentTab === "pet-route" && (
              <LivePetRouteView
                pets={pets}
                locations={locations}
                selectedPetId={focusedPetId}
                onSelectPet={setFocusedPetId}
              />
            )}

            {currentTab === "pets" && (
              <PetsView
                pets={pets}
                availableTrackers={availableTrackers}
                onCreatePet={handleCreatePet}
                onUpdatePet={handleUpdatePet}
                onDeletePet={handleDeletePet}
                onUnlinkTracker={handleUnlinkTracker}
                onNavigateToPetRoute={(petId) => {
                  setFocusedPetId(petId);
                  setCurrentTab("pet-route");
                }}
              />
            )}

            {currentTab === "trackers" && (
              <TrackersView
                trackers={trackers}
                onCreateTracker={handleCreateTracker}
                onDeleteTracker={handleDeleteTracker}
              />
            )}

            {currentTab === "sticks" && (
              <SticksView
                sticks={sticks}
                onCreateStick={handleCreateStick}
                onDeleteStick={handleDeleteStick}
                onConfigureWifi={handleConfigureWifi}
              />
            )}

            {currentTab === "history" && <HistoryView pets={pets} />}

            {currentTab === "events" && (
              <EventsView events={events} onRefresh={loadAllData} isLoading={isLoading} />
            )}
          </div>
        </main>
      </div>

      {/* Floating Alerts */}
      <AlertBanner alerts={alerts} onDismiss={dismissAlert} />
    </div>
  );
};
