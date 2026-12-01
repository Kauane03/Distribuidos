import { mqttService } from "../mqtt/index.js";
import { wsManager } from "./index.js";

/**
 * Broadcast para TODOS os painéis conectados ao cluster.
 * Cada painel mantém o WebSocket em uma única réplica (round robin do Nginx), então
 * eventos gerados por uma requisição HTTP (ex.: alerta de cerca vindo do celular)
 * precisam ser repassados às outras réplicas via MQTT.
 */
export function clusterBroadcast(event: string, data: unknown) {
  wsManager.broadcast(event, data);
  mqttService.publishClusterEvent(event, data);
}

/** Liga o recebimento: eventos de outras réplicas vão para os clientes desta réplica. */
export function startClusterRelay() {
  mqttService.onClusterEvent((event, data) => wsManager.broadcast(event, data));
}
