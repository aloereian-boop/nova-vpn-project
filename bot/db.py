import os
import re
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

GiB = 1024 * 1024 * 1024

# The app reads every on-screen string from /api/v1/ui; anything not in ui_strings stays at the
# APK's built-in default, so this list is the ONLY contract between bot and app text slots.
# (key, Persian label, admin-facing description)
UI_STRING_KEYS = [
    ("app_name", "نام اپ", "همان چیزی که بالای صفحه اصلی نوشته می‌شود."),
    ("tagline", "شعار زیر نام", "یک خط کوتاه زیر نام برنامه."),
    ("subtitle", "زیرعنوان", "متن ریزتر زیر شعار."),
    ("status_off", "وضعیت: قطع", "نوشتهٔ کنار نقطه قرمز وقتی وصل نیستید."),
    ("status_on", "وضعیت: وصل", "نوشتهٔ کنار نقطه سبز وقتی وصل هستید."),
    ("status_connecting", "وضعیت: در حال اتصال", "حین برقراری اتصال نمایش داده می‌شود."),
    ("status_hint_off", "راهنمای حالت قطع", "زیر وضعیت وقتی قطع هستید."),
    ("status_hint_on", "راهنمای حالت وصل", "زیر وضعیت وقتی وصل هستید."),
    ("btn_connect", "دکمه اتصال", "متن دکمه بزرگ اتصال."),
    ("btn_disconnect", "دکمه قطع", "متن دکمه بزرگ قطع."),
    ("quota_title", "عنوان بخش حجم", "تیتر کارت حجم اینترنت."),
    ("quota_fair", "سهم منصفانه", "متن کنار سهم عادلانه هر کاربر."),
    ("server_label", "برچسب سرور", "عنوان انتخابگر سرور."),
    ("server_private", "سرور اختصاصی", "برچسب سرور اختصاصی پنل 3x-ui."),
    ("speed_down", "سرعت دانلود", "عنوان عدد دانلود زنده."),
    ("speed_up", "سرعت آپلود", "عنوان عدد آپلود زنده."),
    ("speed_ping", "برچسب پینگ سرعت", "عنوان پینگ در کارت سرعت."),
    ("ping", "پینگ", "واژهٔ پینگ در نوار وضعیت."),
    ("bar_test", "تب تست سرعت", "متن دکمهٔ نوار پایین: تست سرعت."),
    ("bar_volume", "تب گردونه", "متن دکمهٔ نوار پایین: گردونه حجم."),
    ("bar_channel", "تب کانال تلگرام", "متن دکمهٔ نوار پایین: کانال تلگرام."),
    ("bar_ad", "تب تماشای تبلیغ", "متن دکمهٔ نوار پایین: تماشای تبلیغ."),
    ("ad_button", "دکمه تبلیغ", "متن دکمهٔ تماشای تبلیغ جایزه‌دار."),
    ("ad_reward_hint", "راهنمای جایزه تبلیغ", "زیر دکمه تبلیغ چه حجمی داده می‌شود."),
    ("wheel_title", "عنوان گردونه", "تیتر صفحه گردونه شانس."),
    ("wheel_spin", "دکمه چرخش", "متن دکمهٔ بچرخان."),
    ("wheel_wait", "پیام انتظار", "وقتی هنوز cooldown تمام نشده."),
    ("wheel_empty_prize", "جایزه پوچ", "متن خانهٔ برنده‌نشستن."),
    ("test_title", "عنوان تست سرعت", "تیتر صفحه تست سرعت."),
    ("test_start", "دکمه شروع تست", "متن دکمهٔ شروع."),
    ("test_running", "در حال تست", "متن حین اجرای تست."),
    ("test_down", "تست: دانلود", "عنوان عدد دانلود تست."),
    ("test_up", "تست: آپلود", "عنوان عدد آپلود تست."),
    ("test_ping", "تست: پینگ", "عنوان پینگ تست."),
    ("test_again", "تست دوباره", "متن دکمهٔ تکرار تست."),
    ("menu_title", "عنوان منو", "تیتر صفحه تنظیمات/منو."),
    ("menu_settings", "منو: تنظیمات", "آیتم منو."),
    ("menu_servers", "منو: سرورها", "آیتم منو."),
    ("menu_themes", "منو: تم‌ها", "آیتم منو."),
    ("menu_about", "منو: درباره ما", "آیتم منو."),
    ("menu_reload", "منو: بروزرسانی از سرور", "آیتم منو؛ کش متن و استیکر را خالی می‌کند و همه‌چیز را دوباره از سرور می‌گیرد."),
    ("about_text", "متن کامل درباره ما", "هر چه اینجا بنویسید جای کل متن پنجرهٔ «درباره ما» می‌نشیند؛ لینک t.me داخل آن مستقیم در تلگرام باز می‌شود. خالی بماند، متن پیش‌فرض نمایش داده می‌شود."),
    ("support_label", "پشتیبانی", "برچسب دکمه پشتیبانی."),
    ("channel_label", "کانال", "برچسب دکمه کانال."),
    ("add_volume", "افزودن حجم", "دکمه خرید/دریافت حجم."),
    ("connect", "اتصال", "واژهٔ کوتاه اتصال."),
    ("disconnect", "قطع", "واژهٔ کوتاه قطع."),
    ("connecting", "در حال اتصال", "واژهٔ کوتاه وسط اتصال."),
    ("connected", "وصل شدی", "پیام موفقیت اتصال."),
    ("loading", "در حال بارگذاری", "پیام لودینگ عمومی."),
    ("copy_copied", "کپی شد", "پیام بعد از کپی کردن."),
]

WHEEL_DEFAULTS = [
    # (slot, label, emoji, kind, amount, weight) — دو خانه پوچ تا گردونه صادقانه باشد، اما با وزن کم:
    # قبلاً ۳۸ از ۱۰۲ سهم پوچ بود و کاربر حس می‌کرد هیچ‌وقت نمی‌بَرَد. حالا ≈۱۵٪.
    (0, "۱ گیگابت", "🎁", "gb", 1.0, 20),
    (1, "۵۰۰ مگابایت", "🧲", "gb", 0.5, 22),
    (2, "۲ گیگابت", "🎉", "gb", 2.0, 12),
    (3, "۳ روز بیشتر", "📅", "days", 3.0, 9),
    (4, "پوچ", "🍂", "none", 0.0, 7),
    (5, "پوچ", "💨", "none", 0.0, 6),
    (6, "سرور اختصاصی", "🔗", "endpoint", 1.0, 3),
    (7, "۳ گیگابت", "🚀", "gb", 3.0, 5),
]

STICKER_SLOTS = ["header", "power_on", "power_off", "splash", "wheel", "prize",
                 "test", "volume", "channel", "ad", "servers", "themes", "usage",
                 "about", "support", "reload", "quota", "gift", "phone", "exit"]
SLOT_RE = re.compile(r"^[a-z0-9_]{1,32}$")
_FP_RE = re.compile(r"^[0-9a-f]{64}$")


def data_dir():
    return os.path.dirname(DB_PATH) or "."


def sticker_dir():
    d = os.path.join(data_dir(), "stickers")
    os.makedirs(d, exist_ok=True)
    return d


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
        CREATE TABLE IF NOT EXISTS notices (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            body TEXT NOT NULL,
            url TEXT DEFAULT '',
            created_at TEXT,
            tg_sent INTEGER DEFAULT 0,
            tg_failed INTEGER DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS notice_seen (
            notice_id INTEGER NOT NULL,
            device_id TEXT NOT NULL,
            seen_at TEXT,
            PRIMARY KEY (notice_id, device_id)
        );
        -- Admin wizards live here instead of MemoryStorage so a restart in the middle of a
        -- broadcast or a server entry never loses the half-finished answer.
        CREATE TABLE IF NOT EXISTS fsm_state (
            bot_id INTEGER NOT NULL,
            chat_id INTEGER NOT NULL,
            user_id INTEGER NOT NULL,
            thread_id INTEGER NOT NULL DEFAULT 0,
            connection_id TEXT NOT NULL DEFAULT '',
            destiny TEXT NOT NULL DEFAULT 'default',
            state TEXT,
            updated_at TEXT,
            PRIMARY KEY (bot_id, chat_id, user_id, thread_id, connection_id, destiny)
        );
        CREATE TABLE IF NOT EXISTS fsm_data (
            bot_id INTEGER NOT NULL,
            chat_id INTEGER NOT NULL,
            user_id INTEGER NOT NULL,
            thread_id INTEGER NOT NULL DEFAULT 0,
            connection_id TEXT NOT NULL DEFAULT '',
            destiny TEXT NOT NULL DEFAULT 'default',
            data TEXT NOT NULL DEFAULT '{}',
            updated_at TEXT,
            PRIMARY KEY (bot_id, chat_id, user_id, thread_id, connection_id, destiny)
        );
        CREATE TABLE IF NOT EXISTS crash_logs (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT,
            kind TEXT DEFAULT 'crash',  -- 'crash' = uncaught exception, 'note' = non-fatal problem
            version TEXT DEFAULT '',
            stack TEXT DEFAULT '',
            created_at TEXT
        );
        -- Anti-abuse memory for the free first-install grant: keyed by the fingerprint the app
        -- derives from ANDROID_ID + Build + install id, so uninstall/clear-data cannot re-claim.
        CREATE TABLE IF NOT EXISTS claims (
            fp TEXT PRIMARY KEY,
            device_id TEXT,
            ip TEXT DEFAULT '',
            gb REAL DEFAULT 0,
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS claim_ip_daily (
            ip TEXT NOT NULL,
            day TEXT NOT NULL,
            count INTEGER DEFAULT 0,
            PRIMARY KEY (ip, day)
        );
        CREATE TABLE IF NOT EXISTS wheel_prizes (
            slot INTEGER PRIMARY KEY,
            label TEXT DEFAULT '',
            emoji TEXT DEFAULT '🎁',
            kind TEXT DEFAULT 'gb',      -- gb | days | none | endpoint
            amount REAL DEFAULT 0,
            weight INTEGER DEFAULT 10,
            enabled INTEGER DEFAULT 1
        );
        CREATE TABLE IF NOT EXISTS wheel_spins (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id TEXT,
            slot INTEGER,
            label TEXT,
            kind TEXT,
            amount REAL,
            created_at TEXT
        );
        CREATE TABLE IF NOT EXISTS ui_strings (
            key TEXT PRIMARY KEY,
            value TEXT,
            updated_at TEXT
        );
        -- slot -> converted Lottie json under <data dir>/stickers/, served by /files/stickers/
        CREATE TABLE IF NOT EXISTS ui_stickers (
            slot TEXT PRIMARY KEY,
            name TEXT DEFAULT '',
            file_id TEXT DEFAULT '',
            json_path TEXT DEFAULT '',
            updated_at TEXT
        );
        -- 3x-ui panel credentials: server-side only, never returned to any device endpoint.
        CREATE TABLE IF NOT EXISTS panels (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT DEFAULT '',
            base_url TEXT DEFAULT '',
            username TEXT DEFAULT '',
            password TEXT DEFAULT '',
            protocol TEXT DEFAULT 'vless',
            network TEXT DEFAULT 'tcp',
            port INTEGER DEFAULT 0,
            tls TEXT DEFAULT 'none',
            inbound_id INTEGER DEFAULT 0,
            enabled INTEGER DEFAULT 1,
            created_at TEXT
        );
        -- The device's OWN client on the panel; the vless/vmess link lives only here and in the app.
        CREATE TABLE IF NOT EXISTS user_endpoints (
            device_id TEXT PRIMARY KEY,
            panel_id INTEGER DEFAULT 0,
            inbound_id INTEGER DEFAULT 0,
            client_uuid TEXT DEFAULT '',
            email TEXT DEFAULT '',
            link TEXT DEFAULT '',
            source TEXT DEFAULT 'wheel',  -- wheel | ad | manual
            granted_bytes INTEGER DEFAULT 0,
            created_at TEXT,
            updated_at TEXT,
            expires_at TEXT,
            synced INTEGER DEFAULT 0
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
            "bot_username": "",
            "notice_title": "اطلاعیه",
            "notif_title": "Ayande VPN",
            # Fairness: the whole link is shared between whoever is connected right now.
            "fair_mode": "1",
            "link_capacity_kbps": "6144",
            "min_speed_kbps": "96",
            "max_speed_kbps": "1536",
            "online_window_s": "120",
            # First-install claim guard (server-side memory, survives reinstalls).
            "first_claim_gb": "1",
            "claim_guard": "1",
            "claim_ip_daily_cap": "3",
            # Prize wheel.
            "wheel_enabled": "1",
            "wheel_cooldown_h": "48",
            # Full-screen ad reward.
            "ad_reward_gb": "1",
            "ad_reward_daily_cap": "3",
            "ad_reward_min_ms": "12000",
            # 3x-ui private clients.
            "panel_enabled": "0",
            "panel_server_host": "",  # the address users connect to; NEVER derived from panel_url
            "panel_limit_ip": "1",
            "panel_auto_assign": "1",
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
            ("expires_at", "TEXT"),  # wheel 'days' prize; NULL = no expiry, old DBs upgrade cleanly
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
def upsert_user(device_id: str, lang="fa", name="", info=None, tg_id=None, ip="", grant_gb=None):
    """grant_gb: the GB a brand-new row starts with. None keeps the legacy default_quota_gb,
    0.0 means 'this fingerprint already claimed, do not top up again'."""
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
        quota_gb = float(get_setting("default_quota_gb", "5") or 5) if grant_gb is None else float(grant_gb)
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

def ad_delivery(ad_id):
    """Delivery counters for one ad.

    'notif' rows are the app confirming the notification really showed on that phone, so
    'delivered' counts DISTINCT devices with a notif event (the headline recipient number).
    """
    with db() as con:
        delivered = con.execute(
            "SELECT COUNT(DISTINCT device_id) c FROM ad_stats WHERE ad_id=? AND event='notif'",
            (int(ad_id),)).fetchone()["c"]
        impressions = con.execute(
            "SELECT COUNT(DISTINCT device_id) c FROM ad_stats WHERE ad_id=? AND event='impression'",
            (int(ad_id),)).fetchone()["c"]
        clicks = con.execute(
            "SELECT COUNT(*) c FROM ad_stats WHERE ad_id=? AND event='click'",
            (int(ad_id),)).fetchone()["c"]
        clicker_rows = con.execute(
            "SELECT DISTINCT device_id FROM ad_stats WHERE ad_id=? AND event='click' AND device_id != ''",
            (int(ad_id),)).fetchall()
    return {
        "delivered": delivered,
        "impressions": impressions,
        "clicks": clicks,
        "clickers": [r["device_id"] for r in clicker_rows],
    }


def _ad_delivery_map():
    """ad_delivery() for every ad in one grouped query (clickers omitted here for speed)."""
    with db() as con:
        rows = con.execute("""
            SELECT ad_id,
                   COUNT(DISTINCT CASE WHEN event='notif' AND device_id != '' THEN device_id END) AS delivered,
                   COUNT(DISTINCT CASE WHEN event='impression' AND device_id != '' THEN device_id END) AS impressions,
                   SUM(CASE WHEN event='click' THEN 1 ELSE 0 END) AS clicks
            FROM ad_stats GROUP BY ad_id
        """).fetchall()
    return {r["ad_id"]: {"delivered": r["delivered"] or 0,
                         "impressions": r["impressions"] or 0,
                         "clicks": r["clicks"] or 0} for r in rows}


def list_ads_with_stats():
    """list_ads() rows enriched with delivered/impressions/clicks, one pass over ad_stats."""
    ads = list_ads()
    counts = _ad_delivery_map()
    for a in ads:
        c = counts.get(a["id"], {"delivered": 0, "impressions": 0, "clicks": 0})
        a["delivered"] = c["delivered"]
        a["impressions"] = c["impressions"]
        a["clicks"] = c["clicks"]
    return ads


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
        # Per-ad table for the bot: every ad joined to its grouped event counters.
        per_ad = con.execute("""
            SELECT a.id, a.placement, a.type, a.title, a.enabled,
                   COUNT(DISTINCT CASE WHEN s.event='notif' AND s.device_id != '' THEN s.device_id END) AS delivered,
                   COUNT(DISTINCT CASE WHEN s.event='impression' AND s.device_id != '' THEN s.device_id END) AS impressions,
                   COALESCE(SUM(CASE WHEN s.event='click' THEN 1 ELSE 0 END), 0) AS clicks
            FROM ads a LEFT JOIN ad_stats s ON s.ad_id = a.id
            GROUP BY a.id ORDER BY a.id DESC LIMIT 10
        """).fetchall()
        ads = [
            {"id": r["id"], "placement": r["placement"], "type": r["type"],
             "title": r["title"] or "", "enabled": r["enabled"],
             "delivered": r["delivered"] or 0, "impressions": r["impressions"] or 0,
             "clicks": r["clicks"] or 0}
            for r in per_ad
        ]
        return {
            "total_impressions": (total["impressions"] or 0),
            "total_clicks": (total["clicks"] or 0),
            "by_placement": by_placement,
            "ads": ads,
        }

def usage_summary():
    with db() as con:
        total = con.execute("SELECT COALESCE(SUM(bytes_up+bytes_down),0) as t FROM usage_logs").fetchone()["t"]
        today = datetime.utcnow().strftime("%Y-%m-%d")
        today_t = con.execute("SELECT COALESCE(SUM(bytes_up+bytes_down),0) as t FROM usage_logs WHERE created_at LIKE ?", (today+"%",)).fetchone()["t"]
        return {"total_bytes": total, "today_bytes": today_t}


def _int_setting(key, fallback):
    try:
        return int(get_setting(key, str(fallback)) or fallback)
    except (TypeError, ValueError):
        return fallback


def online_window_s():
    return max(30, _int_setting("online_window_s", 120))


def count_online():
    """Devices that pinged the API inside the online window, i.e. the tunnel is probably up."""
    since = (datetime.utcnow() - timedelta(seconds=online_window_s())).isoformat() + "Z"
    with db() as con:
        return con.execute(
            "SELECT COUNT(*) c FROM users WHERE is_blocked=0 AND last_seen >= ?", (since,)
        ).fetchone()["c"]


def touch_device(device_id):
    if not device_id:
        return
    with db() as con:
        con.execute("UPDATE users SET last_seen=? WHERE device_id=?", (now_iso(), device_id))
        con.commit()


def speed_cap_kbps(online=None):
    """Per-user down/up ceiling in KB/s: the link split between whoever is connected.

    Clamped so one heavy user cannot take the whole pipe and a crowded server never starves
    anybody below the floor. 0 means "no shaping", which is what the app's relay treats it as.
    """
    if get_setting("fair_mode", "1") != "1":
        return 0
    capacity = _int_setting("link_capacity_kbps", 6144)
    if capacity <= 0:
        return 0
    if online is None:
        online = count_online()
    per_user = capacity // max(1, online)
    floor = _int_setting("min_speed_kbps", 96)
    ceiling = _int_setting("max_speed_kbps", 1536)
    if ceiling > 0 and floor > ceiling:
        floor = ceiling
    return int(max(floor, min(per_user, ceiling if ceiling > 0 else per_user)))


def fairness_summary():
    """Everything the admin panel shows about the limiter."""
    online = count_online()
    return {
        "enabled": get_setting("fair_mode", "1") == "1",
        "online": online,
        "capacity": _int_setting("link_capacity_kbps", 6144),
        "floor": _int_setting("min_speed_kbps", 96),
        "ceiling": _int_setting("max_speed_kbps", 1536),
        "window": online_window_s(),
        "cap": speed_cap_kbps(online),
    }


def merge_identity(old_device_id, new_device_id):
    """Move a pre-1.3.4 random install onto the hardware-derived id.

    Without this, deleting and reinstalling the app produced a brand new device_id and the bot
    handed out a fresh allowance. The old row's quota, usage, binding and block state win.
    """
    old_device_id = (old_device_id or "").strip()
    new_device_id = (new_device_id or "").strip()
    if not old_device_id or not new_device_id or old_device_id == new_device_id:
        return False
    with db() as con:
        old = con.execute("SELECT * FROM users WHERE device_id=?", (old_device_id,)).fetchone()
        if not old:
            return False
        new = con.execute("SELECT * FROM users WHERE device_id=?", (new_device_id,)).fetchone()
        stamp = now_iso()
        if new is None:
            con.execute("UPDATE users SET device_id=?, last_seen=? WHERE device_id=?",
                        (new_device_id, stamp, old_device_id))
        else:
            con.execute(
                """UPDATE users SET quota_bytes=?, used_bytes=?, is_blocked=?, tg_id=?,
                       name=COALESCE(NULLIF(name,''),?), created_at=? WHERE device_id=?""",
                (
                    old["quota_bytes"], max(int(old["used_bytes"] or 0), int(new["used_bytes"] or 0)),
                    int(old["is_blocked"] or 0) or int(new["is_blocked"] or 0),
                    old["tg_id"] if old["tg_id"] else new["tg_id"], old["name"],
                    min(old["created_at"] or stamp, new["created_at"] or stamp), new_device_id,
                ),
            )
            con.execute("DELETE FROM users WHERE device_id=?", (old_device_id,))
        for table in ("usage_logs", "notice_seen"):
            con.execute(f"UPDATE OR IGNORE {table} SET device_id=? WHERE device_id=?",
                        (new_device_id, old_device_id))
            con.execute(f"DELETE FROM {table} WHERE device_id=?", (old_device_id,))
        con.commit()
    return True


# --- Notices (the app polls these; Telegram is only the push for a closed app) ---
def add_notice(text, url=""):
    with db() as con:
        cur = con.execute("INSERT INTO notices(body,url,created_at) VALUES(?,?,?)",
                          ((text or "").strip(), (url or "").strip(), now_iso()))
        con.commit()
        return cur.lastrowid


def latest_notice():
    with db() as con:
        row = con.execute("SELECT * FROM notices ORDER BY id DESC LIMIT 1").fetchone()
    if not row:
        return None
    return {"id": row["id"], "text": row["body"], "url": row["url"] or "", "created_at": row["created_at"]}


def list_notices(limit=10):
    with db() as con:
        return [dict(r) for r in con.execute(
            "SELECT * FROM notices ORDER BY id DESC LIMIT ?", (int(limit),)).fetchall()]


def mark_notice_seen(notice_id, device_id):
    if not device_id:
        return
    with db() as con:
        con.execute("""INSERT INTO notice_seen(notice_id,device_id,seen_at) VALUES(?,?,?)
                       ON CONFLICT(notice_id,device_id) DO UPDATE SET seen_at=excluded.seen_at""",
                    (int(notice_id), device_id, now_iso()))
        con.commit()


def is_notice_seen(notice_id, device_id) -> bool:
    if not device_id:
        return False
    with db() as con:
        return bool(con.execute("SELECT 1 FROM notice_seen WHERE notice_id=? AND device_id=?",
                                (int(notice_id), device_id)).fetchone())


def notice_delivery(notice_id):
    with db() as con:
        devices = con.execute("SELECT COUNT(*) c FROM users WHERE is_blocked=0").fetchone()["c"]
        seen = con.execute("SELECT COUNT(*) c FROM notice_seen WHERE notice_id=?",
                           (int(notice_id),)).fetchone()["c"]
        row = con.execute("SELECT tg_sent, tg_failed FROM notices WHERE id=?",
                          (int(notice_id),)).fetchone()
    return {
        "devices": devices,
        "seen": seen,
        "tg_sent": (row["tg_sent"] if row else 0) or 0,
        "tg_failed": (row["tg_failed"] if row else 0) or 0,
    }


def record_notice_push(notice_id, sent, failed):
    with db() as con:
        con.execute("UPDATE notices SET tg_sent=?, tg_failed=? WHERE id=?",
                    (int(sent), int(failed), int(notice_id)))
        con.commit()


def add_crash(device_id, stack, kind="crash", version=""):
    """Stores one device report. Only the newest few per device are kept, so a boot loop of the
    same crash cannot fill the database."""
    stack = (stack or "").strip()[:6000]
    if not stack:
        return 0
    with db() as con:
        cur = con.execute("INSERT INTO crash_logs(device_id,kind,version,stack,created_at) VALUES(?,?,?,?,?)",
                          (device_id or "", kind or "crash", version or "", stack, now_iso()))
        con.execute("""DELETE FROM crash_logs WHERE id IN (
                         SELECT id FROM crash_logs WHERE device_id=? ORDER BY id DESC LIMIT -1 OFFSET 20)""",
                    (device_id or "",))
        con.commit()
        return cur.lastrowid


def list_crashes(limit=10, device_id=None):
    sql = "SELECT * FROM crash_logs"
    args: list = [int(limit)]
    if device_id:
        sql += " WHERE device_id=?"
        args = [device_id, int(limit)]
    sql += " ORDER BY id DESC LIMIT ?"
    with db() as con:
        rows = [dict(r) for r in con.execute(sql, tuple(args)).fetchall()]
    for r in rows:
        head = (r.get("stack") or "").splitlines()
        first = next((l for l in head if l.strip()), "")
        r["summary"] = first.strip()[:120]
        r["lines"] = [l.strip() for l in head[1:6] if l.strip()]
    return rows


def clear_crashes():
    with db() as con:
        con.execute("DELETE FROM crash_logs")
        con.commit()


def crash_stats():
    with db() as con:
        total = con.execute("SELECT COUNT(*) c FROM crash_logs").fetchone()["c"]
        devices = con.execute("SELECT COUNT(DISTINCT device_id) c FROM crash_logs").fetchone()["c"]
        last = con.execute("SELECT MAX(created_at) t FROM crash_logs").fetchone()["t"]
    return {"total": total, "devices": devices, "last": last or ""}


# --- First-install claim guard ---
def _today():
    return datetime.utcnow().strftime("%Y-%m-%d")


def try_first_claim(fp, device_id, client_ip=""):
    """Server-side memory of the free grant. fp wins; an empty/invalid fp falls back to device_id.
    A second claim from the same identity (or from an over-cap IP) never tops up quota again."""
    fp = (fp or "").strip().lower()
    if not _FP_RE.match(fp):
        fp = ""
    key = fp or (device_id or "").strip()
    if not key:
        return {"granted": False, "gb": 0.0, "reason": "off"}
    if get_setting("claim_guard", "1") != "1":
        return {"granted": False, "gb": 0.0, "reason": "off"}
    gb = float(get_setting("first_claim_gb", "1") or 1)
    with db() as con:
        if con.execute("SELECT 1 FROM claims WHERE fp=?", (key,)).fetchone():
            row = con.execute("SELECT gb FROM claims WHERE fp=?", (key,)).fetchone()
            return {"granted": False, "gb": float(row["gb"] or 0), "reason": "already"}
        ip = (client_ip or "").strip()
        cap = _int_setting("claim_ip_daily_cap", 3)
        if ip and cap > 0:
            day = _today()
            row = con.execute("SELECT count c FROM claim_ip_daily WHERE ip=? AND day=?", (ip, day)).fetchone()
            if row and int(row["c"]) >= cap:
                # A whole farm of fresh installs behind one Caddy: refuse, do not record the key,
                # so the real owner can still claim once the admin raises the cap.
                return {"granted": False, "gb": 0.0, "reason": "suspicious"}
            con.execute("""INSERT INTO claim_ip_daily(ip,day,count) VALUES(?,?,1)
                           ON CONFLICT(ip,day) DO UPDATE SET count=count+1""", (ip, day))
        con.execute("INSERT INTO claims(fp,device_id,ip,gb,created_at) VALUES(?,?,?,?,?)",
                    (key, device_id or "", ip, gb, now_iso()))
        con.commit()
    return {"granted": True, "gb": gb, "reason": "ok"}


# --- Quota helpers used by every grant path ---
def add_quota_gb(device_id, gb):
    """+gb GB to the user's allowance; returns the fresh row (or None)."""
    with db() as con:
        con.execute("UPDATE users SET quota_bytes = quota_bytes + ?, last_seen=? WHERE device_id=?",
                    (int(float(gb) * GiB), now_iso(), device_id))
        con.commit()
    return get_user_by_device(device_id)


def extend_expiry_days(device_id, days):
    """Wheel 'days' prize: from now, or pushed past the current expiry if still in the future."""
    base = datetime.utcnow()
    with db() as con:
        row = con.execute("SELECT expires_at FROM users WHERE device_id=?", (device_id,)).fetchone()
        if row and row["expires_at"]:
            try:
                prev = datetime.fromisoformat(row["expires_at"].rstrip("Z"))
                if prev > base:
                    base = prev
            except ValueError:
                pass
        con.execute("UPDATE users SET expires_at=? WHERE device_id=?",
                    ((base + timedelta(days=float(days))).isoformat() + "Z", device_id))
        con.commit()


def remaining_for(user):
    if not user:
        return 0
    return max(0, int(user.get("quota_bytes") or 0) - int(user.get("used_bytes") or 0))


# --- Prize wheel ---
def wheel_segments():
    """Enabled segments for the app (and the spin RNG); empty table -> honest Persian defaults."""
    with db() as con:
        rows = con.execute("SELECT * FROM wheel_prizes WHERE enabled=1 ORDER BY slot").fetchall()
    if not rows:
        return [{"i": s, "label": lb, "emoji": em, "kind": kd, "amount": am, "weight": wt}
                for s, lb, em, kd, am, wt in WHEEL_DEFAULTS]
    return [{"i": r["slot"], "label": r["label"], "emoji": r["emoji"], "kind": r["kind"],
             "amount": r["amount"], "weight": r["weight"]} for r in rows]


def wheel_all():
    with db() as con:
        return [dict(r) for r in con.execute("SELECT * FROM wheel_prizes ORDER BY slot").fetchall()]


def upsert_wheel_prize(slot, label, emoji, kind, amount, weight, enabled=1):
    slot = max(0, min(7, int(slot)))
    if kind not in ("gb", "days", "none", "endpoint"):
        kind = "gb"
    with db() as con:
        con.execute("""INSERT INTO wheel_prizes(slot,label,emoji,kind,amount,weight,enabled)
                       VALUES(?,?,?,?,?,?,?)
                       ON CONFLICT(slot) DO UPDATE SET label=excluded.label, emoji=excluded.emoji,
                         kind=excluded.kind, amount=excluded.amount, weight=excluded.weight,
                         enabled=excluded.enabled""",
                    (slot, str(label or "")[:40], str(emoji or "")[:8], kind,
                     float(amount or 0), max(1, int(weight or 1)), 1 if enabled else 0))
        con.commit()


def last_spin(device_id):
    with db() as con:
        row = con.execute("SELECT * FROM wheel_spins WHERE device_id=? ORDER BY id DESC LIMIT 1",
                          (device_id,)).fetchone()
        return dict(row) if row else None


def record_spin(device_id, seg):
    with db() as con:
        con.execute("INSERT INTO wheel_spins(device_id,slot,label,kind,amount,created_at) VALUES(?,?,?,?,?,?)",
                    (device_id, int(seg["i"]), seg["label"], seg["kind"], float(seg["amount"]), now_iso()))
        con.commit()


def list_spins(limit=15):
    with db() as con:
        return [dict(r) for r in con.execute(
            "SELECT * FROM wheel_spins ORDER BY id DESC LIMIT ?", (int(limit),)).fetchall()]


def clear_spins(device_id=None):
    """Deletes the spin log, which is also the cooldown clock. Returns how many rows went away.

    The cooldown is derived from the last spin row, so this is the only honest way for the admin to
    re-test the wheel (or hand one user a fair retry) without editing timestamps by hand.
    """
    with db() as con:
        if device_id:
            cur = con.execute("DELETE FROM wheel_spins WHERE device_id=?", (device_id,))
        else:
            cur = con.execute("DELETE FROM wheel_spins")
        con.commit()
        return cur.rowcount


# --- App texts & stickers ---
def get_ui_strings():
    with db() as con:
        rows = con.execute("SELECT key,value FROM ui_strings").fetchall()
        return {r["key"]: r["value"] for r in rows}


def set_ui_string(key, value):
    with db() as con:
        con.execute("""INSERT INTO ui_strings(key,value,updated_at) VALUES(?,?,?)
                       ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at""",
                    (key, value, now_iso()))
        con.commit()


def delete_ui_string(key):
    with db() as con:
        con.execute("DELETE FROM ui_strings WHERE key=?", (key,))
        con.commit()


def clear_ui_strings():
    with db() as con:
        con.execute("DELETE FROM ui_strings")
        con.commit()


def get_ui_stickers():
    with db() as con:
        return [dict(r) for r in con.execute("SELECT * FROM ui_stickers").fetchall()]


def upsert_ui_sticker(slot, name, file_id, json_path):
    if not SLOT_RE.match(slot or ""):
        return False
    with db() as con:
        con.execute("""INSERT INTO ui_stickers(slot,name,file_id,json_path,updated_at) VALUES(?,?,?,?,?)
                       ON CONFLICT(slot) DO UPDATE SET name=excluded.name, file_id=excluded.file_id,
                         json_path=excluded.json_path, updated_at=excluded.updated_at""",
                    (slot, name or "", file_id or "", json_path or "", now_iso()))
        con.commit()
    return True


def delete_ui_sticker(slot):
    with db() as con:
        con.execute("DELETE FROM ui_stickers WHERE slot=?", (slot,))
        con.commit()
    for ext in (".json", ".tgs"):
        try:
            os.remove(os.path.join(sticker_dir(), slot + ext))
        except OSError:
            pass


# --- 3x-ui panels (credentials stay server-side) ---
def add_panel(name, base_url, username, password, protocol="vless", network="tcp",
              port=0, tls="none", inbound_id=0):
    with db() as con:
        cur = con.execute("""INSERT INTO panels(name,base_url,username,password,protocol,network,port,tls,inbound_id,enabled,created_at)
                             VALUES(?,?,?,?,?,?,?,?,?,1,?)""",
                          (name, base_url, username, password, protocol, network,
                           int(port or 0), tls, int(inbound_id or 0), now_iso()))
        con.commit()
        return cur.lastrowid


def list_panels():
    with db() as con:
        return [dict(r) for r in con.execute("SELECT * FROM panels ORDER BY id").fetchall()]


def get_panel(panel_id=None):
    """Panel by id, or the enabled one with the lowest id when id is None."""
    with db() as con:
        if panel_id:
            row = con.execute("SELECT * FROM panels WHERE id=?", (int(panel_id),)).fetchone()
        else:
            row = con.execute("SELECT * FROM panels WHERE enabled=1 ORDER BY id LIMIT 1").fetchone()
        return dict(row) if row else None


def update_panel(panel_id, **fields):
    allowed = {"name", "base_url", "username", "password", "protocol", "network",
               "port", "tls", "inbound_id", "enabled"}
    sets, vals = [], []
    for k, v in fields.items():
        if k in allowed:
            sets.append(f"{k}=?")
            vals.append(v)
    if not sets:
        return
    vals.append(int(panel_id))
    with db() as con:
        con.execute(f"UPDATE panels SET {', '.join(sets)} WHERE id=?", vals)
        con.commit()


def delete_panel(panel_id):
    with db() as con:
        con.execute("DELETE FROM panels WHERE id=?", (int(panel_id),))
        con.commit()


# --- Per-device private endpoints ---
def get_endpoint(device_id):
    with db() as con:
        row = con.execute("SELECT * FROM user_endpoints WHERE device_id=?", (device_id,)).fetchone()
        return dict(row) if row else None


def save_endpoint(device_id, **fields):
    """Insert-or-update the device's panel client row."""
    cols = {k: v for k, v in fields.items()
            if k in ("panel_id", "inbound_id", "client_uuid", "email", "link", "source",
                     "granted_bytes", "expires_at", "synced")}
    stamp = now_iso()
    with db() as con:
        old = con.execute("SELECT 1 FROM user_endpoints WHERE device_id=?", (device_id,)).fetchone()
        if old:
            sets, vals = ["updated_at=?"], [stamp]
            for k, v in cols.items():
                sets.append(f"{k}=?")
                vals.append(v)
            vals.append(device_id)
            con.execute(f"UPDATE user_endpoints SET {', '.join(sets)} WHERE device_id=?", vals)
        else:
            cols.update({"device_id": device_id, "created_at": stamp, "updated_at": stamp})
            keys = list(cols.keys())
            con.execute("INSERT INTO user_endpoints(%s) VALUES(%s)"
                        % (",".join(keys), ",".join(["?"] * len(keys))),
                        [cols[k] for k in keys])
        con.commit()
    return get_endpoint(device_id)


def list_endpoints(limit=15):
    with db() as con:
        return [dict(r) for r in con.execute(
            "SELECT * FROM user_endpoints ORDER BY updated_at DESC LIMIT ?", (int(limit),)).fetchall()]


# --- Full-screen ad reward anti-cheat ---
def has_ad_impression(ad_id, device_id):
    with db() as con:
        return bool(con.execute("""SELECT 1 FROM ad_stats WHERE ad_id=? AND device_id=? AND event='impression'
                                   LIMIT 1""", (int(ad_id), device_id)).fetchone())


def ad_reward_today(device_id):
    with db() as con:
        return con.execute("""SELECT COUNT(*) c FROM ad_stats WHERE device_id=? AND event='reward'
                              AND created_at LIKE ?""", (device_id, _today() + "%")).fetchone()["c"]


# --- One-button user cleanup ---
def wipe_users_keep_latest():
    """Delete every user except the newest row, plus their logs/seen/endpoint rows.
    Returns {"deleted": n, "kept": device_id}."""
    with db() as con:
        newest = con.execute("SELECT id, device_id FROM users ORDER BY id DESC LIMIT 1").fetchone()
        keep = newest["id"] if newest else -1
        deleted = con.execute("SELECT COUNT(*) c FROM users WHERE id != ?", (keep,)).fetchone()["c"]
        con.execute("DELETE FROM users WHERE id != ?", (keep,))
        for table in ("usage_logs", "notice_seen", "user_endpoints"):
            con.execute(f"DELETE FROM {table} WHERE device_id NOT IN (SELECT device_id FROM users)")
        con.commit()
    return {"deleted": deleted, "kept": (newest["device_id"] if newest else "")}


