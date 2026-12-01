# 📱 Localizador Pet (app Android)

O celular faz o papel da coleira: fica com o pet, lê o GPS e envia a posição para o servidor do Pet Tracker.
Na primeira abertura o app pede que você **marque no mapa onde é a sua casa** (centro + raio). Se o pet sair
dessa área, o app **avisa no celular** e o servidor **dispara um alerta no painel web**.
Você também pode cadastrar **áreas de perigo** (avenida, lagoa, obra...): lugares onde o pet não pode ir.
Se ele entrar numa delas, chega o mesmo tipo de aviso.

## O que o app faz

| Recurso | Como funciona |
|---|---|
| Servidor fixo | A URL fica embutida no APK (`Config.SERVER_URL`, padrão `http://187.53.113.161:8080`). Não há campo para digitar. |
| Sempre conectado | Serviço em primeiro plano com GPS. Reenvia a última posição a cada intervalo, mesmo parado, e retoma o rastreamento ao abrir o app. |
| Sem internet | As posições vão para uma fila (até 500, salva no celular) e são reenviadas em ordem quando a conexão volta. |
| Área de casa | Tela com mapa (Leaflet + OpenStreetMap): toque/arraste o pino 🏠 e ajuste o raio (20–1000 m). Fica salva no celular e no servidor. |
| Aviso de saída | Notificação de alta prioridade "Rex saiu de casa!", com repetição a cada 5 min enquanto estiver fora, e "voltou para casa" quando retorna. |
| Áreas de perigo | Até 20 por coleira, cada uma com nome e raio (10–500 m), marcadas no mesmo mapa (laranja). Aviso "Rex entrou em área de perigo!" ao entrar, lembrete a cada 5 min enquanto estiver dentro e aviso ao sair. Toque numa área na tela principal para editar ou excluir. Criar/editar/excluir exige conexão (o servidor guarda a lista); a checagem funciona offline com a cópia local. |
| Painel web | O backend grava o evento `alert` e envia `ALERT` via WebSocket. O mapa mostra a cerca em verde (em casa) ou vermelho (fora) e as áreas de perigo em laranja (vermelho forte quando o pet está dentro). |

Regra da cerca (igual no app e no backend, vale para a casa e para as áreas de perigo): **sai** quando a
distância passa de `raio + 15 m`; **entra/volta** quando fica `<= raio`. Na casa o alerta é ao sair; nas
áreas de perigo, ao entrar. Leituras com precisão pior que 100 m são ignoradas. Assim o GPS oscilando na borda não gera
uma enxurrada de alertas.

## Gerar o APK

Só precisa de Docker (o SDK Android roda dentro do container, sem Gradle):

```bash
cd mobile/android
./build.sh                                     # usa o servidor de Config.java
SERVER_URL=http://SEU_IP:8080 ./build.sh       # embute outro servidor
```

Saída: `mobile/android/dist/LocalizadorPet.apk`.

Na primeira execução é criada a chave de assinatura `keystore/localizadorpet.jks` (fora do git).
**Guarde esse arquivo**: sem ele o próximo APK não instala por cima do anterior.

> O APK antigo (`LocalizadorPet (1).apk`) foi assinado com outra chave. **Desinstale-o antes** de instalar este.

## Endpoints usados (backend)

| Método | Rota | Uso |
|---|---|---|
| `POST` | `/api/mobile/register` | Ao abrir o app: cria o tracker `APP-<ID>` + pet e devolve a casa salva |
| `POST` | `/api/mobile/location` | Posição (`deviceId, petName, lat, lng, accuracy, speed, battery, capturedAt`) |
| `GET/PUT/DELETE` | `/api/mobile/geofence/:deviceId` | Lê/salva/remove a área de casa (`lat, lng, radiusM`) |
| `GET` | `/api/geofences` | Cercas para o mapa do painel |
| `GET/POST` | `/api/mobile/danger-zones/:deviceId` | Lista/cria áreas de perigo (`name, lat, lng, radiusM`) |
| `PUT/DELETE` | `/api/mobile/danger-zones/:deviceId/:zoneId` | Altera/remove uma área (só a coleira dona) |
| `GET` | `/api/danger-zones` | Áreas de perigo para o mapa do painel |

O estado dentro/fora fica no MySQL e a transição é gravada com um `UPDATE ... WHERE is_inside <> ?` atômico.
Por isso só uma das réplicas dispara o alerta, mesmo com requisições simultâneas. O alerta é repassado às
demais réplicas pelo tópico MQTT `pettracker/cluster/events`, então todo painel conectado recebe o aviso,
seja qual for a réplica em que o WebSocket dele caiu.

## Estrutura

```
mobile/android/
├── AndroidManifest.xml
├── build.sh / Dockerfile        # build sem Gradle (aapt2 → javac → d8 → zipalign → apksigner)
├── res/                         # ícones e strings
├── web/home_map.html            # tela do mapa (casa/área de perigo; Leaflet embutido no build)
├── vendor/leaflet/              # Leaflet 1.9.4 (licença BSD-2)
└── src/br/faculdade/dogtracker/
    ├── MainActivity.java        # tela principal, pede a casa na primeira abertura
    ├── ZoneMapActivity.java     # WebView do mapa (casa ou área de perigo) + ponte JS ↔ GPS
    ├── TrackerService.java      # GPS, envio, fila offline, cercas e notificações
    ├── DangerZone.java / Geo.java  # modelo da área de perigo e regra de cerca
    ├── ApiClient.java           # HTTP/JSON
    ├── Prefs.java / Status.java / Config.java
```

## Dicas de uso

- Android 13+: aceite a permissão de **notificações**, senão o aviso de saída não aparece.
- Para não ser interrompido com a tela apagada: Configurações › Apps › Localizador Pet › Bateria › **Sem restrições**.
- Se o celular reiniciar, abra o app uma vez para retomar o rastreamento (o Android não permite iniciar o
  GPS em segundo plano sozinho sem a permissão de localização "o tempo todo").
