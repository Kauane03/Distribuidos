import mqtt, { type MqttClient } from "mqtt";

/**
 * Serviço MQTT Otimizado:
 * A ingestão pesada de telemetria foi migrada para o Middleware InterSCity.
 * O MQTT é mantido apenas como canal de controle leve para comandos e configurações remotas.
 */
/** Tópico usado para repassar eventos WebSocket entre as réplicas do backend. */
const CLUSTER_EVENTS_TOPIC = "pettracker/cluster/events";

type ClusterEventHandler = (event: string, data: unknown) => void;

class MqttService {
  private client: MqttClient | null = null;
  private isConnected = false;
  /** Identifica esta réplica para ignorar as próprias mensagens no tópico de cluster. */
  public readonly instanceId = `${process.env.HOSTNAME || "backend"}-${process.pid}-${Math.random().toString(16).substring(2, 8)}`;
  private clusterHandlers: ClusterEventHandler[] = [];

  public connect() {
    const brokerUrl = process.env.MQTT_BROKER_URL || "mqtt://localhost:1883";
    const clientId = `${process.env.MQTT_CLIENT_ID || "pet-tracker-backend"}_${Math.random().toString(16).substring(2, 8)}`;

    console.log(`[MQTT] Conectando ao broker leve em ${brokerUrl}...`);

    this.client = mqtt.connect(brokerUrl, {
      clientId,
      clean: true,
      connectTimeout: 5000,
      reconnectPeriod: 5000,
      username: process.env.MQTT_USERNAME || undefined,
      password: process.env.MQTT_PASSWORD || undefined,
    });

    this.client.on("connect", () => {
      this.isConnected = true;
      console.log(`[MQTT] Conectado ao broker para controle de comandos (ingestão delegada ao InterSCity).`);
      this.client?.subscribe(CLUSTER_EVENTS_TOPIC, { qos: 1 });
    });

    this.client.on("message", (topic, raw) => {
      if (topic !== CLUSTER_EVENTS_TOPIC) return;
      try {
        const msg = JSON.parse(raw.toString()) as { origin: string; event: string; data: unknown };
        if (msg.origin === this.instanceId) return;
        for (const handler of this.clusterHandlers) handler(msg.event, msg.data);
      } catch {
        // Ignora mensagens malformadas
      }
    });

    this.client.on("error", (err) => {
      console.warn("[MQTT] Alerta de conexão com broker MQTT:", err.message);
    });

    this.client.on("close", () => {
      this.isConnected = false;
    });
  }

  /** Registra quem recebe eventos publicados por outras réplicas. */
  public onClusterEvent(handler: ClusterEventHandler) {
    this.clusterHandlers.push(handler);
  }

  /** Publica um evento para as demais réplicas (sem broker, fica só na réplica local). */
  public publishClusterEvent(event: string, data: unknown) {
    if (!this.client || !this.isConnected) return;
    const payload = JSON.stringify({ origin: this.instanceId, event, data });
    this.client.publish(CLUSTER_EVENTS_TOPIC, payload, { qos: 1 }, (err) => {
      if (err) console.warn("[MQTT] Falha ao repassar evento ao cluster:", err.message);
    });
  }

  public publishConfig(stickRef: string, configPayload: any): Promise<void> {
    return new Promise((resolve, reject) => {
      if (!this.client || !this.isConnected) {
        return resolve(); // Não bloqueia se broker offline
      }

      const topic = `pawsition/sticks/${stickRef}/config`;
      const payloadStr = JSON.stringify(configPayload);

      this.client.publish(topic, payloadStr, { qos: 1 }, (err) => {
        if (err) return reject(err);
        resolve();
      });
    });
  }

  public publishCommand(trackerRef: string, commandPayload: any): Promise<void> {
    return new Promise((resolve, reject) => {
      if (!this.client || !this.isConnected) {
        return resolve();
      }

      const topic = `pawsition/trackers/${trackerRef}/command`;
      const payloadStr = JSON.stringify(commandPayload);

      this.client.publish(topic, payloadStr, { qos: 1 }, (err) => {
        if (err) return reject(err);
        resolve();
      });
    });
  }

  public getStatus() {
    return {
      connected: this.isConnected,
      broker: process.env.MQTT_BROKER_URL || "mqtt://localhost:1883",
      role: "command-control-only (telemetry delegated to InterSCity)",
    };
  }
}

export const mqttService = new MqttService();
