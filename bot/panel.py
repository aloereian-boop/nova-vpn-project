"""3x-ui / x-ui client: gives each device its OWN panel client (private server).

Every external call is wrapped: a wrong URL, a dead panel or a changed API must surface as a
clean Persian reason string, never as an exception reaching the bot or the device API.
Credentials only ever live here and in the `panels` table — no device endpoint reads them.
"""
import json
import base64
import hashlib
import uuid
from urllib.parse import quote
from aiohttp import ClientSession, CookieJar, ClientTimeout

import db

TIMEOUT = ClientTimeout(total=15)


def _norm(base):
    base = (base or "").strip().rstrip("/")
    if not base:
        return ""
    if not base.startswith(("http://", "https://")):
        base = "https://" + base
    return base


def _reason(e):
    text = str(e).replace("\n", " ").strip()
    return (text or e.__class__.__name__)[:160]


async def login(base, user, pw):
    """Returns (session, None) on success — the caller owns the cookie'd session — or (None, reason)."""
    url = _norm(base)
    if not url:
        return None, "آدرس پنل خالی است"
    s = ClientSession(cookie_jar=CookieJar(unsafe=True), timeout=TIMEOUT)
    try:
        async with s.post(url + "/login",
                          data={"username": user or "", "password": pw or ""}) as r:
            j = await r.json(content_type=None)
        if isinstance(j, dict) and j.get("success") is True and len(s.cookie_jar):
            return s, None
        msg = (j or {}).get("msg") if isinstance(j, dict) else None
        return None, str(msg or "ورود ناموفق (یوزرنیم/پسورد یا آدرس اشتباه است)")[:160]
    except Exception as e:
        await s.close()
        return None, _reason(e)


async def _api(base, user, pw, method, path, **kw):
    """login + one call + close, all errors folded into (False, reason)."""
    s, why = await login(base, user, pw)
    if s is None:
        return False, why
    try:
        async with s.request(method, _norm(base) + path, **kw) as r:
            j = await r.json(content_type=None)
        if not isinstance(j, dict):
            return False, "پاسخ غیرمنتظره از پنل"
        if j.get("success") is not True:
            return False, str(j.get("msg") or "پنل خطا داد")[:160]
        return True, j.get("obj")
    except Exception as e:
        return False, _reason(e)
    finally:
        await s.close()


async def list_inbounds(base, user="", pw=""):
    if not user:
        p = db.get_panel()
        base, user, pw = (p or {}).get("base_url", base), (p or {}).get("username", ""), (p or {}).get("password", "")
    ok, obj = await _api(base, user, pw, "GET", "/panel/api/inbounds/list")
    if not ok:
        return False, obj
    out = []
    for row in obj or []:
        try:
            out.append({"id": int(row.get("id")), "port": row.get("port"),
                        "protocol": (row.get("protocol") or "").lower(),
                        "remark": row.get("remark") or "",
                        "settings": row.get("settings") or "{}",
                        "streamSettings": row.get("streamSettings") or "{}"})
        except Exception:
            continue
    return True, out


async def add_client(base, user, pw, inbound_id, client):
    body = {"settings": json.dumps({"clients": [client]})}
    return await _api(base, user, pw, "POST", f"/panel/api/inbounds/addClient/{int(inbound_id)}", json=body)


async def update_client(base, uuid_or_email, client=None, user="", pw="", panel=None):
    p = panel or db.get_panel()
    base = base or (p or {}).get("base_url", "")
    user = user or (p or {}).get("username", "")
    pw = pw or (p or {}).get("password", "")
    return await _api(base, user, pw, "POST",
                      f"/panel/api/inbounds/updateClient/{quote(str(uuid_or_email), safe='')}", json=client or {})


async def del_client(base, user, pw, inbound_id, client_uuid):
    return await _api(base, user, pw, "POST",
                      f"/panel/api/inbounds/delClient/{int(inbound_id)}/{quote(str(client_uuid), safe='')}")


def client_json(protocol, key, email, total_gb, limit_ip):
    """The addClient/updateClient body 3x-ui expects, per protocol."""
    proto = (protocol or "vless").lower()
    common = {"email": email, "limitIp": int(limit_ip or 1),
              "totalGB": int(float(total_gb) * db.GiB), "expiryTime": 0, "enable": True}
    if proto == "trojan":
        return {"password": key, **common}
    if proto == "vmess":
        return {"id": key, "agent": "", **common}
    return {"id": key, "tls": "", "flow": "", "subnet": "", **common}


def build_link(protocol, host, port, key, inbound_row, email=""):
    """Mirror the link 3x-ui itself produces. host comes from panel_server_host, NEVER the panel URL."""
    proto = (protocol or "vless").lower()
    try:
        ss = json.loads((inbound_row or {}).get("streamSettings") or "{}")
    except Exception:
        ss = {}
    try:
        st = json.loads((inbound_row or {}).get("settings") or "{}")
    except Exception:
        st = {}
    c0 = (st.get("clients") or [{}])[0] if st.get("clients") else {}
    net = ss.get("network") or "tcp"
    sec = ss.get("security") or "none"
    tls = ss.get("tlsSettings") or {}
    reality = ss.get("realitySettings") or {}
    ws = ss.get("wsSettings") or {}
    grpc = ss.get("grpcSettings") or {}
    sni = tls.get("serverName") or ""
    if not sni:
        names = reality.get("serverNames") or ""
        sni = (names[0] if isinstance(names, list) and names else (names if isinstance(names, str) else ""))
    params = []
    if proto == "vless":
        params.append(("encryption", "none"))
        if sec != "none":
            params.append(("security", sec))
        if sec == "reality":
            params.append(("pbk", reality.get("publicKey") or ""))
            params.append(("sid", ",".join(reality.get("shortIds") or [])))
        params += [("type", net),
                   ("host", ws.get("host") or ""),
                   ("path", ws.get("path") or grpc.get("serviceName") or ""),
                   ("sni", sni),
                   ("fp", tls.get("fingerprint") or reality.get("fingerprint") or c0.get("flowFingerprint") or ""),
                   ("aid", str(c0.get("aid", "") or "")),
                   ("seed", str(c0.get("seed", "") or "")),
                   ("flow", c0.get("flow") or "")]
        q = "&".join(f"{k}={quote(str(v), safe='')}" for k, v in params if v != "")
        return f"vless://{key}@{host}:{port}?{q}#{quote(email or 'client')}"
    if proto == "trojan":
        params = [("type", net), ("host", ws.get("host") or ""),
                  ("path", ws.get("path") or grpc.get("serviceName") or ""),
                  ("sni", sni), ("security", sec if sec != "none" else "")]
        q = "&".join(f"{k}={quote(str(v), safe='')}" for k, v in params if v != "")
        return f"trojan://{key}@{host}:{port}?{q}#{quote(email or 'client')}"
    vm = {"v": "2", "ps": email or "client", "add": host, "port": str(port), "id": key,
          "aid": str(c0.get("aid", 0) or 0), "scys": "", "net": net,
          "type": "", "host": ws.get("host") or "", "path": ws.get("path") or grpc.get("serviceName") or "",
          "tls": "tls" if sec in ("tls", "reality") else ""}
    return "vmess://" + base64.b64encode(json.dumps(vm, ensure_ascii=False).encode()).decode()


def _identity(device_id):
    """Stable per device: a reinstall reuses the SAME uuid/email, so no orphan client leaks."""
    h = hashlib.sha256((device_id or "").encode()).hexdigest()
    return "ay-" + h[:10], str(uuid.uuid5(uuid.NAMESPACE_OID, "vpn-endpoint:" + (device_id or "")))


async def ensure_endpoint(device_id, gb, source="wheel"):
    """Create (or refresh) this device's own client on the panel; store it in user_endpoints.
    Returns (True, link) / (False, reason)."""
    if db.get_setting("panel_enabled", "0") != "1":
        return False, "پنل غیرفعال است"
    p = db.get_panel()
    if not p or not p.get("base_url"):
        return False, "هیچ پنلی ثبت نشده"
    email, cid = _identity(device_id)
    proto = (p.get("protocol") or "vless").lower()
    limit_ip = db._int_setting("panel_limit_ip", 1)
    gb = float(gb or 0)
    okl, s = await login(p["base_url"], p["username"], p["password"])
    if not okl:
        return False, s
    try:
        inbound_row = None
        inbound_id = int(p.get("inbound_id") or 0)
        okl, inbounds = await list_inbounds_with(s, p["base_url"])
        if okl:
            match = next((r for r in inbounds if r["id"] == inbound_id), None) if inbound_id else \
                next((r for r in inbounds if r["protocol"] == proto), None)
            if match is None and inbound_id:
                return False, f"inbound {inbound_id} روی پنل پیدا نشد"
            if match is None:
                return False, "هیچ inbound متناسب با پروتکل پنل وجود ندارد"
            inbound_row = match
            inbound_id = match["id"]
        key = email if proto == "trojan" else cid
        cli = client_json(proto, key, email, gb, limit_ip)
        okc, why = await add_client_with(s, p["base_url"], inbound_id, cli)
        if not okc:
            # already there (e.g. after a wipe of our DB): push an update instead of failing
            oku, why2 = await _api_update(s, p["base_url"], key, cli)
            if not oku:
                return False, f"ساخت کلاینت ناموفق: {why or why2}"
        host = (db.get_setting("panel_server_host", "") or "").strip()
        if not host:
            return False, "آدرس اتصال (panel_server_host) تنظیم نشده"
        port = (inbound_row or {}).get("port") or p.get("port") or 443
        link = build_link(proto, host, port, key, inbound_row or {}, email)
        db.save_endpoint(device_id, panel_id=p["id"], inbound_id=inbound_id, client_uuid=cid,
                         email=email, link=link, source=source, granted_bytes=int(gb * db.GiB), synced=1)
        return True, link
    finally:
        await s.close()


async def list_inbounds_with(s, base):
    try:
        async with s.get(_norm(base) + "/panel/api/inbounds/list") as r:
            j = await r.json(content_type=None)
        if not isinstance(j, dict) or j.get("success") is not True:
            return False, "لیست inbound ناموفق"
        out = [{"id": int(row.get("id")), "port": row.get("port"),
                "protocol": (row.get("protocol") or "").lower(), "remark": row.get("remark") or "",
                "settings": row.get("settings") or "{}", "streamSettings": row.get("streamSettings") or "{}"}
               for row in (j.get("obj") or [])]
        return True, out
    except Exception as e:
        return False, _reason(e)


async def add_client_with(s, base, inbound_id, cli):
    try:
        async with s.post(_norm(base) + f"/panel/api/inbounds/addClient/{int(inbound_id)}",
                          json={"settings": json.dumps({"clients": [cli]})}) as r:
            j = await r.json(content_type=None)
        if isinstance(j, dict) and j.get("success") is True:
            return True, ""
        return False, str((j or {}).get("msg") if isinstance(j, dict) else "پاسخ نامعتبر")[:160]
    except Exception as e:
        return False, _reason(e)


async def _api_update(s, base, key, cli):
    try:
        async with s.post(_norm(base) + f"/panel/api/inbounds/updateClient/{quote(str(key), safe='')}",
                          json=cli) as r:
            j = await r.json(content_type=None)
        if isinstance(j, dict) and j.get("success") is True:
            return True, ""
        return False, str((j or {}).get("msg") if isinstance(j, dict) else "پاسخ نامعتبر")[:160]
    except Exception as e:
        return False, _reason(e)


async def assign(device_id, gb, source="wheel"):
    """Grant-path entry: never raises, tells the API which endpoint status to report."""
    try:
        if db.get_setting("panel_enabled", "0") != "1":
            return {"endpoint": "none", "panel_error": ""}
        existing = db.get_endpoint(device_id)
        if existing and existing.get("link"):
            ok, why = await sync_quota(device_id)
            return {"endpoint": "exists", "panel_error": "" if ok else why}
        ok, link = await ensure_endpoint(device_id, gb, source=source)
        return {"endpoint": "created" if ok else "failed", "panel_error": "" if ok else link}
    except Exception as e:
        return {"endpoint": "failed", "panel_error": _reason(e)}


async def sync_quota(device_id):
    """Push the user's CURRENT quota_bytes into their own panel client (the volume they bought)."""
    try:
        if db.get_setting("panel_enabled", "0") != "1":
            return False, "پنل غیرفعال است"
        ep = db.get_endpoint(device_id)
        if not ep or not ep.get("link"):
            return False, "کلاینت اختصاصی ندارد"
        user = db.get_user_by_device(device_id)
        if not user:
            return False, "کاربر پیدا نشد"
        p = db.get_panel(ep["panel_id"] or None)
        if not p:
            return False, "پنل ثبت‌شده پیدا نشد"
        proto = (p.get("protocol") or "vless").lower()
        key = ep["email"] if proto == "trojan" else ep["client_uuid"]
        cli = client_json(proto, key, ep["email"],
                          max(0, int(user["quota_bytes"] or 0)) / db.GiB,
                          db._int_setting("panel_limit_ip", 1))
        ok, why = await _api(_norm(p["base_url"]), p["username"], p["password"], "POST",
                             f"/panel/api/inbounds/updateClient/{quote(str(key), safe='')}", json=cli)
        if ok:
            db.save_endpoint(device_id, synced=1, granted_bytes=int(user["quota_bytes"] or 0))
        return ok, "" if ok else str(why)
    except Exception as e:
        return False, _reason(e)
