import os
import json
import hmac
import hashlib
from aiohttp import web
from db import (
    init_db, get_setting, set_setting, all_settings, is_admin,
    upsert_user, get_user_by_device, list_users, count_users,
    set_user_quota, add_user_usage, reset_user_usage, set_user_block,
    add_server, update_server, delete_server, get_server, list_servers,
    upsert_ad, list_ads, delete_ad, get_active_ad, record_ad_event,
    ad_stats_summary, usage_summary,
    count_online, touch_device, speed_cap_kbps, merge_identity,
    latest_notice, is_notice_seen, mark_notice_seen, notice_delivery, fairness_summary,
    add_crash, list_crashes, crash_stats,
)

API_SECRET = os.environ.get("API_SECRET", "change-me-secret")

_BOT = None
JOIN_OK = {"member", "administrator", "creator"}


def set_bot(bot):
    """api.py runs inside the bot process, so membership checks reuse the live Bot session."""
    global _BOT
    _BOT = bot


def channel_handle(raw):
    value = (raw or "").strip().rstrip("/")
    if not value or value == "-":
        return ""
    for prefix in ("https://t.me/", "http://t.me/", "t.me/", "https://telegram.me/", "telegram.me/", "@"):
        if value.lower().startswith(prefix):
            value = value[len(prefix):]
            break
    return value.split("/")[0].lstrip("@")


async def member_status(channel, tg_id):
    if _BOT is None:
        return False, "bot_offline"
    try:
        bot_member = await _BOT.get_chat_member("@" + channel, _BOT.id)
        if bot_member.status not in {"administrator", "creator"}:
            return False, "bot_not_admin"
        member = await _BOT.get_chat_member("@" + channel, int(tg_id))
    except Exception as e:
        text = str(e).lower()
        if ("member list is inaccessible" in text or "bot is not a member" in text
                or "k_chat_member" in text or "chat_not_found" in text or "forbidden" in text):
            return False, "bot_not_admin"
        if "not an incoming" in text or "not in the chat" in text or "user_not_" in text or "is not a member" in text:
            return False, "not_member"
        return False, "check_error"
    return (member.status in JOIN_OK), member.status

def ok(data=None, **kw):
    payload = {"ok": True}
    if data is not None:
        payload["data"] = data
    payload.update(kw)
    return web.json_response(payload)

def err(msg, status=400):
    return web.json_response({"ok": False, "error": msg}, status=status)

def check_secret(request):
    secret = request.headers.get("X-API-Secret") or request.query.get("secret")
    return secret == API_SECRET

async def health(request):
    return ok({"status": "up"})

async def register_device(request):
    body = await request.json()
    device_id = (body.get("device_id") or "").strip()
    if not device_id:
        return err("device_id required")
    lang = body.get("lang", "fa")
    name = body.get("name", "")
    info = body.get("device") or {}
    forwarded = request.headers.get("X-Forwarded-For", "")
    client_ip = forwarded.split(",")[0].strip() if forwarded else (request.remote or "")
    # 1.3.4 keys the quota on ANDROID_ID, so an uninstall no longer mints a fresh identity.
    # Anything that registered under the old random UUID is folded into the stable row first.
    legacy = (body.get("legacy_device_id") or "").strip()
    merged = merge_identity(legacy, device_id)
    user = upsert_user(device_id, lang=lang, name=name, info=info, ip=client_ip)
    notice = latest_notice() or {"id": 0, "text": "", "url": ""}
    settings = all_settings()
    public_settings = {
        "app_name": settings.get("app_name", "Nova VPN"),
        "support_username": settings.get("support_username", ""),
        "force_join_channel": settings.get("force_join_channel", ""),
        "welcome_fa": settings.get("welcome_fa", ""),
        "welcome_en": settings.get("welcome_en", ""),
        "maintenance": settings.get("maintenance", "0"),
        "default_lang": settings.get("default_lang", "fa"),
        "ad_enabled": settings.get("ad_enabled", "1"),
        "top_banner_enabled": settings.get("top_banner_enabled", "1"),
        "connect_ad_enabled": settings.get("connect_ad_enabled", "1"),
        "notif_ad_enabled": settings.get("notif_ad_enabled", "1"),
        "app_theme": settings.get("app_theme", "aurora"),
        "nav_top": settings.get("nav_top", ""),
        "nav_bottom": settings.get("nav_bottom", ""),
        "verify_join": settings.get("verify_join", "1"),
        "bot_username": settings.get("bot_username", ""),
        "notice_title": settings.get("notice_title") or "اطلاعیه",
        "notif_title": settings.get("notif_title") or "Ayande VPN",
        "broadcast_id": str(notice["id"]),
        "broadcast_text": notice["text"],
        "broadcast_url": notice["url"],
    }
    return ok({"user": user, "settings": public_settings, "identity_merged": merged})

async def get_servers(request):
    device_id = request.headers.get("X-Device-Id", "")
    if device_id:
        user = get_user_by_device(device_id)
        if user and user.get("is_blocked"):
            return err("blocked", 403)
    servers = list_servers(active_only=True)
    # don't leak internal fields unnecessarily but config is needed
    out = []
    for s in servers:
        out.append({
            "id": s["id"],
            "name": s["name"],
            "protocol": s["protocol"],
            "config": s["config"],
            "country": s["country"],
            "flag": s["flag"],
            "sort_order": s["sort_order"],
        })
    return ok({"servers": out})

async def get_profile(request):
    device_id = request.headers.get("X-Device-Id", "")
    if not device_id:
        return err("X-Device-Id required", 401)
    user = get_user_by_device(device_id)
    if not user:
        return err("not found", 404)
    remaining = max(0, (user["quota_bytes"] or 0) - (user["used_bytes"] or 0))
    user["remaining_bytes"] = remaining
    online = count_online()
    user["speed_cap_kbps"] = speed_cap_kbps(online)
    user["online_peers"] = online
    return ok({"user": user})


async def report_usage(request):
    body = await request.json()
    device_id = body.get("device_id", "").strip()
    if not device_id:
        return err("device_id required")
    up = int(body.get("bytes_up", 0) or 0)
    down = int(body.get("bytes_down", 0) or 0)
    user = get_user_by_device(device_id)
    if not user:
        return err("unknown device", 404)
    add_user_usage(device_id, up, down)
    user = get_user_by_device(device_id)
    remaining = max(0, (user["quota_bytes"] or 0) - (user["used_bytes"] or 0))
    online = count_online()
    return ok({
        "remaining_bytes": remaining,
        "used_bytes": user["used_bytes"],
        "quota_bytes": user["quota_bytes"],
        "is_blocked": user["is_blocked"],
        "speed_cap_kbps": speed_cap_kbps(online),
        "online_peers": online,
    })


async def heartbeat(request):
    """Marks a device as online while its tunnel is up, which is what the fairness maths divides by."""
    body = await request.json()
    device_id = (body.get("device_id") or request.headers.get("X-Device-Id", "")).strip()
    if not device_id:
        return err("device_id required")
    touch_device(device_id)
    online = count_online()
    return ok({"online_peers": online, "speed_cap_kbps": speed_cap_kbps(online)})

async def report_crash(request):
    """Takes a device crash report. The sender is a process that already died, so nothing here
    raises and nothing here is retried: one POST, one row."""
    try:
        body = await request.json()
    except Exception:
        body = {}
    device_id = (body.get("device_id") or request.headers.get("X-Device-Id", "")).strip()
    stack = (body.get("stack") or "").strip()
    if not stack:
        return err("stack required")
    cid = add_crash(device_id, stack, body.get("kind") or "crash", str(body.get("version") or "").strip())
    return ok({"crash_id": cid})


async def admin_crashes(request):
    if not check_secret(request):
        return err("unauthorized", 401)
    limit = int(request.query.get("limit", "10"))
    device_id = request.query.get("device_id", "") or None
    return ok({"crashes": list_crashes(limit, device_id), "stats": crash_stats()})


async def get_ad(request):
    placement = request.query.get("placement", "top")
    device_id = request.headers.get("X-Device-Id", "")
    # Master switches from settings: an ad placement the admin switched off must return
    # nothing at all and record nothing either.
    settings = all_settings()
    if settings.get("ad_enabled", "1") == "0":
        return ok({"ad": None})
    if placement == "top" and settings.get("top_banner_enabled", "1") == "0":
        return ok({"ad": None})
    if placement in ("connect", "connect_full", "disconnect_full") and settings.get("connect_ad_enabled", "1") == "0":
        return ok({"ad": None})
    if placement == "notification" and settings.get("notif_ad_enabled", "1") == "0":
        return ok({"ad": None})
    ad = get_active_ad(placement)
    if not ad:
        return ok({"ad": None})
    # A notification is only fetched, not displayed yet; the app confirms it via /ad/seen
    # with event 'notif', so no 'impression' row here. Visual placements keep impressions.
    if placement != "notification":
        record_ad_event(ad["id"], placement, "impression", device_id)
    # sanitize
    out = {
        "id": ad["id"],
        "type": ad["type"],
        "placement": ad["placement"],
        "title": ad["title"],
        "body": ad["body"],
        "image_url": ad["image_url"],
        "click_url": ad["click_url"],
        "admob_app_id": ad["admob_app_id"],
        "admob_unit_id": ad["admob_unit_id"],
    }
    return ok({"ad": out})

async def ad_click(request):
    body = await request.json()
    ad_id = body.get("ad_id")
    placement = body.get("placement", "")
    device_id = body.get("device_id", "")
    if ad_id:
        record_ad_event(int(ad_id), placement, "click", device_id)
    return ok({"recorded": True})


async def ad_seen(request):
    """The app posts this when a notification-placement ad actually showed on the phone.

    No admin secret needed, mirroring /ad/click; X-Device-Id header wins over the body.
    """
    try:
        body = await request.json()
    except Exception:
        body = {}
    ad_id = body.get("ad_id")
    if not ad_id:
        return err("ad_id required")
    placement = body.get("placement", "notification")
    device_id = request.headers.get("X-Device-Id", "") or body.get("device_id", "")
    record_ad_event(int(ad_id), placement, "notif", device_id)
    return ok({"ad_id": int(ad_id), "event": "notif"})

async def channel_status(request):
    """AdLock screen polls this: the page may only close once the bound account really joined."""
    device_id = request.headers.get("X-Device-Id", "") or request.query.get("device_id", "")
    if not device_id:
        return err("device_id required", 401)
    channel = channel_handle(get_setting("force_join_channel", ""))
    verify = get_setting("verify_join", "1") != "0"
    user = get_user_by_device(device_id)
    tg_id = (user or {}).get("tg_id")
    status = {
        "verify": verify, "bound": bool(tg_id), "joined": False,
        "channel": channel, "bot_username": get_setting("bot_username", "") or "",
    }
    if not verify:
        return ok({**status, "reason": "disabled"})
    if not channel:
        return ok({**status, "reason": "channel_not_configured"})
    if not tg_id:
        return ok({**status, "reason": "unbound"})
    joined, reason = await member_status(channel, tg_id)
    return ok({**status, "joined": joined, "reason": reason})


async def get_notice(request):
    notice = latest_notice()
    if not notice:
        return ok({"id": 0, "text": "", "url": ""})
    device_id = request.headers.get("X-Device-Id", "") or request.query.get("device_id", "")
    return ok({
        "id": notice["id"],
        "text": notice["text"],
        "url": notice["url"],
        "seen": is_notice_seen(notice["id"], device_id),
    })


async def ack_notice(request):
    body = await request.json()
    device_id = (body.get("device_id") or "").strip()
    if not device_id:
        return err("device_id required")
    notice = latest_notice()
    if not notice:
        return ok({"acked": 0})
    # Delivery telemetry only: the app decides whether to show a notice, never this flag.
    mark_notice_seen(notice["id"], device_id)
    return ok({"acked": notice["id"]})

# Admin-only (protected by secret) - used by bot or external tools
async def admin_stats(request):
    if not check_secret(request):
        return err("unauthorized", 401)
    notice = latest_notice()
    return ok({
        "users": count_users(),
        "ads": ad_stats_summary(),
        "usage": usage_summary(),
        "servers": len(list_servers(active_only=False)),
        "fairness": fairness_summary(),
        "notice": {"id": notice["id"], **notice_delivery(notice["id"])} if notice else None,
        "crashes": crash_stats(),
    })

async def admin_list_users(request):
    if not check_secret(request):
        return err("unauthorized", 401)
    limit = int(request.query.get("limit", "50"))
    offset = int(request.query.get("offset", "0"))
    return ok({"users": list_users(limit, offset), "total": count_users()})

def create_api_app():
    app = web.Application()
    app.router.add_get("/health", health)
    app.router.add_post("/api/v1/register", register_device)
    app.router.add_get("/api/v1/servers", get_servers)
    app.router.add_get("/api/v1/profile", get_profile)
    app.router.add_post("/api/v1/usage", report_usage)
    app.router.add_post("/api/v1/heartbeat", heartbeat)
    app.router.add_post("/api/v1/crash", report_crash)
    app.router.add_get("/api/v1/ad", get_ad)
    app.router.add_post("/api/v1/ad/click", ad_click)
    app.router.add_post("/api/v1/ad/seen", ad_seen)
    app.router.add_get("/api/v1/channel/status", channel_status)
    app.router.add_get("/api/v1/notice", get_notice)
    app.router.add_post("/api/v1/notice/ack", ack_notice)
    app.router.add_get("/api/v1/admin/stats", admin_stats)
    app.router.add_get("/api/v1/admin/users", admin_list_users)
    app.router.add_get("/api/v1/admin/crashes", admin_crashes)
    return app
