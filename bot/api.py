import os
import json
import time
import hmac
import asyncio
import hashlib
import random
from datetime import datetime, timedelta
from aiohttp import web
import db as dbm
import panel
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
    UI_STRING_KEYS, SLOT_RE, GiB,
    try_first_claim, add_quota_gb, extend_expiry_days, remaining_for,
    wheel_segments, last_spin, record_spin,
    get_ui_strings, get_ui_stickers,
    has_ad_impression, ad_reward_today,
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
    # Free first-install grant, remembered server-side by fingerprint: reinstall / clear-data /
    # new device_id all land on the same claim key and get nothing extra.
    fp = (body.get("fp") or "").strip()
    claim = try_first_claim(fp, device_id, client_ip)
    known = get_user_by_device(device_id) is not None or bool(legacy and get_user_by_device(legacy))
    grant_gb = None
    if not known:
        if claim["granted"]:
            grant_gb = claim["gb"]
        elif claim["reason"] in ("already", "suspicious"):
            grant_gb = 0.0  # row is created, quota is not topped up
    user = upsert_user(device_id, lang=lang, name=name, info=info, ip=client_ip, grant_gb=grant_gb)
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
    if grant_gb and get_setting("panel_auto_assign", "1") == "1":
        # Volume is only real once it lives on the user's own client; never block /register on it.
        try:
            asyncio.create_task(panel.assign(device_id, claim["gb"], source="manual"))
        except Exception:
            pass
    return ok({"user": user, "settings": public_settings, "identity_merged": merged, "claim": claim})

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


# --- App texts & stickers (live theming, no APK needed) ---
async def get_ui(request):
    """Only rows actually set by the admin; absent keys stay at the APK's built-in default."""
    strings = get_ui_strings()
    wanted = {k for k, _, _ in UI_STRING_KEYS}
    stickers = {}
    for r in get_ui_stickers():
        if SLOT_RE.match(r["slot"] or ""):
            stickers[r["slot"]] = {"name": r["name"] or r["slot"],
                                   "json_url": f"/files/stickers/{r['slot']}.json",
                                   "updated_at": r["updated_at"] or ""}
    return ok({"strings": {k: v for k, v in strings.items() if k in wanted},
               "stickers": stickers, "ts": int(time.time())})


async def sticker_file(request):
    """Serves an admin-converted Lottie JSON. Slot is whitelist-validated, so no path traversal."""
    name = request.match_info.get("name", "")
    if not name.endswith(".json"):
        return err("not found", 404)
    slot = name[:-5]
    if not SLOT_RE.match(slot):
        return err("bad slot", 400)
    path = os.path.realpath(os.path.join(dbm.sticker_dir(), slot + ".json"))
    if not os.path.isfile(path):
        return err("not found", 404)
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return err("not found", 404)
    return web.Response(body=data, content_type="application/json",
                        headers={"Cache-Control": "no-cache, must-revalidate"})


# --- Prize wheel ---
def _wheel_state(device_id):
    enabled = get_setting("wheel_enabled", "1") == "1"
    cooldown_h = max(1, dbm._int_setting("wheel_cooldown_h", 48))
    last = last_spin(device_id)
    next_in = 0
    if last and last.get("created_at"):
        try:
            stamp = datetime.fromisoformat(last["created_at"].rstrip("Z"))
            left = (stamp + timedelta(hours=cooldown_h) - datetime.utcnow()).total_seconds()
            next_in = max(0, int(left))
        except ValueError:
            pass
    return enabled, cooldown_h, last, next_in


async def get_wheel(request):
    device_id = request.headers.get("X-Device-Id", "")
    if not device_id:
        return err("X-Device-Id required", 401)
    enabled, cooldown_h, last, next_in = _wheel_state(device_id)
    segments = wheel_segments()
    last_out = None
    if last:
        last_out = {"slot": last["slot"], "label": last["label"] or "", "at": last["created_at"] or ""}
    return ok({"enabled": enabled, "available": enabled and next_in == 0, "next_in_s": next_in,
               "cooldown_h": cooldown_h, "segments": segments, "last": last_out})


async def wheel_spin(request):
    """The RNG runs here, never on the phone; the cooldown is per device, server-side."""
    device_id = request.headers.get("X-Device-Id", "")
    if not device_id:
        return err("X-Device-Id required", 401)
    enabled, cooldown_h, last, next_in = _wheel_state(device_id)
    if not enabled:
        return web.json_response({"ok": False, "error": "off"}, status=400)
    if next_in > 0:
        return web.json_response({"ok": False, "error": "cooldown", "next_in_s": next_in}, status=429)
    user = get_user_by_device(device_id)
    if not user:
        return err("unknown device", 404)
    segments = [s for s in wheel_segments() if float(s.get("weight") or 0) > 0] or wheel_segments()
    weights = [max(0, float(s.get("weight") or 0)) for s in segments]
    seg = random.choices(segments, weights=weights, k=1)[0]
    kind = seg.get("kind") or "none"
    amount = float(seg.get("amount") or 0)
    ep = "none"
    panel_error = ""
    try:
        if kind == "gb" and amount > 0:
            user = add_quota_gb(device_id, amount) or user
            record_spin(device_id, seg)
            if get_setting("panel_auto_assign", "1") == "1":
                r = await panel.assign(device_id, max(0, int(user.get("quota_bytes") or 0)) / GiB, source="wheel")
                ep, panel_error = r["endpoint"], r["panel_error"]
            else:
                ep = "none"
        elif kind == "days" and amount > 0:
            extend_expiry_days(device_id, amount)
            record_spin(device_id, seg)
            user = get_user_by_device(device_id) or user
        elif kind == "endpoint":
            record_spin(device_id, seg)
            r = await panel.assign(device_id, max(0, int(user.get("quota_bytes") or 0)) / GiB, source="wheel")
            ep, panel_error = r["endpoint"], r["panel_error"]
        else:
            record_spin(device_id, seg)
    except Exception as e:
        # A prize is already rolled and recorded; an unreachable panel must not 500 the app.
        panel_error = panel_error or str(e)[:160]
        ep = ep if ep in ("created", "exists") else "failed"
    quota_after = int(user.get("quota_bytes") or 0)
    return ok({"slot": int(seg["i"]), "label": seg.get("label") or "", "emoji": seg.get("emoji") or "",
               "kind": kind, "amount": amount, "quota_after": quota_after, "endpoint": ep,
               "panel_error": panel_error, "remaining_bytes": remaining_for(user)})


# --- Full-screen ad reward ---
FULL_SCREEN_PLACEMENTS = ("connect_full", "disconnect_full")


async def ad_reward(request):
    """Watching a full-screen ad pays volume; every rule below is checked server-side."""
    device_id = request.headers.get("X-Device-Id", "")
    if not device_id:
        return err("X-Device-Id required", 401)
    try:
        body = await request.json()
    except Exception:
        body = {}
    if get_setting("ad_enabled", "1") == "0" or get_setting("connect_ad_enabled", "1") == "0":
        return web.json_response({"ok": False, "error": "off"}, status=400)
    placement = (body.get("placement") or "").strip()
    if placement not in FULL_SCREEN_PLACEMENTS:
        # Only full-screen placements pay; a banner view cannot farm volume.
        return web.json_response({"ok": False, "error": "no_ad"}, status=400)
    try:
        ad_id = int(body.get("ad_id") or 0)
        watched = int(body.get("watched_ms") or 0)
    except (TypeError, ValueError):
        return web.json_response({"ok": False, "error": "no_ad"}, status=400)
    min_ms = max(1000, dbm._int_setting("ad_reward_min_ms", 12000))
    if watched < min_ms:
        return web.json_response({"ok": False, "error": "too_short"}, status=400)
    cap = dbm._int_setting("ad_reward_daily_cap", 3)
    if cap > 0 and ad_reward_today(device_id) >= cap:
        return web.json_response({"ok": False, "error": "cap"}, status=429)
    if not ad_id or not has_ad_impression(ad_id, device_id):
        # No logged impression for THIS ad and device => it was never actually served here.
        return web.json_response({"ok": False, "error": "no_ad"}, status=400)
    user = get_user_by_device(device_id)
    if not user:
        return err("unknown device", 404)
    gb = float(get_setting("ad_reward_gb", "1") or 1)
    user = add_quota_gb(device_id, gb) or user
    record_ad_event(ad_id, placement, "reward", device_id)
    r = {"endpoint": "none", "panel_error": ""}
    if get_setting("panel_auto_assign", "1") == "1":
        r = await panel.assign(device_id, max(0, int(user.get("quota_bytes") or 0)) / GiB, source="ad")
    return ok({"granted_gb": gb, "quota_after": int(user.get("quota_bytes") or 0),
               "remaining_bytes": remaining_for(user), "endpoint": r["endpoint"]})


# --- The device's own private client (link only, never panel credentials) ---
async def get_endpoint(request):
    device_id = request.headers.get("X-Device-Id", "")
    if not device_id:
        return err("X-Device-Id required", 401)
    ep = dbm.get_endpoint(device_id)
    if not ep or not ep.get("link"):
        return ok({"has": False})
    user = get_user_by_device(device_id)
    proto = ep["link"].split("://", 1)[0] if "://" in (ep["link"] or "") else "vless"
    return ok({"has": True, "link": ep["link"], "label": "اختصاصی",
               "protocol": proto,
               "source": ep.get("source") or "wheel",
               "remaining_bytes": remaining_for(user),
               "expires_at": ep.get("expires_at") or (user or {}).get("expires_at") or None})


# --- Speed test pipes for the app's "تست" tab ---
async def speedtest_download(request):
    try:
        size = int(request.query.get("size", "1048576"))
    except (TypeError, ValueError):
        size = 1048576
    size = max(1024, min(size, 16 * 1024 * 1024))
    resp = web.StreamResponse(status=200, headers={
        "Content-Type": "application/octet-stream",
        "Content-Length": str(size),
        "Cache-Control": "no-store",
    })
    await resp.prepare(request)
    sent = 0
    try:
        while sent < size:
            chunk = os.urandom(min(65536, size - sent))
            await resp.write(chunk)
            sent += len(chunk)
    except Exception:
        return resp
    await resp.write_eof()
    return resp


async def speedtest_upload(request):
    try:
        size = int(request.query.get("size", "0"))
    except (TypeError, ValueError):
        size = 0
    received = 0
    async for chunk in request.content.iter_chunked(65536):
        received += len(chunk)
        if size and received >= size:
            break
    return ok({"received": received})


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
    app.router.add_get("/api/v1/ui", get_ui)
    app.router.add_get("/files/stickers/{name}", sticker_file)
    app.router.add_get("/api/v1/wheel", get_wheel)
    app.router.add_post("/api/v1/wheel/spin", wheel_spin)
    app.router.add_post("/api/v1/ad/reward", ad_reward)
    app.router.add_get("/api/v1/endpoint", get_endpoint)
    app.router.add_get("/api/v1/speedtest", speedtest_download)
    app.router.add_post("/api/v1/speedtest", speedtest_upload)
    app.router.add_get("/api/v1/admin/stats", admin_stats)
    app.router.add_get("/api/v1/admin/users", admin_list_users)
    app.router.add_get("/api/v1/admin/crashes", admin_crashes)
    return app
