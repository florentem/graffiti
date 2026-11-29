# Production Deployment Guide (`grfft.mooo.com`)

This guide deploys the Graffiti sync server behind Caddy 2 using [`docker-compose.prod.yml`](docker-compose.prod.yml) and [`Caddyfile`](Caddyfile) with automatic HTTPS/WSS (`wss://grfft.mooo.com/ws`) and automatic TLS certificate renewal.

> For local testing without TLS (`ws://127.0.0.1:8080/ws`), keep using the default [`docker-compose.yml`](docker-compose.yml): `docker compose up -d --build`.

## 1. Prerequisites

- Linux VPS with public IPv4 (and optionally IPv6)
- Docker Engine and Docker Compose v2 (`docker compose version`)
- DNS record configured and propagated **before** starting the production stack:
  - `A` record: `grfft.mooo.com` -> `<SERVER_PUBLIC_IPV4>`
  - Verify propagation:
    ```bash
    dig +short A grfft.mooo.com
    ```
- Firewall open **only** for SSH and Caddy HTTP/HTTPS:
  - Allow `80/tcp` (required for ACME HTTP-01 challenge and HTTP->HTTPS redirects)
  - Allow `${GRAFFITI_TLS_PORT:-443}/tcp` (e.g. `443/tcp` or `8443/tcp` if `443` is already used by another service)
  - Do **not** expose port `8080` publicly (`graffiti-server` listens only inside the private Docker network `graffiti_net`).

Example with UFW:

```bash
sudo ufw allow 80/tcp
sudo ufw allow 8443/tcp # or 443/tcp if default
```

## 2. Configure & Launch

```bash
cd server
cp .env.example .env
# Edit .env only if you want a custom domain or log level (default: GRAFFITI_DOMAIN=grfft.mooo.com)
docker compose -f docker-compose.prod.yml up -d --build
```

Check container health and TLS certificate issuance:

```bash
docker compose -f docker-compose.prod.yml ps
docker compose -f docker-compose.prod.yml logs -f caddy graffiti-server
```

Wait until Caddy logs `certificate obtained successfully` for `grfft.mooo.com`, then verify:

```bash
curl -fsS https://grfft.mooo.com/healthz
# Expected output: {"status":"ok"}
```

### Automatic TLS Renewal

Caddy stores ACME account keys and issued certificates in the named Docker volume `caddy_data` and renews certificates automatically in the background well before expiration. **Never delete `caddy_data`** with `docker compose -f docker-compose.prod.yml down -v`.

## 3. Initial Server Administration (Required)

The server uses a **fail-closed whitelist** and requires at least one registered Minecraft server mirror before clients can sync drawings. Run management commands against the running container via the Unix control socket:

```bash
# 1. Add whitelisted players (resolves Mojang UUID automatically)
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl whitelist add PlayerOne

# 2. Grant admin privileges (allows deleting any graffiti in-game)
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl admin add PlayerOne

# 3. Register the Minecraft server address players connect to
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl mirror add --server "Main SMP" --ip play.example.com
```

Useful management commands:

```bash
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl help
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl whitelist list
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl admin list
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl mirror list
docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl backend list
# Merge split backend worlds if auto-detection ever creates two entries:
# docker compose -f docker-compose.prod.yml exec graffiti-server graffiti-server ctl backend merge <source_id> <target_id>
```

## 4. Client Configuration

Local builds currently default `serverUrl` in `.minecraft/config/graffiti-client.json` to `ws://127.0.0.1:8080/ws` for localhost testing.

For players connecting to production, either:
- set `"serverUrl": "wss://grfft.mooo.com/ws"` in `.minecraft/config/graffiti-client.json` (and run `/graffiti reload` + `/graffiti reconnect` in-game), or
- change `GraffitiConfig.DEFAULT_SERVER_URL` to `"wss://grfft.mooo.com/ws"` before distributing the release mod JAR.

Players on the whitelist connect automatically with their licensed Minecraft (Mojang) session when joining a registered server mirror.

## 5. Backups & Upgrades

Persistent state lives in the `graffiti_data` Docker volume (`/data/config.json`, `/data/graffiti.db`, `/data/whitelist.json`, `/data/admins.json`, `/data/mirrors.json`).

Create a clean backup:

```bash
mkdir -p backups
DATA_VOL="$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Name}}{{end}}{{end}}' graffiti-server)"
docker compose -f docker-compose.prod.yml stop graffiti-server
docker run --rm -v "${DATA_VOL}:/data:ro" -v "$PWD/backups:/backup" alpine \
  tar czf "/backup/graffiti-data-$(date -u +%Y%m%d-%H%M%S).tar.gz" -C /data .
docker compose -f docker-compose.prod.yml start graffiti-server
```

Upgrade after pulling repository changes:

```bash
cd server
docker compose -f docker-compose.prod.yml up -d --build
```
