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
    ad_stats_summary, usage_summary
)

API_SECRET = os.environ.get("API_SECRET", "change-me-secret")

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
    user = upsert_user(device_id, lang=lang, name=name)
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
    }
    return ok({"user": user, "settings": public_settings})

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
    return ok({"remaining_bytes": remaining, "used_bytes": user["used_bytes"], "quota_bytes": user["quota_bytes"], "is_blocked": user["is_blocked"]})

async def get_ad(request):
    placement = request.query.get("placement", "top")
    device_id = request.headers.get("X-Device-Id", "")
    ad = get_active_ad(placement)
    if not ad:
        return ok({"ad": None})
    # record impression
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

# Admin-only (protected by secret) - used by bot or external tools
async def admin_stats(request):
    if not check_secret(request):
        return err("unauthorized", 401)
    return ok({
        "users": count_users(),
        "ads": ad_stats_summary(),
        "usage": usage_summary(),
        "servers": len(list_servers(active_only=False)),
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
    app.router.add_get("/api/v1/ad", get_ad)
    app.router.add_post("/api/v1/ad/click", ad_click)
    app.router.add_get("/api/v1/admin/stats", admin_stats)
    app.router.add_get("/api/v1/admin/users", admin_list_users)
    return app
