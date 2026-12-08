# Deployment & Self-Hosting Guide

Graffiti uses a **Relay + Self-Hosted Node** architecture with end-to-end encryption (`X25519 + Ed25519 + AES-256-GCM`) between the Minecraft client mod and each host node.

The single `graffiti-server` binary supports three modes:
- `--mode=node` *(default)*: self-hosted storage node that connects **outbound** to the relay (`wss://grfft.mooo.com:8443`), stores its own `graffiti.db`, `whitelist.json`, `admins.json`, `mirrors.json`, and verifies Mojang logins directly. No domain, static IP, or open firewall port required.
- `--mode=relay`: central public relay behind Caddy 2 TLS. Manages node registration approvals, assigns random 6-character room codes, routes `/ws/room/<CODE>`, anonymizes player IPs with keyed HMAC before forwarding to nodes, and never decrypts client-to-node traffic.
- `--mode=standalone`: direct single-server WebSocket mode (for local dev/tests).

---

## Option A: Self-Hosting a Graffiti Node (Home PC or VPS)

### 1. First Start & Application Form (`config.json`)
Run `graffiti-server` directly on Windows/Linux/macOS without Docker (for example `graffiti-server.exe` in `C:\graffiti-node\`) **or** via `docker compose up -d` using [`docker-compose.yml`](docker-compose.yml).
On first startup it generates `data/node.key` (Ed25519 identity) and `data/config.json` (in `--mode=node`, local HTTP binds `127.0.0.1:8080` only — no Windows Firewall prompt, and if `:8080` is busy on a desktop PC it still continues cleanly).

Fill in the `registration` section of `data/config.json` (or pass `GRAFFITI_NODE_NAME`, `GRAFFITI_NODE_CONTACT`, `GRAFFITI_NODE_PURPOSE`, `GRAFFITI_NODE_AUDIENCE` via environment variables / `.env` when running the distroless Docker image with named volumes, or bind-mount `./data:/data`):

```json
"registration": {
  "node_name": "My Friends SMP",
  "contact": "@my_telegram_or_discord",
  "purpose": "Drawing graffiti with friends on survival server",
  "audience": "10 friends playing on play.example.com"
}
```

Once filled in, the node signs and submits the application to the relay and waits in `pending` state (polling via lightweight HTTP requests — no persistent WebSocket until approved).

### 2. After Relay Approval
When approved by the relay operator, the node logs your full **Invite Code** (for example `K7M4P2-8A9F4K2M7Q3W9P2RZ`, binding the routing code to your node's own Ed25519 key fingerprint) and opens an outbound WSS tunnel. Share the full Invite Code printed by your node (or check `graffiti-server ctl relay status`) so players are protected from relay MITM even on the first connection.

Configure your node whitelist, admins, and Minecraft server addresses using either the terminal stdin, `ctl`, or optional RCON:

```bash
# Terminal / docker exec commands:
graffiti-server ctl whitelist add PlayerOne
graffiti-server ctl admin add PlayerOne
graffiti-server ctl mirror add --server "main" --ip play.example.com

# Check relay registration status & room code:
graffiti-server ctl relay status
```

To update `node_name`, `contact`, `purpose`, or `audience` after approval without disconnecting active players, edit `data/config.json` and explicitly run:

```bash
graffiti-server ctl relay resubmit
# or start with --resubmit / run: graffiti-server resubmit
```

### 3. Optional RCON on Node
Set in `config.json` (`rcon_enabled`, `rcon_listen_addr`, `rcon_password`, `rcon_allow_remote`) or environment variables:
- `GRAFFITI_RCON_ENABLED=true`
- `GRAFFITI_RCON_LISTEN_ADDR=127.0.0.1:25575`
- `GRAFFITI_RCON_PASSWORD=strong-secret` *(minimum 8 characters)*
- `GRAFFITI_RCON_ALLOW_REMOTE=false` *(non-loopback bind addresses require explicit `true`)*

Failed authentication attempts enforce a `250ms` delay and cross-reconnect per-IP exponential cooldown (`2s`–`32s`).

### 4. Backups (`data/graffiti.db` & `data/node.key`) & Key Rotation
Keep regular backups of your `data/` directory:
- `data/node.key`: your node's Ed25519 private key (`node_id` and invite fingerprint).
- `data/graffiti.db`: SQLite WAL database holding drawings and world context bindings.
- `data/config.json`, `data/whitelist.json`, `data/admins.json`, `data/mirrors.json`: node config and ACLs.

- **Hot online SQLite backup (no downtime):** run `graffiti-server ctl backup [path]` (or `backup [path]` via stdin/RCON) to create a consistent point-in-time snapshot using SQLite `VACUUM INTO` (written to `data/backups/graffiti-YYYYMMDD-HHMMSS.db` by default with `0600` permissions), and copy `node.key` + `*.json` alongside it.
- **Cold backup:** stop the node gracefully (`stop` / `Ctrl+C` / `docker compose stop`) before copying `data/`. Store `node.key` securely off-host.

**If `node.key` is lost or compromised (Key Rotation):**
1. Ask the relay administrator to revoke the leaked `node_id` (`node revoke <node_id_or_code> "key compromised"`) so the attacker cannot hijack your old room code.
2. Stop the node and move/delete only `data/node.key` *(keep `data/graffiti.db`, `config.json`, `whitelist.json`, `admins.json`, and `mirrors.json` intact — all existing drawings and ACLs remain preserved)*.
3. Restart `graffiti-server` to generate a new Ed25519 identity (`data/node.key`) and submit a new application from `data/config.json`.
4. Once approved on the relay, share the new `CODE-FINGERPRINT` invite code so players bind the new key via `/graffiti code <NEW-CODE-FINGERPRINT>`.

---

## Option B: Deploying the Central Relay + Primary Node (`grfft.mooo.com`)

[`docker-compose.prod.yml`](docker-compose.prod.yml) runs `caddy`, `graffiti-relay` (`--mode=relay`), and `graffiti-node` (`--mode=node`) behind `80/tcp` and `${GRAFFITI_TLS_PORT:-8443}/tcp`.

> **Port 80 warning:** Although HTTPS runs on `${GRAFFITI_TLS_PORT:-8443}` so port `443` can stay free, Caddy still binds host port `80:80` for Let's Encrypt ACME HTTP-01 challenges. If another web server already occupies port `80` on the host, either proxy `/.well-known/acme-challenge/*` to Caddy or switch to DNS-01 / manual certificates.

```bash
cd server
cp .env.example .env
docker compose -f docker-compose.prod.yml up -d --build
```

Verify health:

```bash
curl -fsS "https://grfft.mooo.com:${GRAFFITI_TLS_PORT:-8443}/healthz"
# Expected: {"status":"ok","mode":"relay"}
```

Manage node applications on the relay:

```bash
# List new applications & approved-node update diffs (shows draft hash):
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node pending

# Approve initial application or pending update (pass optional draft_hash from 'node pending' to prevent TOCTOU swap):
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node approve <node_id_or_code> [draft_hash]

# Reject application / update (approved nodes keep serving under previous approved data):
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node reject <node_id_or_code> "reason"

# View all nodes + live client counts:
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node list

# Inspect audit log & adjust limit (default 64 concurrent clients):
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node info <node_id_or_code>
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node set-limit <node_id_or_code> 96

# Revoke or ban a node (disconnects tunnel immediately):
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node revoke <node_id_or_code> "reason"
docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl node ban <node_id_or_code> "reason"
```

### Relay Backups (`relay.db`) & Reverse Proxy Trust (`trusted_proxies`)

- **Critical relay state (`relay.db`):** holds approved/banned nodes, assigned room codes, audit history, and the `hmac_secret` used to pseudonymize client IPs.
  - **Hot backup (no downtime):** run `docker compose -f docker-compose.prod.yml exec graffiti-relay graffiti-server ctl backup` (uses SQLite `VACUUM INTO` to write a clean snapshot to `/data/backups/relay-YYYYMMDD-HHMMSS.db` with `0600` permissions), or specify an explicit path (`ctl backup /data/backups/manual.db`). Copy snapshots off-host to encrypted backup storage.
  - **Cold backup:** `docker compose -f docker-compose.prod.yml stop graffiti-relay`, copy the `relay_data` volume contents (`relay.db`), then start again.
- **Reverse-proxy trust (`trusted_proxies` / `GRAFFITI_TRUSTED_PROXIES`):** `X-Forwarded-For` and `X-Real-IP` headers are honored **only** when the TCP connection originates from a configured CIDR (`127.0.0.1/32`, `::1/128`, and Caddy's pinned IP `172.28.0.10/32` in `docker-compose.prod.yml`). If deploying behind another proxy or disabling proxies entirely (`[]`), configure `trusted_proxies` accordingly so untrusted peers cannot spoof rate-limit IPs.
- **Privacy boundary:** While E2E (`Client <-> Node`) prevents the relay from reading decrypted frames or pixel contents, the relay operator still sees source IP addresses (before HMAC hashing), public node registration fields, room codes, connection timestamps, and encrypted byte counts.

---

## Option C: Player Client Mod Usage

Players only need the host's invite code (`CODE-FINGERPRINT`) while connected to a multiplayer Minecraft server:

```text
/graffiti code <CODE-FINGERPRINT>  Bind invite code & verify host key fingerprint
/graffiti code                     Show bound node/invite for current server
/graffiti code list                Show all saved MC server -> invite bindings
/graffiti code clear               Unbind invite for current server
/graffiti code trust               Reset pinned key for direct standalone servers only
```

For local standalone server testing (`ws://127.0.0.1:8080/ws`), set `"serverUrl": "ws://127.0.0.1:8080/ws"` in `.minecraft/config/graffiti-client.json` and run `/graffiti reload`.
