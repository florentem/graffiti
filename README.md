# Graffiti

Client-side Fabric mod (`mod/`) and standalone Go sync server (`server/`) for painting persistent 2D pixel layers onto 3D Minecraft block and `BlockEntity` surfaces without server-side Minecraft plugins.

## Layout & Stack

- `mod/` — Fabric client mod (Minecraft `26.3`, Java `25`, Fabric Loader `>=0.20.1`, Fabric API `0.166.2+26.3`, Fabric Loom `1.19-SNAPSHOT`, MIT)
- `server/` — Standalone Go `1.26` server (`cmd/graffiti-server`, SQLite via `modernc.org/sqlite`, WebSocket via `github.com/coder/websocket`)

## Build & Test

### Client Mod (`mod/`)

```bash
cd mod
./gradlew test build
# Output: mod/build/libs/graffiti-0.1.0.jar
```

### Sync Server (`server/`)

```bash
cd server
go test ./...
go build ./cmd/graffiti-server
```

Docker Compose defaults to localhost development (`127.0.0.1:8080`, `ws://127.0.0.1:8080/ws`):

```bash
cd server
docker compose up -d --build
```

For production deployment on `grfft.mooo.com` behind Caddy 2 with automatic HTTPS/WSS TLS and renewal (see [`server/DEPLOY.md`](server/DEPLOY.md)):

```bash
cd server
cp .env.example .env
docker compose -f docker-compose.prod.yml up -d --build
```

## Architecture

- **Binary Protocol v3** (`server/internal/protocol`, `mod/src/main/java/dev/graffiti/net/GraffitiProtocol.java`): Big-endian `8`-byte framed messages over WebSocket (`/ws` and `/`; healthcheck at `/healthz`).
- **Auth & Roles**: Challenge-response Mojang session verification (`MsgHello` -> `MsgAuthChallenge` -> `MsgAuth`/`MsgAuthAck`) with resumable session tokens. Access requires `whitelist.json`; admin privileges are stored independently in `admins.json` (live-updated via `MsgRoleUpdate`).
- **Backend World Resolution**: Maps server mirror addresses (`mirrors.json`) and identifies backend worlds via `external_world_id` plugin channels (`xaerominimap:main`, `xaeroworldmap:main`, `worldinfo:world_id`), falling back to `BiomeZoomSeed` and chunk fingerprints.
- **Sync & Moderation**: Viewport chunk-radius subscriptions (`MsgSubscribe` -> `MsgSnapshot`), drawing uploads (`MsgCreate` -> `MsgUpdatePush`, with automatic flush on unexpected server disconnect), author self-deletion and admin-only moderation deletion (`MsgDelete` -> `MsgDeletePush`), and live admin management of whitelist (`MsgWhitelist`) and mirrors (`MsgMirror`) from chat.
- **Surface Projection & Palette**: Raycasts visible baked block and `BlockEntity` geometry while ignoring invisible non-entity blocks such as light blocks and barriers (`mod/src/main/java/dev/graffiti/raycast/`), stores projected surface quads (`QuadVerts`), and compresses RGBA8 binary-alpha texels (`zlib`) quantized to Minecraft's survival `61 x 3` `MapColor` palette (`HIGH`, `NORMAL`, `LOW`).
- **Localization**: Client strings in `mod/src/main/resources/assets/graffiti/lang/` (`en_us.json`, `ru_ru.json`); server logs and CLI responses are English-only.

## Dev Reference

- **Client**: Press `G` (`/graffiti select`) to freeze the camera, hide HUD/chat clutter, and select/draw with a draggable tool/palette panel; players can isolate and delete their own drawings in the Layers tab, while admins can manage any drawing. Commands: `/whynograffiti` (`/graffiti why`) for access diagnostics, `/graffiti` (`/graffiti status`), `/graffiti context`, `/graffiti selection [clear]`, `/graffiti reconnect`, `/graffiti reload`, plus admin commands `/graffiti whitelist <add|remove|list>` and `/graffiti mirror <add|remove|list>`. Config: `.minecraft/config/graffiti-client.json` (`serverUrl` defaults to `wss://grfft.mooo.com:8443/ws`; use `ws://127.0.0.1:8080/ws` for local server tests).
- **Drawing tools**: tools 1–5 (round/square brush, eraser, eyedropper, fill), `[`/`]` size, ↑/↓ or Shift+wheel tone, Ctrl+wheel zoom to cursor, MMB pan, `0` reset view, Ctrl+Z/Y, Enter save, Esc cancels the current action then asks before leaving. Nine saved colors under the palette (drag a swatch onto a slot; stored in `graffiti-client.json` as `savedColors`).
- **Templates**: in area selection press `T` (or Enter with no frame) for the 320×320 template editor; templates are saved as transparent cropped PNGs in `.minecraft/config/graffiti/templates/`. The drawing panel's *Templates* tab places one with four perspective corners (inverse homography, no holes) as a single Undo step.
- **Editing**: *Layers* → *Edit* reloads your own drawing into the canvas; the server (`MsgEdit`/`MsgEditAck`, types 23/24, header still v3) accepts edits only from the author, keeps `drawing_id`/`seq`, and pushes the new version as `DeletePush` + `UpdatePush`, which older clients already understand.
- **Restore**: `/graffiti restore [list]` shows the last 10 deleted drawings of the current world (id, author, who deleted it and when, center `(x, y, z)` and size) with a clickable *Restore* button; `/graffiti restore <id>|last` restores one with its original `drawing_id` and `seq` and pushes it to everyone online in that world. Admins can restore any drawing of the world, players only their own drawings they deleted themselves. Limits are re-checked (quotas, layers per face). Server console / `graffiti-server ctl`: `restore [list]` (all worlds) and `restore <id>|last`. Protocol: `MsgRestore`/`MsgRestoreAck` (25/26).
- **Server CLI** (stdin or `graffiti-server ctl <cmd>` via `graffiti-ctl.sock`): `whitelist <add|remove|list>`, `admin <add|remove|list>`, `mirror <add|remove|list>`, `backend <list|rename|merge>`, `help`, `stop`.
- **Server Config / Env**: Defaults to `./data` (`/data` in Docker) storing `config.json` (`config_version: 2`), `graffiti.db`, `whitelist.json`, `admins.json`, `mirrors.json`, and `graffiti-ctl.sock`. Env overrides: `GRAFFITI_LISTEN_ADDR`, `GRAFFITI_DATA_DIR`, `GRAFFITI_DB_PATH`, `GRAFFITI_WHITELIST_PATH`, `GRAFFITI_ADMINS_PATH`, `GRAFFITI_MIRRORS_PATH`, `GRAFFITI_CONTROL_SOCKET`, `GRAFFITI_LOG_LEVEL`, `GRAFFITI_TLS_ENABLED`, `GRAFFITI_TLS_CERT`, `GRAFFITI_TLS_KEY`.
