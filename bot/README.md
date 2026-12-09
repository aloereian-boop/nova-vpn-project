# VPN Telegram Admin Bot + API

This service is the control plane for the Android VPN app:
- Telegram bot for admin management (servers, ads, users, quotas, settings)
- HTTP API for the Android app (register device, fetch servers, fetch ads, report usage)

## Setup

1. Copy `.env.example` to `.env` and fill values:
   - `BOT_TOKEN` - your Telegram bot token
   - `OWNER_ID` - your Telegram numeric user id (send /id to the bot after start)
   - `API_SECRET` - random secret for admin API endpoints

2. Install & run:
```bash
pip install -r requirements.txt
python bot.py
```

The bot starts polling and the API listens on `0.0.0.0:8080`.

## Deploy (recommended: VPS / Render / Railway)
- Run this bot on a server with a public HTTPS domain.
- Set the Android app `API_BASE_URL` (in `android-app/app/build.gradle.kts` or via build config) to your API URL, e.g. `https://your-domain.com`.

## Bot commands
- `/start` - open admin panel (owner/admins only)
- `/id` - show your Telegram id
- `/addadmin <id>` - owner only
- `/deladmin <id>` - owner only

## API endpoints (used by the app)
- `POST /api/v1/register` {device_id, lang}
- `GET /api/v1/servers` (header `X-Device-Id`)
- `GET /api/v1/profile` (header `X-Device-Id`)
- `POST /api/v1/usage` {device_id, bytes_up, bytes_down}
- `GET /api/v1/ad?placement=top|connect|notification`
- `POST /api/v1/ad/click`

## Notes
- The bot token you shared should be treated as compromised. Regenerate it via @BotFather after deployment and update `.env`.
- For production, put the API behind HTTPS (Caddy/Nginx) and keep the bot+API running with systemd or Docker.
