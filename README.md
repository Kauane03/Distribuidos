# 🐾 Pet Tracker - Sistema Distribuído para Monitoramento e Rastreamento de Pets

**Universidade Federal do Maranhão (UFMA)**  
**Disciplina:** Sistemas Distribuídos  
**Projeto Prático:** Sistema IoT Distribuído com Middleware InterSCity, Balanceamento de Carga Nginx e Teste de Carga para 1.500 Pets Virtuais por São Luís

---

## 1. 📌 Contexto e Objetivos

O **Pet Tracker** é uma solução distribuída para rastreamento inteligente de pets em escala urbana.

Originalmente estruturado sobre um backend monolítico, o sistema foi refatorado e expandido para adotar padrões avançados da computação distribuída e Internet das Coisas (IoT):
- **Middleware para Cidades Inteligentes (InterSCity):** A ingestão de telemetria massiva foi desacoplada do backend de aplicação e delegada ao **InterSCity Data Collector** (`/collector/resources/{uuid}/data`), com catálogo centralizado no **Resource Catalog** (`/catalog/resources`).
- **Escalabilidade Horizontal (Cluster Backend):** O backend Node.js (Fastify) opera com múltiplas réplicas concorrentes (`--scale backend=3`) sem colisão de portas.
- **Balanceamento de Carga (Load Balancer Nginx):** Um proxy reverso Nginx distribui as requisições HTTP e as conexões bidirecionais persistentes **WebSocket (RFC 6455)** usando o algoritmo **Round Robin**.
- **Teste de Carga com 1.500 Pets Virtuais:** Um orquestrador em Python simula 1.500 coleiras rastreadoras (`TRK_VIRTUAL_001` a `1500`) distribuídas por 30 bairros de São Luís, gerando telemetria periódica contínua via HTTP POST para o InterSCity.
- **Sincronização em Tempo Real (Push vs Polling):** O cluster Fastify executa rotinas otimizadas de consulta em lote (< 2ms) e propaga as coordenadas diretamente aos clientes via WebSocket.

---

## 2. 🏛️ Arquitetura da Solução Distribuída

> 📊 **Documentação Visual Completa:** Para visualizar todos os fluxogramas em detalhes (visão geral, fluxo de ingestão, teste de 1 milhão de requisições, máquina de estados e topologia Docker), consulte o arquivo dedicado:  
> 👉 [**FLUXOGRAMA.md**](file:///home/yuri/Documentos/UFMA/Kauane/projeto-final/Distribuidos/FLUXOGRAMA.md)

```
+---------------------------------------------------------------------------------------------------+
|                            NÓS DE BORDA (IoT) - TESTE DE CARGA                                    |
|   500 Simuladores Python de Pets Virtuais (TRK_VIRTUAL_001 a 500) + Gateways Sticks               |
+---------------------------------------------------------------------------------------------------+
                                            │
                               HTTP POST Telemetria (/collector/resources/{uuid}/data)
                                            ▼
+---------------------------------------------------------------------------------------------------+
|                                 MIDDLEWARE INTERSCITY                                             |
|  - Resource Catalog: Cadastro e metadados dos 500 recursos IoT (/catalog/resources)               |
|  - Data Collector: Ingestão de telemetria e consulta da última medição (.../data/last)           |
+---------------------------------------------------------------------------------------------------+
                                            │
                               HTTP GET Polling Otimizado (.../data/last)
                                            ▼
+---------------------------------------------------------------------------------------------------+
|                                LOAD BALANCER NGINX                                                |
|  - Algoritmo Round Robin (balanceamento de requisições HTTP)                                      |
|  - Suporte a WebSocket (Upgrade de conexão, proxy_read_timeout 3600s)                             |
+---------------------------------------------------------------------------------------------------+
                                   │                   │
                     HTTP REST / WS│                   │HTTP REST / WS
                                   ▼                   ▼
                     +-----------------------+   +-----------------------+
                     |   Backend Instância 1 |   |   Backend Instância 2 |  ... (Escala Horizontal)
                     |   (Node.js + Fastify) |   |   (Node.js + Fastify) |
                     +-----------+-----------+   +-----------+-----------+
                                 │                           │
                                 +-------------+-------------+
                                               │
                                 WebSocket Push (/ws) & HTTP
                                               ▼
+---------------------------------------------------------------------------------------------------+
|                                     CLIENTES FRONTEND                                             |
|  Painel Administrativo React + Leaflet (Mapa dinâmico com 500 pets ao vivo)                       |
+---------------------------------------------------------------------------------------------------+
```

---

## 3. ⚙️ Componentes do Sistema

1. **Middleware InterSCity (Porta 8000):**
   - **Resource Catalog (`/catalog/resources`):** Provê cadastro e metadados (capacidades: localização, bateria, rssi, velocidade).
   - **Data Collector (`/collector/resources/{uuid}/data`):** Ponto único de ingestão de telemetria IoT.
   - **Consulta de Último Dado (`/collector/resources/{uuid}/data/last`):** Permite recuperação otimizada de estado sem consultas complexas a bancos de séries temporais.

2. **Load Balancer Nginx (Porta 3000):**
   - Atua como gateway de entrada único para clientes e frontend.
   - Distribui o tráfego de forma equitativa (Round Robin) entre as instâncias do cluster Fastify.
   - Realiza upgrade transparente de protocolo para conexões **WebSocket**, mantendo canais persistentes ativos com timeouts estendidos.

3. **Backend Node.js + Fastify + TypeScript:**
   - Stateless e preparado para replicação horizontal (`--scale backend=3`).
   - Rotina modular de sincronização assíncrona com o InterSCity.
   - Hub de WebSocket com broadcast de eventos de localização e alertas de bateria crítica (< 15%).

4. **Simuladores de Dispositivos (Python 3):**
   - Suíte de teste de carga capaz de instanciar 500 coleiras com movimentação física simulada no campus da UFMA (São Luís).
   - Envio HTTP concorrente com reaproveitamento de conexões TCP via `requests.Session`.

5. **Painel Web (React + TypeScript + Vite + Tailwind + Leaflet - Porta 80 / 5173):**
   - Mapa dinâmico mostrando as posições dos animais e telemetria em tempo real.
   - Comunicação 100% orientada a eventos através do canal WebSocket.
   - Desenha a área de casa de cada pet rastreado pelo celular (verde = em casa, vermelho = fora) e as áreas de perigo (laranja; vermelho quando o pet está dentro), e exibe os alertas.

6. **App Android "Localizador Pet" ([mobile/android](mobile/android/README.md)):**
   - O celular funciona como coleira: envia o GPS para `/api/mobile/location` no servidor fixo embutido no APK, com fila offline.
   - Na primeira abertura pede para marcar no mapa a **área de casa**. Se o pet sair, o app notifica no celular e o backend envia um `ALERT` para todos os painéis.
   - **Áreas de perigo** (avenida, lagoa, obra...): círculos onde o pet não pode entrar. Ao entrar, mesmo fluxo de alerta (celular + painel), e o mapa do painel as desenha em laranja/vermelho.
   - O estado dentro/fora fica no MySQL (transição atômica, um único alerta mesmo com várias réplicas) e o alerta é repassado entre as réplicas via MQTT (`pettracker/cluster/events`).
   - Build sem Gradle, via Docker: `cd mobile/android && ./build.sh` gera `dist/LocalizadorPet.apk`.

---

## 4. 🚀 Como Executar o Projeto

### Pré-requisitos
- **Docker** e **Docker Compose** instalados (ou Python 3.10+ e Node.js v20+ para execução local).

---

### Opção 1: Execução com a Plataforma Oficial InterSCity (Microsserviços Oficiais)

Para rodar a **stack oficial completa da Plataforma InterSCity** (Kong API Gateway, Resource Cataloguer, Data Collector, MongoDB, PostgreSQL e RabbitMQ):

```bash
cd Distribuidos

# Sobe os microsserviços oficiais do InterSCity e o cluster Pet Tracker:
./start.sh official
```

Ou gerenciando os containers manualmente:
```bash
# 1. Inicia a stack oficial do InterSCity
docker compose -f docker-compose.interscity.yml up -d

# 2. Inicia o cluster do Pet Tracker escalado com 3 réplicas
docker compose up --build --scale backend=3
```

---

### Opção 2: Execução com Escalabilidade Horizontal via Docker (Modo Integrado)

O script unificado `start.sh` facilita a execução e orquestração do cluster:

```bash
# 1. Entre no diretório do projeto
cd Distribuidos

# 2. Inicie o sistema com 3 réplicas do backend balanceadas pelo Nginx:
./start.sh scale 3

# 3. Inspecione o status dos nós e métricas a qualquer momento:
./start.sh status
```

Caso prefira usar o Docker Compose diretamente:
```bash
docker compose up -d --scale backend=3
```

Ao finalizar a inicialização:
- **Painel Administrativo Web:** [http://localhost](http://localhost) (ou [http://localhost:5173](http://localhost:5173))
- **Load Balancer Nginx:** [http://localhost:3000](http://localhost:3000)
- **Middleware InterSCity:** [http://localhost:8000](http://localhost:8000)
- **Status do Cluster e Réplicas:** [http://localhost:3000/health](http://localhost:3000/health)

---

### Opção 3: Execução do Teste de Carga com 1.500 Pets

O teste de carga pode ser executado em duas etapas simples:

#### Passo 1: Registrar os 1.500 Recursos no InterSCity Catalog
```bash
./start.sh seed
# ou: python3 simulators/seed_interscity.py
```
*O script registra os 1.500 trackers (`TRK_VIRTUAL_001` a `1500`) distribuídos nos 30 bairros de São Luís no catálogo do InterSCity e grava o mapeamento de UUIDs em `simulators/interscity_resources.json` e `backend/data/interscity_resources.json`.*

#### Passo 2: Iniciar a Transmissão dos 1.500 Simuladores
```bash
./start.sh sim
# ou: python3 simulators/main.py --count 1500 --interval 3.0
```
*Você verá a taxa de requisições por segundo (~500 req/s) e a telemetria sendo entregue com sucesso ao InterSCity.*

---

## 5. 🔍 Guia Completo de Comandos: Execução e Inspeção

Todos os comandos devem ser executados a partir do diretório `Distribuidos`:
```bash
cd Distribuidos
```

### 5.1 Comandos para Iniciar e Gerenciar o Cluster

| Objetivo | Comando |
| :--- | :--- |
| **Iniciar com 3 servidores backend (Recomendado)** | `./start.sh scale 3` |
| **Iniciar em modo padrão** | `./start.sh docker` |
| **Iniciar com a stack oficial completa do InterSCity** | `./start.sh official 3` |
| **Iniciar em segundo plano (detached)** | `docker compose up -d --scale backend=3` |
| **Recompilar e recriar os containers** | `docker compose up -d --build --scale backend=3` |
| **Parar todos os containers e liberar portas** | `./start.sh down` |

---

### 5.2 Comandos para Inspeção e Monitoramento

| Finalidade | Comando |
| :--- | :--- |
| **Painel Geral de Diagnóstico (Status + Métricas + LB)** | `./start.sh status` |
| **Listar containers ativos e portas** | `docker compose ps` |
| **Consumo de CPU e Memória em tempo real** | `docker stats` |
| **Acompanhar logs das 3 réplicas do backend** | `docker compose logs -f backend` |
| **Acompanhar logs do Load Balancer (Nginx)** | `docker compose logs -f loadbalancer` |
| **Acompanhar logs dos Simuladores IoT (1.500 pets)** | `docker compose logs -f simulators` |
| **Acompanhar logs do Middleware InterSCity** | `docker compose logs -f interscity` |

---

### 5.3 Comandos para Testar o Balanceamento de Carga (Round Robin)

Verifica o cabeçalho `X-Served-By` retornado pelo Nginx, comprovando que cada requisição é roteada sequencialmente para uma réplica diferente do cluster:

```bash
for i in 1 2 3; do curl -sI http://localhost:3000/health | grep -iE "(HTTP/|X-Served-By)"; done
```
*Saída esperada:*
```text
HTTP/1.1 200 OK
X-Served-By: 172.25.0.9:3000   (backend-2)
HTTP/1.1 200 OK
X-Served-By: 172.25.0.5:3000   (backend-1)
HTTP/1.1 200 OK
X-Served-By: 172.25.0.10:3000  (backend-3)
```

Verificar o identificador do nó (hostname) atendendo via JSON:
```bash
curl -s http://localhost:3000/health | python3 -m json.tool
```

---

### 5.4 Comandos para Inspecionar Telemetria e Dados

**Métricas consolidadas do Dashboard:**
```bash
curl -s http://localhost:3000/api/dashboard/stats | python3 -m json.tool
```

**Consultar recursos cadastrados no InterSCity:**
```bash
curl -s http://localhost:8000/catalog/resources | python3 -m json.tool
```

**Consultar últimas telemetrias coletadas pelo InterSCity:**
```bash
curl -s http://localhost:8000/collector/resources/data/last | python3 -m json.tool
```

**Consultar contagem de registros diretamente no MySQL:**
```bash
docker exec -it pet-tracker-mysql mysql -upetuser -ppetpass pet_tracker_db -e "SELECT count(*) AS total_pets FROM pets; SELECT count(*) AS total_trackers FROM trackers; SELECT count(*) AS total_rastreios FROM rastreios;"
```

**Monitorar mensagens trafegando pelo broker MQTT:**
```bash
docker exec -it pet-tracker-mosquitto mosquitto_sub -t "ufma/tracker/#" -v
```

---

### 5.5 Links de Acesso no Navegador

- **Painel Administrativo Web:** [http://localhost:80](http://localhost:80) ou [http://localhost:5173](http://localhost:5173)
- **API Load Balancer / Health Check:** [http://localhost:3000/health](http://localhost:3000/health)
- **Status do Dashboard (API):** [http://localhost:3000/api/dashboard/stats](http://localhost:3000/api/dashboard/stats)
- **Catálogo de Recursos InterSCity:** [http://localhost:8000/catalog/resources](http://localhost:8000/catalog/resources)

---

## 6. 🧪 Roteiro para Apresentação Acadêmica

Para demonstrar os conceitos de **Sistemas Distribuídos** aos professores e avaliadores:

1. **Demonstração do Balanceamento de Carga (Nginx):**
   - Execute `./start.sh status` para mostrar os 3 nós backend saudáveis e o header `X-Served-By` alternando entre os IPs dos containers.
   - Acesse [http://localhost:3000/health](http://localhost:3000/health) repetidas vezes e mostre no campo `cluster.hostname` a alternância entre os nós.
   - Mostre no arquivo `infrastructure/nginx/nginx.conf` a diretiva `upstream backend_cluster` e as regras de proxy para WebSocket (`Upgrade` e `Connection`).

2. **Demonstração do Middleware InterSCity:**
   - Acesse [http://localhost:8000/catalog/resources](http://localhost:8000/catalog/resources) e mostre os recursos cadastrados com suas capacidades (`location`, `battery`, `rssi`).
   - Acesse [http://localhost:8000/collector/resources/data/last](http://localhost:8000/collector/resources/data/last) e mostre os dados em tempo real coletados pelo middleware.

3. **Demonstração do Teste de Carga com 1.500 Pets:**
   - No terminal, mostre os logs de `main.py` exibindo 1.500 telemetrias transmitidas por ciclo com alta vazão e concorrência no pool de threads.
   - Abra o painel web no navegador ([http://localhost:80](http://localhost:80)), vá na aba **Mapa em Tempo Real** e mostre os pets dispersos por São Luís com o filtro dinâmico de quantidade.
