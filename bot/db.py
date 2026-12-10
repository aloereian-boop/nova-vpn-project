import os
import json
import time
import uuid
import hmac
import hashlib
import secrets
import sqlite3
from datetime import datetime, timedelta
from contextlib import contextmanager

DB_PATH = os.environ.get("DB_PATH", "data/vpn.db")

def now_iso():
    return datetime.utcnow().isoformat() + "Z"

def init_db():
    os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
    with db() as con:
        cur = con.cursor()
        cur.executescript("""
        PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS admins (
            user_id INTEGER PRIMARY KEY,
            role TEXT DEFAULT 'owner',
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS users (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT UNIQUE,
            tg_id INTEGER,
            name TEXT,
            lang TEXT DEFAULT 'fa',
            quota_bytes INTEGER DEFAULT 0,
            used_bytes INTEGER DEFAULT 0,
            is_blocked INTEGER DEFAULT 0,
            created_at TEXT,
            last_seen TEXT
        );
        CREATE TABLE IF NOT EXISTS servers (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            protocol TEXT NOT NULL,
            config TEXT NOT NULL,
            country TEXT DEFAULT '',
            flag TEXT DEFAULT '',
            is_active INTEGER DEFAULT 1,
            sort_order INTEGER DEFAULT 0,
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS settings (
            key TEXT PRIMARY KEY,
            value TEXT
        );
        CREATE TABLE IF NOT EXISTS ads (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            type TEXT NOT NULL, -- 'google' or 'manual'
            placement TEXT NOT NULL, -- 'top' 'connect' 'notification'
            enabled INTEGER DEFAULT 1,
            title TEXT DEFAULT '',
            body TEXT DEFAULT '',
            image_url TEXT DEFAULT '',
            click_url TEXT DEFAULT '',
            admob_app_id TEXT DEFAULT '',
            admob_unit_id TEXT DEFAULT '',
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS ad_stats (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ad_id INTEGER,
            placement TEXT,
            event TEXT, -- 'impression' 'click'
            device_id TEXT,
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS usage_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT,
            bytes_up INTEGER DEFAULT 0,
            bytes_down INTEGER DEFAULT 0,
            created_at TEXT
        );
        """)
        # defaults
        defaults = {
            "default_quota_gb": "5",
            "app_name": "MITARSOM VPN",
            "support_username": "",
            "force_join_channel": "",
            "welcome_fa": "به MITARSOM VPN خوش آمدید",
            "welcome_en": "Welcome to MITARSOM VPN",
            "ad_enabled": "1",
            "notif_ad_enabled": "1",
            "connect_ad_enabled": "1",
            "top_banner_enabled": "1",
            "default_lang": "fa",
            "maintenance": "0",
            "app_theme": "aurora",
            "nav_top": "",
            "nav_bottom": "",
            "verify_join": "1",
            "broadcast_id": "0",
            "broadcast_text": "",
            "broadcast_url": "",
            "bot_username": "",
        }
        for k,v in defaults.items():
            cur.execute("INSERT OR IGNORE INTO settings(key,value) VALUES(?,?)", (k,v))
        for col, decl in (
            ("tg_id", "INTEGER"),
            ("device_info", "TEXT DEFAULT ''"),
            ("model", "TEXT DEFAULT ''"),
            ("brand", "TEXT DEFAULT ''"),
            ("android", "TEXT DEFAULT ''"),
            ("app_version", "TEXT DEFAULT ''"),
            ("network", "TEXT DEFAULT ''"),
            ("battery", "TEXT DEFAULT ''"),
            ("ip", "TEXT DEFAULT ''"),
        ):
            try:
                cur.execute(f"ALTER TABLE users ADD COLUMN {col} {decl}")
            except sqlite3.OperationalError:
                pass  # already present
        con.commit()

@contextmanager
def db():
    con = sqlite3.connect(DB_PATH)
    con.row_factory = sqlite3.Row
    try:
        yield con
    finally:
        con.close()

def get_setting(key, default=None):
    with db() as con:
        row = con.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
        return row["value"] if row else default

def set_setting(key, value):
    with db() as con:
        con.execute("INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", (key, str(value)))
        con.commit()

def all_settings():
    with db() as con:
        rows = con.execute("SELECT key,value FROM settings").fetchall()
        return {r["key"]: r["value"] for r in rows}

def is_admin(user_id: int) -> bool:
    # owner is always admin via env
    owner = os.environ.get("OWNER_ID", "").strip()
    if owner and str(user_id) == owner:
        return True
    with db() as con:
        row = con.execute("SELECT 1 FROM admins WHERE user_id=?", (user_id,)).fetchone()
        return bool(row)

def add_admin(user_id: int, role="admin"):
    with db() as con:
        con.execute("INSERT OR REPLACE INTO admins(user_id,role,created_at) VALUES(?,?,?)", (user_id, role, now_iso()))
        con.commit()

def remove_admin(user_id: int):
    with db() as con:
        con.execute("DELETE FROM admins WHERE user_id=?", (user_id,))
        con.commit()

def list_admins():
    with db() as con:
        return [dict(r) for r in con.execute("SELECT * FROM admins ORDER BY created_at DESC").fetchall()]

# Users
def upsert_user(device_id: str, lang="fa", name="", info=None, tg_id=None, ip=""):
    info = info or {}
    cols = {
        "device_info": json.dumps(info, ensure_ascii=False) if info else "",
        "model": str(info.get("model", "") or ""),
        "brand": str(info.get("brand", "") or info.get("manufacturer", "") or ""),
        "android": str(info.get("android", "") or ""),
        "app_version": str(info.get("app_version", "") or ""),
        "network": str(info.get("network", "") or ""),
        "battery": str(info.get("battery", "") or ""),
        "ip": str(ip or ""),
    }
    with db() as con:
        row = con.execute("SELECT * FROM users WHERE device_id=?", (device_id,)).fetchone()
        if row:
            sets, vals = ["last_seen=?", "lang=?"], [now_iso(), lang or row["lang"]]
            for k, v in cols.items():
                if v:
                    sets.append(f"{k}=?")
                    vals.append(v)
            if tg_id:
                sets.append("tg_id=?")
                vals.append(int(tg_id))
            vals.append(device_id)
            con.execute(f"UPDATE users SET {', '.join(sets)} WHERE device_id=?", vals)
            con.commit()
            return dict(con.execute("SELECT * FROM users WHERE device_id=?", (device_id,)).fetchone())
        quota_gb = float(get_setting("default_quota_gb", "5") or 5)
        quota_bytes = int(quota_gb * 1024 * 1024 * 1024)
        record = {
            "device_id": device_id, "name": name, "lang": lang, "quota_bytes": quota_bytes,
            "used_bytes": 0, "is_blocked": 0, "created_at": now_iso(), "last_seen": now_iso(),
            "tg_id": tg_id,
        }
        record.update(cols)
        keys = list(record.keys())
        con.execute(
            "INSERT INTO users(%s) VALUES(%s)" % (",".join(keys), ",".join(["?"] * len(keys))),
            [record[k] for k in keys],
        )
        con.commit()
        return dict(con.execute("SELECT * FROM users WHERE device_id=?", (device_id,)).fetchone())

def get_user_by_device(device_id: str):
    with db() as con:
        row = con.execute("SELECT * FROM users WHERE device_id=?", (device_id,)).fetchone()
        return dict(row) if row else None

def bind_device_tg(device_id: str, tg_id: int, name: str = ""):
    """Links a Telegram account to an app install so channel membership can be verified."""
    with db() as con:
        row = con.execute("SELECT 1 FROM users WHERE device_id=?", (device_id,)).fetchone()
        if row:
            con.execute("UPDATE users SET tg_id=?, last_seen=? WHERE device_id=?", (int(tg_id), now_iso(), device_id))
        else:
            quota_gb = float(get_setting("default_quota_gb", "5") or 5)
            con.execute("""INSERT INTO users(device_id,tg_id,name,lang,quota_bytes,used_bytes,is_blocked,created_at,last_seen)
                           VALUES(?,?,?,?,?,0,0,?,?)""",
                        (device_id, int(tg_id), name, "fa", int(quota_gb * 1024 * 1024 * 1024), now_iso(), now_iso()))
        con.commit()
    return get_user_by_device(device_id)

def get_user(user_id: int):
    with db() as con:
        row = con.execute("SELECT * FROM users WHERE id=?", (int(user_id),)).fetchone()
        return dict(row) if row else None

def bound_tg_ids():
    with db() as con:
        rows = con.execute(
            "SELECT DISTINCT tg_id FROM users WHERE tg_id IS NOT NULL AND is_blocked = 0"
        ).fetchall()
        return [r["tg_id"] for r in rows]


def bound_devices_for_tg(tg_id: int):
    with db() as con:
        rows = con.execute("SELECT device_id FROM users WHERE tg_id=?", (int(tg_id),)).fetchall()
        return [r["device_id"] for r in rows]

def count_bound_users():
    with db() as con:
        total = con.execute("SELECT COUNT(*) c FROM users").fetchone()["c"]
        bound = con.execute("SELECT COUNT(*) c FROM users WHERE tg_id IS NOT NULL AND tg_id != 0").fetchone()["c"]
        return {"total": total, "bound": bound}

def list_users(limit=50, offset=0):
    with db() as con:
        rows = con.execute("SELECT * FROM users ORDER BY id DESC LIMIT ? OFFSET ?", (limit, offset)).fetchall()
        return [dict(r) for r in rows]

def count_users():
    with db() as con:
        return con.execute("SELECT COUNT(*) as c FROM users").fetchone()["c"]

def set_user_quota(device_id: str, quota_gb: float):
    with db() as con:
        con.execute("UPDATE users SET quota_bytes=? WHERE device_id=?", (int(quota_gb*1024*1024*1024), device_id))
        con.commit()

def add_user_usage(device_id: str, up: int, down: int):
    with db() as con:
        con.execute("UPDATE users SET used_bytes = used_bytes + ?, last_seen=? WHERE device_id=?", (int(up)+int(down), now_iso(), device_id))
        con.execute("INSERT INTO usage_logs(device_id,bytes_up,bytes_down,created_at) VALUES(?,?,?,?)", (device_id,int(up),int(down),now_iso()))
        con.commit()

def reset_user_usage(device_id: str):
    with db() as con:
        con.execute("UPDATE users SET used_bytes=0 WHERE device_id=?", (device_id,))
        con.commit()

def set_user_block(device_id: str, blocked: bool):
    with db() as con:
        con.execute("UPDATE users SET is_blocked=? WHERE device_id=?", (1 if blocked else 0, device_id))
        con.commit()

# Servers
def add_server(name, protocol, config, country="", flag="", sort_order=0):
    with db() as con:
        cur = con.execute("""INSERT INTO servers(name,protocol,config,country,flag,is_active,sort_order,created_at)
                             VALUES(?,?,?,?,?,1,?,?)""", (name,protocol,config,country,flag,sort_order,now_iso()))
        con.commit()
        return cur.lastrowid

def update_server(server_id, **fields):
    allowed = {"name","protocol","config","country","flag","is_active","sort_order"}
    sets = []
    vals = []
    for k,v in fields.items():
        if k in allowed:
            sets.append(f"{k}=?")
            vals.append(v)
    if not sets: return
    vals.append(server_id)
    with db() as con:
        con.execute(f"UPDATE servers SET {', '.join(sets)} WHERE id=?", vals)
        con.commit()

def delete_server(server_id):
    with db() as con:
        con.execute("DELETE FROM servers WHERE id=?", (server_id,))
        con.commit()

def get_server(server_id):
    with db() as con:
        row = con.execute("SELECT * FROM servers WHERE id=?", (server_id,)).fetchone()
        return dict(row) if row else None

def list_servers(active_only=False):
    with db() as con:
        q = "SELECT * FROM servers"
        if active_only:
            q += " WHERE is_active=1"
        q += " ORDER BY sort_order ASC, id DESC"
        return [dict(r) for r in con.execute(q).fetchall()]

# Ads
def upsert_ad(ad_type, placement, enabled, title="", body="", image_url="", click_url="", admob_app_id="", admob_unit_id="", ad_id=None):
    with db() as con:
        if ad_id:
            con.execute("""UPDATE ads SET type=?,placement=?,enabled=?,title=?,body=?,image_url=?,click_url=?,admob_app_id=?,admob_unit_id=? WHERE id=?""",
                        (ad_type,placement,int(enabled),title,body,image_url,click_url,admob_app_id,admob_unit_id,ad_id))
            con.commit()
            return ad_id
        cur = con.execute("""INSERT INTO ads(type,placement,enabled,title,body,image_url,click_url,admob_app_id,admob_unit_id,created_at)
                             VALUES(?,?,?,?,?,?,?,?,?,?)""",
                          (ad_type,placement,int(enabled),title,body,image_url,click_url,admob_app_id,admob_unit_id,now_iso()))
        con.commit()
        return cur.lastrowid

def list_ads(placement=None):
    with db() as con:
        if placement:
            rows = con.execute("SELECT * FROM ads WHERE placement=? ORDER BY id DESC", (placement,)).fetchall()
        else:
            rows = con.execute("SELECT * FROM ads ORDER BY id DESC").fetchall()
        return [dict(r) for r in rows]

def delete_ad(ad_id):
    with db() as con:
        con.execute("DELETE FROM ads WHERE id=?", (ad_id,))
        con.commit()

def get_active_ad(placement):
    with db() as con:
        row = con.execute("SELECT * FROM ads WHERE placement=? AND enabled=1 ORDER BY id DESC LIMIT 1", (placement,)).fetchone()
        return dict(row) if row else None

def record_ad_event(ad_id, placement, event, device_id=""):
    with db() as con:
        con.execute("INSERT INTO ad_stats(ad_id,placement,event,device_id,created_at) VALUES(?,?,?,?,?)",
                    (ad_id, placement, event, device_id, now_iso()))
        con.commit()

def ad_stats_summary():
    with db() as con:
        rows = con.execute("""
            SELECT placement,
                   SUM(CASE WHEN event='impression' THEN 1 ELSE 0 END) as impressions,
                   SUM(CASE WHEN event='click' THEN 1 ELSE 0 END) as clicks
            FROM ad_stats GROUP BY placement
        """).fetchall()
        by_placement = {r["placement"]: {"impressions": r["impressions"] or 0, "clicks": r["clicks"] or 0} for r in rows}
        total = con.execute("""
            SELECT
              SUM(CASE WHEN event='impression' THEN 1 ELSE 0 END) as impressions,
              SUM(CASE WHEN event='click' THEN 1 ELSE 0 END) as clicks
            FROM ad_stats
        """).fetchone()
        return {
            "total_impressions": (total["impressions"] or 0),
            "total_clicks": (total["clicks"] or 0),
            "by_placement": by_placement
        }

def usage_summary():
    with db() as con:
        total = con.execute("SELECT COALESCE(SUM(bytes_up+bytes_down),0) as t FROM usage_logs").fetchone()["t"]
        today = datetime.utcnow().strftime("%Y-%m-%d")
        today_t = con.execute("SELECT COALESCE(SUM(bytes_up+bytes_down),0) as t FROM usage_logs WHERE created_at LIKE ?", (today+"%",)).fetchone()["t"]
        return {"total_bytes": total, "today_bytes": today_t}

