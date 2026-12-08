# Graffiti

Client-side Fabric mod (`mod/`) and Go server (`server/`) for painting persistent 2D pixel layers onto 3D Minecraft block and `BlockEntity` surfaces — with **no Minecraft server plugins required**, **end-to-end encryption (`X25519 + Ed25519 + AES-256-GCM`)**, and self-hosted nodes behind a central WebSocket relay.

---

## How the Architecture Works

A single `graffiti-server` binary supports three modes:

1. **`--mode=node` *(default)*** — Self-hosted storage node. Runs on a friend's PC (Windows/Linux/macOS) or VPS **with no domain, static IP, TLS cert, or port forwarding**:
   - Opens an **outbound** WebSocket tunnel to the central relay (`wss://grfft.mooo.com:8443`).
   - Stores its own `graffiti.db`, `whitelist.json`, `admins.json`, `mirrors.json`, and `node.key` (Ed25519 identity).
   - Verifies Minecraft logins directly against Mojang and handles E2E encryption (`Client <-> Node`).
2. **`--mode=relay`** — Central public entry point (`grfft.mooo.com:8443` behind Caddy 2 TLS):
   - Holds the relay operator's node whitelist (`relay.db`) and pending registration queue (separate quotas + per-IP `/64` limit + 72h pending TTL).
   - Assigns each approved node a random **6-character routing code** (`23456789ABCDEFGHJKMNPQRSTUVWXYZ`, no `0/O/1/I/L`), combined with the node's own **80-bit Ed25519 key fingerprint** (`CODE-FINGERPRINT`, 24 chars total) to eliminate relay MITM even on first connect.
   - Routes `/ws/room/<CODE>` into the node's live tunnel with per-stream rate/buffer isolation (`4` pre-auth/per-IP limits) and passes only a keyed `HMAC-SHA256` token of the player's IP (IPv6 grouped by `/64`).
   - **Never decrypts client traffic or drawing contents.** *(Operational metadata remains visible to the relay: client/node IP addresses before HMAC hashing, public node registration fields, room codes, connection timestamps, and encrypted traffic volume/timing.)*
3. **`--mode=standalone`** — Legacy direct WebSocket mode on `/ws` (for local development/tests without a relay).

---

## Quick Start: Run Your Own Node (Without Docker)

No port forwarding, domain, or white IP is needed. Only outbound internet access is required.

### Windows (without Docker)

1. **Get `graffiti-server.exe`:** build from source (requires Go 1.26+):
   ```powershell
   cd server
   go build -o graffiti-server.exe ./cmd/graffiti-server
   ```
   Move `graffiti-server.exe` into its own dedicated folder (for example, `C:\graffiti-node\`).

2. **First launch:** open PowerShell / CMD in `C:\graffiti-node\` (or double-click `graffiti-server.exe`):
   ```powershell
   .\graffiti-server.exe
   ```
   On first start it generates `data\node.key` *(keep a backup — this key defines your `node_id` and E2E identity!)* and `data\config.json`. Local HTTP `/healthz` binds `127.0.0.1:8080` only (no Windows Firewall prompt, and if `:8080` is busy in `node` mode it still continues normally).

3. **Fill out your node application in `data\config.json`:** open `data\config.json` in Notepad or any editor and fill all 4 fields under `"registration"`:
   ```json
   "registration": {
     "node_name": "My Friends SMP",
     "contact": "@your_telegram_or_discord",
     "purpose": "Drawing graffiti on our private SMP",
     "audience": "About 10 friends on play.example.com"
   }
   ```
   *(UTF-8 BOM from Windows Notepad is automatically handled.)*

4. **Wait for relay approval:** once filled, the node signs and submits your application to `wss://grfft.mooo.com:8443` (`pending` status uses lightweight HTTP polling — no open tunnel until approved). When the relay admin approves your node, your node console displays your full **Invite Code** (for example `K7M4P2-8A9F4K2M7Q3W9P2RZ`, combining the room code with your node's own Ed25519 key fingerprint) and opens the encrypted tunnel.

5. **Configure players & your Minecraft server:** type directly into the running `graffiti-server.exe` console window (or use optional RCON — see below):
   ```text
   whitelist add PlayerOne
   admin add PlayerOne
   mirror add --server main --ip play.example.com
   ```
   *Or from in-game chat once `PlayerOne` is whitelisted & admin:* `/graffiti whitelist add <nick>` and `/graffiti mirror add main play.example.com`.

6. **Share the invite code from your node with your friends:** while connected to `play.example.com` in Minecraft, each friend runs once (the embedded fingerprint guarantees even the relay cannot MITM the first connection):
   ```text
   /graffiti code K7M4P2-8A9F4K2M7Q3W9P2RZ
   ```

### Linux / macOS (without Docker)

1. Build & launch from a dedicated folder:
   ```bash
   cd server
   go build -o graffiti-server ./cmd/graffiti-server
   ./graffiti-server
   ```
2. Edit `data/config.json` to fill `registration` (`node_name`, `contact`, `purpose`, `audience`).
3. Administer either in the running terminal window (`stdin`), via `ctl` from a second terminal, or via RCON:
   ```bash
   ./graffiti-server ctl relay status
   ./graffiti-server ctl whitelist add PlayerOne
   ./graffiti-server ctl admin add PlayerOne
   ./graffiti-server ctl mirror add --server main --ip play.example.com
   ```

### Updating Node Name or Description After Approval

Editing `registration` in `config.json` alone never silently changes approved data on the relay. To request an update while keeping active players connected with zero downtime:
1. Edit `data/config.json`.
2. Trigger resubmission explicitly:
   - type `relay resubmit` in the node terminal (or `graffiti-server ctl relay resubmit`), **or**
   - run `graffiti-server resubmit`, **or**
   - pass `--resubmit` on startup (safe in launchers/compose: skips sending if `config.json` hasn't changed since the last submission).

### Backup & Storage Quotas (`data/`)

Back up your entire `data/` folder regularly — especially **`data/node.key`** (defines your `node_id` and invite fingerprint; losing it forces players to rebind a new invite code) and **`data/graffiti.db`** (contains all drawings and world bindings), alongside `data/config.json`, `data/whitelist.json`, `data/admins.json`, and `data/mirrors.json`.

- **Hot online SQLite backup (zero downtime):** run `backup [path]` in the node terminal (or `./graffiti-server ctl backup [path]`) to create a consistent WAL snapshot via SQLite `VACUUM INTO` (`data/backups/graffiti-YYYYMMDD-HHMMSS.db` by default, `0600` permissions). Include static files (`node.key`, `config.json`, `*.json`) in your backup archive as well.
- **Clean cold backup procedure:** stop the node (`stop` or `Ctrl+C`) so SQLite flushes `-wal`/`-shm` into `graffiti.db`, then copy the whole `data/` directory.
- **Compromised `node.key` rotation:** ask the relay operator to revoke the leaked `node_id` (`node revoke ...`), stop your node, remove old `data/node.key` (keeping `data/graffiti.db` and `*.json`), restart to generate a fresh `node.key` & re-submit your application, then distribute the new `CODE-FINGERPRINT` invite once approved (details in [`server/DEPLOY.md`](server/DEPLOY.md)).
- **Built-in disk & anti-griefing limits (`config.json`):** `max_bytes_per_player` (`32 MiB`, counting active + admin-deleted retained drawings; self-deleted drawings are separately bounded in FIFO trash by `max_deleted_drawings_per_player` / `max_deleted_bytes_per_player`), `max_deleted_drawings_per_player` (`50`), `max_deleted_bytes_per_player` (`16 MiB`), `deleted_retention_days` (`14`, automatically purged at startup and periodically), `max_layers_per_block` (`24`), `max_snapshot_bytes_per_subscribe` (`16 MiB`), and server-side canonical zlib recompression.

### With Docker Compose

- **Self-hosted node** ([`server/docker-compose.yml`](server/docker-compose.yml), exposes no public ports):
  ```bash
  cd server
  docker compose up -d --build
  docker compose exec graffiti-node graffiti-server ctl relay status
  ```
- **Production relay + primary node + Caddy TLS** ([`server/docker-compose.prod.yml`](server/docker-compose.prod.yml), see [`server/DEPLOY.md`](server/DEPLOY.md)):
  ```bash
  cd server
  cp .env.example .env
  docker compose -f docker-compose.prod.yml up -d --build
  ```

---

## Optional RCON Administration

Nodes (and standalone servers) support the standard Minecraft/Source TCP RCON protocol in `config.json` or via environment variables (`GRAFFITI_RCON_*`):

```json
"rcon_enabled": true,
"rcon_listen_addr": "127.0.0.1:25575",
"rcon_password": "choose-a-strong-password"
```

Environment overrides: `GRAFFITI_RCON_ENABLED=true`, `GRAFFITI_RCON_LISTEN_ADDR=127.0.0.1:25575`, `GRAFFITI_RCON_PASSWORD=...`, `GRAFFITI_RCON_ALLOW_REMOTE=false`. Passwords must be at least 8 characters, non-loopback RCON addresses are rejected unless `rcon_allow_remote` is explicitly `true`, and failed auth attempts trigger per-IP backoff across reconnects. Any standard RCON client can execute `whitelist`, `admin`, `mirror`, `backend`, `restore`, `backup`, and `relay <status|resubmit>`.

---

## Player Mod Reference (`mod/`)

### Layout & Stack
- **Client mod (`mod/`):** Minecraft `26.3`, Java `25`, Fabric Loader `>=0.20.1`, Fabric API `0.166.2+26.3`, Fabric Loom `1.19.7`, MIT.
- **Server (`server/`):** Go `1.26`, SQLite WAL (`modernc.org/sqlite`), WebSocket (`github.com/coder/websocket`), built-in `X25519` / `Ed25519` / `AES-256-GCM` E2E.

### Mod Features (In-Game)
- **Perspective 3D Drawing (`G`):** freezes the camera cleanly around any selected wall or `BlockEntity` zone, optically zooms in, and lets players paint persistent pixel layers directly onto block faces (plus Ctrl+wheel zoom and MMB pan).
- **Tools & Palette:** round/square spray brushes (`1`–`2`), eraser (`3`), color picker/eyedropper (`4`/`I`, RMB, or `Alt+click` sampling painted or world textures), flood fill (`5`/`B`), straight lines (`Shift`), adjustable brush size (`[`/`]` or wheel), undo/redo (`Ctrl+Z/Y`), 63 base map-art colors × 3 tones (`189` colors) + 9 saved favorite slots.
- **Perspective PNG Templates (`G -> T`):** built-in 2D pixel editor for reusable templates saved locally (`.minecraft/config/graffiti/templates/`), projected onto walls via interactive 4-corner perspective placement.
- **Layer Inspection, Authorship & Editing (*Layers* tab):** every player can inspect any player's nearby drawings in isolated read-only mode to see authorship and details; owners can edit their own art (`Edit`), delete/restore recently deleted drawings (`/graffiti restore`), and moderators can clean up any layer.

### Client Commands & Security
- **Invite code binding** (saved per normalized MC server address in `.minecraft/config/graffiti-client.json` — no hardcoded default code):
  - `/graffiti code <CODE-FINGERPRINT>` — bind an invite code (6-char room code + 80-bit key fingerprint) to the current multiplayer server & connect
  - `/graffiti code` — show bound node & invite for current server (or saved list)
  - `/graffiti code list` — list all `MC server -> invite` bindings
  - `/graffiti code clear` — unbind current server and disconnect
  - `/graffiti code trust` — accept a changed Ed25519 host key for direct standalone servers (`directUrls`/`serverUrl`)
- **Diagnostics & Status:**
  - `/whynograffiti` (`/graffiti why`) — human-readable diagnostics (shows missing invite code, `Host offline`, `Unknown room code`, `Node busy`, fingerprint mismatch, whitelist, Mojang session, mirrors) + copyable report
  - `/graffiti` (`/graffiti status`), `/graffiti context`, `/graffiti reconnect`, `/graffiti reload`
- **Mod admin commands:** `/graffiti whitelist <add|remove|list>`, `/graffiti mirror <add|remove|list>`
- **Drawing & Editing:** press `G` (`/graffiti select`) to freeze camera and select an area; brush/eraser/eyedropper/fill tools (`1`–`5`), `Ctrl+Z/Y`, 9 saved palette slots (`savedColors`), perspective PNG templates (`G -> T`, stored in `.minecraft/config/graffiti/templates/`), author drawing edits (*Layers -> Edit*), and `/graffiti restore [list|<id>|last]` (last 10 deleted drawings in current world).

---

## Build & Test

### Client Mod (`mod/`)
```bash
cd mod
./gradlew clean test build
# Output: mod/build/libs/graffiti-<version>.jar
```

### Sync Server (`server/`)
```bash
cd server
go test -race ./...
go vet ./...
go build ./cmd/graffiti-server
```

---

## Reference Summary

- **Binary Protocol v5..v6** (`server/internal/protocol`, [`GraffitiProtocol.java`](mod/src/main/java/dev/graffiti/net/GraffitiProtocol.java), [`GraffitiE2E.java`](mod/src/main/java/dev/graffiti/net/GraffitiE2E.java)):
  1. `MsgE2EInit` (`27`) -> `MsgE2EResponse` (`28`) with min/max protocol version negotiation (`5..6`, verified inside E2E `MsgHello` / `MsgAuthChallenge` against downgrade), ephemeral `X25519`, signed `Ed25519` transcript bound to the room code, `HKDF-SHA256`, and out-of-band 80-bit key fingerprint verification against `<CODE-FINGERPRINT>` (eliminating relay MITM on first connect).
  2. All post-handshake frames wrapped inside `MsgEncrypted` (`29`, `AES-256-GCM` with strictly monotonic `uint64 seq` and full outer 8-byte header authenticated in AAD); plaintext frames after E2E trigger immediate disconnect; large `Snapshot` and `UpdatePush` broadcasts are automatically split below `MaxMessageBytes` with relay per-stream credit flow control and byte caps.
  3. Mojang session auth (`MsgHello` -> `MsgAuthChallenge` carrying verified `node_name` -> `MsgAuth`/`MsgAuthAck`) runs inside E2E with `serverId` deterministically derived by both sides from `SHA-256("graffiti-mojang-v1\x00" || transcript)[:16]` (blocking cross-server `joinServer` forwarding).
- **Relay Console Commands (`--mode=relay`):** `node pending`, `node list [status]`, `node info <id|code>`, `node approve <id|code> [draft_hash]`, `node reject <id|code> [reason]`, `node revoke <id|code> [reason]`, `node ban <id|code> [reason]`, `node unban <id>`, `node set-limit <id|code> <n>`, `backup [path]`, `help`, `stop`.
- **Node Console Commands (`--mode=node`):** `whitelist ...`, `admin ...`, `mirror ...`, `backend ...`, `restore ...`, `backup [path]`, `relay status`, `relay resubmit`, `help`, `stop`.
- **Server Env Overrides:** `GRAFFITI_MODE`, `GRAFFITI_LISTEN_ADDR`, `GRAFFITI_DATA_DIR`, `GRAFFITI_CONFIG_PATH`, `GRAFFITI_DB_PATH`, `GRAFFITI_RELAY_DB_PATH`, `GRAFFITI_NODE_KEY_PATH`, `GRAFFITI_RELAY_URL`, `GRAFFITI_NODE_NAME`, `GRAFFITI_NODE_CONTACT`, `GRAFFITI_NODE_PURPOSE`, `GRAFFITI_NODE_AUDIENCE`, `GRAFFITI_WHITELIST_PATH`, `GRAFFITI_ADMINS_PATH`, `GRAFFITI_MIRRORS_PATH`, `GRAFFITI_CONTROL_SOCKET`, `GRAFFITI_LOG_LEVEL`, `GRAFFITI_TLS_ENABLED`, `GRAFFITI_TLS_CERT`, `GRAFFITI_TLS_KEY`, `GRAFFITI_RCON_ENABLED`, `GRAFFITI_RCON_LISTEN_ADDR`, `GRAFFITI_RCON_PASSWORD`.
