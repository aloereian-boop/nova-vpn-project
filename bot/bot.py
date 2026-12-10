import os
import json
import asyncio
import logging
from datetime import datetime
from dotenv import load_dotenv

load_dotenv()

from aiogram import Bot, Dispatcher, F, Router
from aiogram.filters import CommandStart, Command
from aiogram.types import Message, CallbackQuery, InlineKeyboardMarkup, InlineKeyboardButton
from aiogram.fsm.state import State, StatesGroup
from aiogram.fsm.context import FSMContext
from aiohttp import web

from db import (
    init_db, get_setting, set_setting, all_settings, is_admin, add_admin, remove_admin, list_admins,
    upsert_user, get_user_by_device, list_users, count_users,
    bind_device_tg, bound_devices_for_tg, bound_tg_ids, get_user, count_bound_users,
    set_user_quota, add_user_usage, reset_user_usage, set_user_block,
    add_server, update_server, delete_server, get_server, list_servers,
    upsert_ad, list_ads, delete_ad, get_active_ad, record_ad_event,
    ad_stats_summary, usage_summary,
    count_online, speed_cap_kbps, fairness_summary, online_window_s,
    add_notice, list_notices, latest_notice, notice_delivery, record_notice_push,

    list_crashes, crash_stats, clear_crashes,)
from api import create_api_app, set_bot, channel_handle
from fsm_store import SqliteStorage

logging.basicConfig(level=logging.INFO)
log = logging.getLogger("vpn-bot")

BOT_TOKEN = os.environ.get("BOT_TOKEN", "").strip()
OWNER_ID = int(os.environ.get("OWNER_ID", "0") or "0")
API_HOST = os.environ.get("API_HOST", "0.0.0.0")
API_PORT = int(os.environ.get("API_PORT", "8080"))

router = Router()

def current_owner() -> int:
    if OWNER_ID:
        return OWNER_ID
    saved = get_setting("owner_id", "")
    return int(saved) if saved else 0

def admin_only(uid: int) -> bool:
    # bootstrap: if no owner configured, first admin action claims ownership
    return uid == current_owner() or is_admin(uid)

def maybe_bootstrap_owner(uid: int) -> bool:
    """If no owner set, make this user the owner. Returns True if bootstrapped."""
    owner = OWNER_ID
    saved = get_setting("owner_id", "")
    if owner == 0 and not saved:
        set_setting("owner_id", str(uid))
        add_admin(uid, "owner")
        return True
    return False

# --- Keyboards ---
def main_menu():
    kb = [
        [InlineKeyboardButton(text="📡 سرورها / Servers", callback_data="m:servers")],
        [InlineKeyboardButton(text="📣 تبلیغات / Ads", callback_data="m:ads")],
        [InlineKeyboardButton(text="👥 کاربران / Users", callback_data="m:users")],
        [InlineKeyboardButton(text="⚙️ تنظیمات / Settings", callback_data="m:settings")],
        [InlineKeyboardButton(text="📊 آمار / Stats", callback_data="m:stats")],
    ]
    return InlineKeyboardMarkup(inline_keyboard=kb)

def back_menu(cb="m:main"):
    return InlineKeyboardMarkup(inline_keyboard=[[InlineKeyboardButton(text="⬅️ بازگشت / Back", callback_data=cb)]])

# --- States ---
class AddServer(StatesGroup):
    name = State()
    protocol = State()
    config = State()
    country = State()
    flag = State()

class AddAd(StatesGroup):
    type = State()
    placement = State()
    title = State()
    body = State()
    image_url = State()
    click_url = State()
    admob_app_id = State()
    admob_unit_id = State()

class SetQuota(StatesGroup):
    device_id = State()
    gb = State()

class UserAction(StatesGroup):
    device_id = State()

class SettingsEdit(StatesGroup):
    key = State()
    value = State()

class NavEdit(StatesGroup):
    lines = State()

class Broadcast(StatesGroup):
    text = State()
    url = State()

# --- Helpers ---
def fmt_bytes(n):
    n = int(n or 0)
    for unit in ["B","KB","MB","GB","TB"]:
        if n < 1024:
            return f"{n:.2f} {unit}"
        n /= 1024
    return f"{n:.2f} PB"

# --- Start / Menu ---
# Same keys, order and emoji as Theming.NAMES / Theming.EMOJI in the app, so whatever is picked
# here is exactly what the emoji menu shows.
THEMES = [
    ("aurora", "🌌 Aurora · شفقی"),
    ("slate", "🪨 Slate · سنگی"),
    ("orchid", "🌸 Orchid · ارکیده"),
    ("ruby", "❤️ Ruby · یاقوت"),
    ("amber", "🟠 Amber · کهربا"),
    ("lemon", "🍋 Lemon · لیمویی"),
    ("emerald", "🟢 Emerald · زمردین"),
    ("azure", "🔵 Azure · لاجورد"),
    ("violet", "🟣 Violet · بنفش"),
    ("sunset", "🌇 Sunset · غروب"),
    ("mint", "🌿 Mint · نعنایی"),
    ("grape", "🍇 Grape · انگوری"),
    ("ember", "🔥 Ember · آتشین"),
]

def join_hint():
    channel = channel_handle(get_setting("force_join_channel", ""))
    if not channel:
        return ""
    return f"\n🔒 برای باز شدن قفل برنامه در کانال <b>@{channel}</b> عضو شوید."

@router.message(CommandStart())
async def cmd_start(msg: Message):
    payload = (msg.text or "").split(maxsplit=1)
    payload = payload[1].strip() if len(payload) > 1 else ""
    if payload.startswith("bind_"):
        device_id = payload[5:].strip()
        if device_id:
            bind_device_tg(device_id, msg.from_user.id, msg.from_user.username or "")
            channel = channel_handle(get_setting("force_join_channel", ""))
            text = "✅ اپ به این اکانت تلگرام متصل شد / App linked to this Telegram account."
            if channel:
                text += f"\n📢 حالا در کانال @{channel} عضو شوید و به برنامه برگردید."
            kb = []
            if channel:
                kb.append([InlineKeyboardButton(text=f"📢 عضویت در @{channel}", url="https://t.me/" + channel)])
            await msg.answer(text, reply_markup=InlineKeyboardMarkup(inline_keyboard=kb) if kb else None)
            return
    boot = maybe_bootstrap_owner(msg.from_user.id)
    if not admin_only(msg.from_user.id):
        devices = bound_devices_for_tg(msg.from_user.id)
        text = "👋 سلام!" + join_hint()
        if devices:
            text += f"\n📱 دستگاه‌های متصل: <code>{', '.join(d[:12] for d in devices)}</code>"
        else:
            text += "\nاز داخل دکمه‌ی «اتصال به ربات» در اپ، این گفتگو را باز کنید."
        await msg.answer(text, parse_mode="HTML")
        return
    text = "پنل مدیریت VPN\nVPN Admin Panel"
    if boot:
        text = "✅ شما به عنوان مالک ثبت شدید.\nYou are set as owner.\n\n" + text
    await msg.answer(text, reply_markup=main_menu())

@router.message(Command("menu"))
async def cmd_menu(msg: Message):
    if not admin_only(msg.from_user.id):
        return
    await msg.answer("پنل مدیریت:", reply_markup=main_menu())

@router.callback_query(F.data == "m:main")
async def cb_main(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.clear()
    await cb.message.edit_text("پنل مدیریت VPN / Admin Panel", reply_markup=main_menu())
    await cb.answer()

# --- Stats ---
@router.callback_query(F.data == "m:stats")
async def cb_stats(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    users = count_users()
    ads = ad_stats_summary()
    usage = usage_summary()
    fair = fairness_summary()
    notice = latest_notice()
    servers = list_servers(active_only=False)
    active = len([s for s in servers if s["is_active"]])
    text = (
        "📊 <b>آمار / Stats</b>\n\n"
        f"👥 کاربران / Users: <b>{users}</b>\n"
        f"🟢 آنلاین الان: <b>{fair['online']}</b>\n"
        f"⚖️ سقف سرعت هر کاربر: <b>{kb_speed(fair['cap'])}</b>{'' if fair['enabled'] else ' (خاموش)'}\n"
        f"📡 سرورها / Servers: <b>{active}</b> active / {len(servers)} total\n"
        f"📈 مصرف کل / Total usage: <b>{fmt_bytes(usage['total_bytes'])}</b>\n"
        f"📅 مصرف امروز / Today: <b>{fmt_bytes(usage['today_bytes'])}</b>\n"
    )
    if notice:
        d = notice_delivery(notice["id"])
        text += (f"📣 آخرین اطلاعیه: <b>#{notice['id']}</b> · 👁 {d['seen']}/{d['devices']} · 📨 {d['tg_sent']}\n")
    text += (
        f"\n📣 تبلیغات / Ads:\n"
        f"  Impressions: <b>{ads['total_impressions']}</b>\n"
        f"  Clicks: <b>{ads['total_clicks']}</b>\n"
    )
    for plc, v in ads["by_placement"].items():
        text += f"  - {plc}: {v['impressions']} imp / {v['clicks']} click\n"
    await cb.message.edit_text(text, reply_markup=back_menu(), parse_mode="HTML")
    await cb.answer()

# --- Servers ---
def servers_menu():
    kb = [
        [InlineKeyboardButton(text="➕ افزودن سرور / Add server", callback_data="srv:add")],
        [InlineKeyboardButton(text="📋 لیست سرورها / List", callback_data="srv:list")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:main")],
    ]
    return InlineKeyboardMarkup(inline_keyboard=kb)

@router.callback_query(F.data == "m:servers")
async def cb_servers(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await cb.message.edit_text("📡 مدیریت سرورها / Servers", reply_markup=servers_menu())
    await cb.answer()

@router.callback_query(F.data == "srv:list")
async def cb_srv_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    servers = list_servers(active_only=False)
    if not servers:
        await cb.message.edit_text("هیچ سروری ثبت نشده. / No servers.", reply_markup=servers_menu())
        return await cb.answer()
    text = "📋 <b>Servers</b>\n\n"
    kb = []
    for s in servers[:30]:
        status = "✅" if s["is_active"] else "❌"
        text += f"{status} <b>{s['id']}</b>. {s['flag']} {s['name']} [{s['protocol']}]\n"
        kb.append([
            InlineKeyboardButton(text=f"{'🔴 disable' if s['is_active'] else '🟢 enable'} #{s['id']}", callback_data=f"srv:toggle:{s['id']}"),
            InlineKeyboardButton(text=f"🗑 حذف #{s['id']}", callback_data=f"srv:del:{s['id']}")
        ])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:servers")])
    await cb.message.edit_text(text, reply_markup=InlineKeyboardMarkup(inline_keyboard=kb), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("srv:toggle:"))
async def cb_srv_toggle(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    sid = int(cb.data.split(":")[2])
    s = get_server(sid)
    if not s: return await cb.answer("Not found", show_alert=True)
    update_server(sid, is_active=0 if s["is_active"] else 1)
    await cb.answer("Updated")
    await cb_srv_list(cb)

@router.callback_query(F.data.startswith("srv:del:"))
async def cb_srv_del(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    sid = int(cb.data.split(":")[2])
    delete_server(sid)
    await cb.answer("Deleted")
    await cb_srv_list(cb)

@router.callback_query(F.data == "srv:add")
async def cb_srv_add(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(AddServer.name)
    await cb.message.edit_text("نام سرور را بفرستید / Send server name:", reply_markup=back_menu("m:servers"))
    await cb.answer()

@router.message(AddServer.name)
async def srv_name(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(name=msg.text.strip())
    await state.set_state(AddServer.protocol)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="VLESS", callback_data="proto:VLESS"),
         InlineKeyboardButton(text="VMESS", callback_data="proto:VMESS")],
        [InlineKeyboardButton(text="TROJAN", callback_data="proto:TROJAN"),
         InlineKeyboardButton(text="SHADOWSOCKS", callback_data="proto:SHADOWSOCKS")],
        [InlineKeyboardButton(text="OTHER", callback_data="proto:OTHER")],
    ])
    await msg.answer("پروتکل را انتخاب کنید / Choose protocol:", reply_markup=kb)

@router.callback_query(AddServer.protocol, F.data.startswith("proto:"))
async def srv_proto(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return
    proto = cb.data.split(":",1)[1]
    await state.update_data(protocol=proto)
    await state.set_state(AddServer.config)
    await cb.message.edit_text(f"Protocol: {proto}\n\nکانفیگ/لینک را بفرستید (vless://, vmess://, trojan://, ss:// ...)\nSend config link:")
    await cb.answer()

@router.message(AddServer.config)
async def srv_config(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(config=msg.text.strip())
    await state.set_state(AddServer.country)
    await msg.answer("نام کشور را بفرستید (مثلا Germany) / Send country name (or '-' to skip):")

@router.message(AddServer.country)
async def srv_country(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    c = msg.text.strip()
    if c == "-": c = ""
    await state.update_data(country=c)
    await state.set_state(AddServer.flag)
    await msg.answer("پرچم/ایموجی را بفرستید (مثلا 🇩🇪) / Send flag emoji (or '-' to skip):")

@router.message(AddServer.flag)
async def srv_flag(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    f = msg.text.strip()
    if f == "-": f = ""
    data = await state.get_data()
    data["flag"] = f
    sid = add_server(data["name"], data["protocol"], data["config"], data.get("country",""), data.get("flag",""), 0)
    await state.clear()
    await msg.answer(f"✅ سرور اضافه شد / Server added. ID: {sid}", reply_markup=servers_menu())
# continuation of bot.py

# --- Ads ---
def ads_menu():
    kb = [
        [InlineKeyboardButton(text="➕ افزودن تبلیغ / Add ad", callback_data="ad:add")],
        [InlineKeyboardButton(text="📋 لیست تبلیغات / List ads", callback_data="ad:list")],
        [InlineKeyboardButton(text="📊 آمار تبلیغات / Ad stats", callback_data="ad:stats")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:main")],
    ]
    return InlineKeyboardMarkup(inline_keyboard=kb)

@router.callback_query(F.data == "m:ads")
async def cb_ads(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await cb.message.edit_text("📣 مدیریت تبلیغات / Ads", reply_markup=ads_menu())
    await cb.answer()

@router.callback_query(F.data == "ad:stats")
async def cb_ad_stats(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    s = ad_stats_summary()
    text = "📊 <b>Ad Stats</b>\n\n"
    text += f"Total impressions: <b>{s['total_impressions']}</b>\n"
    text += f"Total clicks: <b>{s['total_clicks']}</b>\n\n"
    for k,v in s["by_placement"].items():
        text += f"• {k}: {v['impressions']} imp / {v['clicks']} clicks\n"
    await cb.message.edit_text(text, reply_markup=ads_menu(), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data == "ad:list")
async def cb_ad_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    ads = list_ads()
    if not ads:
        await cb.message.edit_text("هیچ تبلیغی ثبت نشده / No ads.", reply_markup=ads_menu())
        return await cb.answer()
    text = "📋 <b>Ads</b>\n\n"
    kb = []
    for a in ads[:25]:
        status = "✅" if a["enabled"] else "❌"
        text += f"{status} <b>#{a['id']}</b> [{a['type']}] {a['placement']} - {a['title'][:20]}\n"
        kb.append([
            InlineKeyboardButton(text=f"{'🔴' if a['enabled'] else '🟢'} #{a['id']}", callback_data=f"ad:toggle:{a['id']}"),
            InlineKeyboardButton(text=f"🗑 #{a['id']}", callback_data=f"ad:del:{a['id']}"),
        ])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:ads")])
    await cb.message.edit_text(text, reply_markup=InlineKeyboardMarkup(inline_keyboard=kb), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("ad:toggle:"))
async def cb_ad_toggle(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    aid = int(cb.data.split(":")[2])
    ads = [a for a in list_ads() if a["id"] == aid]
    if not ads: return await cb.answer("Not found", show_alert=True)
    a = ads[0]
    upsert_ad(a["type"], a["placement"], 0 if a["enabled"] else 1, a["title"], a["body"], a["image_url"], a["click_url"], a["admob_app_id"], a["admob_unit_id"], ad_id=aid)
    await cb.answer("Updated")
    await cb_ad_list(cb)

@router.callback_query(F.data.startswith("ad:del:"))
async def cb_ad_del(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    aid = int(cb.data.split(":")[2])
    delete_ad(aid)
    await cb.answer("Deleted")
    await cb_ad_list(cb)

@router.callback_query(F.data == "ad:add")
async def cb_ad_add(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(AddAd.type)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="🧩 Google AdMob", callback_data="adtype:google")],
        [InlineKeyboardButton(text="✋ تبلیغ دستی (Telegram/Manual)", callback_data="adtype:manual")],
        [InlineKeyboardButton(text="📢 فول‌اسکرین قفل کانال / Channel lock", callback_data="adtype:channel")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:ads")],
    ])
    await cb.message.edit_text("نوع تبلیغ را انتخاب کنید / Choose ad type:", reply_markup=kb)
    await cb.answer()

@router.callback_query(AddAd.type, F.data.startswith("adtype:"))
async def ad_type(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return
    t = cb.data.split(":",1)[1]
    await state.update_data(type=t)
    await state.set_state(AddAd.placement)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="بالای صفحه / Top banner", callback_data="adpl:top")],
        [InlineKeyboardButton(text="موقع اتصال (متن کوتاه) / On connect", callback_data="adpl:connect")],
        [InlineKeyboardButton(text="📺 فول‌اسکرین موقع اتصال / Full screen on connect", callback_data="adpl:connect_full")],
        [InlineKeyboardButton(text="📺 فول‌اسکرین موقع قطع / Full screen on disconnect", callback_data="adpl:disconnect_full")],
        [InlineKeyboardButton(text="نوتیفیکیشن / Notification", callback_data="adpl:notification")],
    ])
    await cb.message.edit_text("جایگاه تبلیغ؟ / Placement?", reply_markup=kb)
    await cb.answer()

@router.callback_query(AddAd.placement, F.data.startswith("adpl:"))
async def ad_placement(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return
    p = cb.data.split(":",1)[1]
    await state.update_data(placement=p)
    data = await state.get_data()
    if data.get("type") == "google":
        await state.set_state(AddAd.admob_app_id)
        await cb.message.edit_text("AdMob App ID را بفرستید (یا '-' اگر نمی‌خواهید):")
    else:
        await state.set_state(AddAd.title)
        await cb.message.edit_text("عنوان تبلیغ / Ad title:")
    await cb.answer()

@router.message(AddAd.admob_app_id)
async def ad_admob_app(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    v = msg.text.strip()
    if v == "-": v = ""
    await state.update_data(admob_app_id=v)
    await state.set_state(AddAd.admob_unit_id)
    await msg.answer("AdMob Ad Unit ID را بفرستید:")

@router.message(AddAd.admob_unit_id)
async def ad_admob_unit(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    v = msg.text.strip()
    if v == "-": v = ""
    data = await state.get_data()
    data["admob_unit_id"] = v
    aid = upsert_ad("google", data["placement"], 1, "", "", "", "", data.get("admob_app_id",""), data.get("admob_unit_id",""))
    await state.clear()
    await msg.answer(f"✅ تبلیغ Google AdMob ذخیره شد. ID: {aid}", reply_markup=ads_menu())

@router.message(AddAd.title)
async def ad_title(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(title=msg.text.strip())
    await state.set_state(AddAd.body)
    await msg.answer("متن تبلیغ / Ad body (or '-' to skip):")

@router.message(AddAd.body)
async def ad_body(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    v = msg.text.strip()
    if v == "-": v = ""
    await state.update_data(body=v)
    await state.set_state(AddAd.image_url)
    await msg.answer("لینک عکس (اختیاری) / Image URL (or '-'):")

@router.message(AddAd.image_url)
async def ad_image(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    v = msg.text.strip()
    if v == "-": v = ""
    await state.update_data(image_url=v)
    await state.set_state(AddAd.click_url)
    await msg.answer("لینک کلیک/تلگرام (اختیاری) / Click URL (or '-'):")

@router.message(AddAd.click_url)
async def ad_click_url(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    v = msg.text.strip()
    if v == "-": v = ""
    data = await state.get_data()
    ad_type = data.get("type", "manual")
    if ad_type == "channel" and v and not v.startswith("http"):
        v = "https://t.me/" + v.lstrip("@").strip("/")
    data["click_url"] = v
    aid = upsert_ad(ad_type, data["placement"], 1, data.get("title",""), data.get("body",""), data.get("image_url",""), data.get("click_url",""), "", "")
    await state.clear()
    note = " (تا بازدید کاربر از کانال بسته نمی‌شود)" if ad_type == "channel" else ""
    await msg.answer(f"✅ تبلیغ ذخیره شد{note}. ID: {aid}", reply_markup=ads_menu())

# --- Users ---
def users_menu():
    kb = [
        [InlineKeyboardButton(text="📋 لیست کاربران / List users", callback_data="usr:list")],
        [InlineKeyboardButton(text="🎛 تنظیم حجم کاربر / Set quota", callback_data="usr:setquota")],
        [InlineKeyboardButton(text="♻️ ریست مصرف / Reset usage", callback_data="usr:reset")],
        [InlineKeyboardButton(text="⛔️ بلاک/آن‌بلاک / Block-Unblock", callback_data="usr:block")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:main")],
    ]
    return InlineKeyboardMarkup(inline_keyboard=kb)

@router.callback_query(F.data == "m:users")
async def cb_users(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await cb.message.edit_text("👥 مدیریت کاربران / Users", reply_markup=users_menu())
    await cb.answer()

def device_short(u):
    model = (u.get("model") or "").strip()
    brand = (u.get("brand") or "").strip()
    if brand and brand.lower() not in model.lower():
        return f"{brand} {model}".strip()
    return model or "UNKNOWN"

def seen_short(value):
    text = (value or "").replace("T", " ").split(".")[0]
    return text[5:] if len(text) >= 16 else text or "-"


def is_online(user) -> bool:
    seen = (user.get("last_seen") or "")
    if not seen:
        return False
    try:
        stamp = datetime.fromisoformat(seen.replace("Z", ""))
    except ValueError:
        return False
    return (datetime.utcnow() - stamp).total_seconds() <= online_window_s()

@router.callback_query(F.data == "usr:list")
async def cb_usr_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    users = list_users(limit=12, offset=0)
    if not users:
        await cb.message.edit_text("کاربری وجود ندارد / No users yet.", reply_markup=users_menu())
        return await cb.answer()
    text = f"👥 <b>Users</b> (latest {len(users)} / total {count_users()} · 🟢 online {count_online()})\n\n"
    kb = []
    cap = speed_cap_kbps()
    for u in users:
        status = "⛔️" if u["is_blocked"] else ("🟢" if is_online(u) else "✅")
        linked = str(u["tg_id"]) if u.get("tg_id") else "بدون تلگرام"
        text += (
            f"{status} <b>{device_short(u)}</b> · Android {u.get('android') or '?'} · v{u.get('app_version') or '?'}\n"
            f"   <code>{u['device_id'][:14]}</code> · 👤 {linked} · 📶 {u.get('network') or '-'} · 🔋 {u.get('battery') or '-'}\n"
            f"   📊 {fmt_bytes(u['used_bytes'])} / {fmt_bytes(u['quota_bytes'])} · 🐌 {kb_speed(cap)} · 🕒 {seen_short(u.get('last_seen'))}\n\n"
        )
        kb.append([InlineKeyboardButton(text=f"🔎 {device_short(u)[:20]}", callback_data=f"usr:info:{u['id']}")])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:users")])
    if len(text) > 3600:
        text = text[:3600] + "\n…"
    await cb.message.edit_text(text, reply_markup=InlineKeyboardMarkup(inline_keyboard=kb), parse_mode="HTML")
    await cb.answer()

DETAIL_KEYS = [
    ("دستگاه / model", "model"), ("برند / brand", "brand"), ("سازنده / manufacturer", "manufacturer"),
    ("نام دستگاه / device", "device"), ("محصول / product", "product"), ("برد / board", "board"),
    ("هارد웨어 / hardware", "hardware"), ("اندروید / android", "android"), ("SDK / sdk_int", "sdk_int"),
    ("بیلد / incremental", "incremental"), ("نسخه اپ / app_version", "app_version"),
    ("کد نسخه / app_version_code", "app_version_code"), ("زمان/مکان / locale", "locale"),
    ("منطقه زمانی / timezone", "timezone"), ("صفحه‌نمایش / screen", "screen"),
    ("رم (MB) / ram_mb", "ram_mb"), ("حافظه (GB) / storage_gb", "storage_gb"),
    ("باتری / battery", "battery"), ("اینترنت / network", "network"), ("اپراتور / operator", "operator"),
    ("نصب‌کننده / installer", "installer"), ("IP / ip", "ip"),
]

@router.callback_query(F.data.startswith("usr:info:"))
async def cb_usr_info(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    uid = int(cb.data.split(":")[2])
    u = get_user(uid)
    if not u: return await cb.answer("Not found", show_alert=True)
    info = {}
    try:
        info = json.loads(u.get("device_info") or "{}")
    except Exception:
        info = {}
    lines = [f"👤 <b>{device_short(u)}</b>", f"<code>{u['device_id']}</code>", ""]
    lines.append(f"🆔 آیدی تلگرام: <b>{u['tg_id'] if u.get('tg_id') else 'اتصال نشده (از دکمه اتصال به ربات استفاده کنید)'}</b>")
    lines.append(f"😎 نام در تلگرام: {u.get('name') or '-'}")
    lines.append(f"🌐 زبان: {u.get('lang') or '-'}")
    lines.append(f"⛔️ بلاک: {'بله' if u['is_blocked'] else 'خیر'}")
    lines.append(f"📊 مصرف: {fmt_bytes(u['used_bytes'])} / {fmt_bytes(u['quota_bytes'])}")
    lines.append(f"🟢 وضعیت: {'آنلاین' if is_online(u) else 'آفلاین'} · 🐌 سقف فعلی: {kb_speed(speed_cap_kbps())}")
    lines.append(f"📅 اولین بازدید: {seen_short(u.get('created_at'))} · آخرین: {seen_short(u.get('last_seen'))}")
    lines.append("")
    for label, key in DETAIL_KEYS:
        value = info.get(key) or u.get(key)
        if value in (None, ""):
            continue
        lines.append(f"{label}: <b>{value}</b>")
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="⛔️ بلاک/آن‌بلاک", callback_data=f"usr:blockid:{uid}"),
         InlineKeyboardButton(text="♻️ ریست مصرف", callback_data=f"usr:resetid:{uid}")],
        [InlineKeyboardButton(text="⬅️ لیست", callback_data="usr:list")],
    ])
    text = "\n".join(lines)
    await cb.message.edit_text(text[:3900], reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("usr:blockid:"))
async def cb_usr_blockid(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    u = get_user(int(cb.data.split(":")[2]))
    if not u: return await cb.answer("Not found", show_alert=True)
    new_block = not u["is_blocked"]
    set_user_block(u["device_id"], new_block)
    await cb.answer("Blocked" if new_block else "Unblocked")
    await cb_usr_info(cb)

@router.callback_query(F.data.startswith("usr:resetid:"))
async def cb_usr_resetid(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    u = get_user(int(cb.data.split(":")[2]))
    if not u: return await cb.answer("Not found", show_alert=True)
    reset_user_usage(u["device_id"])
    await cb.answer("Usage reset")
    await cb_usr_info(cb)
    await cb.answer()

@router.callback_query(F.data == "usr:setquota")
async def cb_usr_setquota(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(SetQuota.device_id)
    await cb.message.edit_text("Device ID کاربر را بفرستید / Send device_id:", reply_markup=back_menu("m:users"))
    await cb.answer()

@router.message(SetQuota.device_id)
async def sq_device(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(device_id=msg.text.strip())
    await state.set_state(SetQuota.gb)
    await msg.answer("حجم جدید به گیگابایت (عدد) / New quota in GB (number):")

@router.message(SetQuota.gb)
async def sq_gb(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    try:
        gb = float(msg.text.strip())
    except:
        return await msg.answer("عدد نامعتبر. دوباره بفرستید / Invalid number.")
    data = await state.get_data()
    device_id = data["device_id"]
    user = get_user_by_device(device_id)
    if not user:
        await state.clear()
        return await msg.answer("کاربر پیدا نشد / User not found.", reply_markup=users_menu())
    set_user_quota(device_id, gb)
    await state.clear()
    await msg.answer(f"✅ حجم تنظیم شد / Quota set: {gb} GB for {device_id}", reply_markup=users_menu())

@router.callback_query(F.data == "usr:reset")
async def cb_usr_reset(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(UserAction.device_id)
    await state.update_data(action="reset")
    await cb.message.edit_text("Device ID را بفرستید تا مصرف ریست شود / Send device_id to reset usage:", reply_markup=back_menu("m:users"))
    await cb.answer()

@router.callback_query(F.data == "usr:block")
async def cb_usr_block(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(UserAction.device_id)
    await state.update_data(action="block")
    await cb.message.edit_text("Device ID را بفرستید برای بلاک/آن‌بلاک / Send device_id to toggle block:", reply_markup=back_menu("m:users"))
    await cb.answer()

@router.message(UserAction.device_id)
async def ua_device(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    action = data.get("action")
    device_id = msg.text.strip()
    user = get_user_by_device(device_id)
    if not user:
        await state.clear()
        return await msg.answer("کاربر پیدا نشد / User not found.", reply_markup=users_menu())
    if action == "reset":
        reset_user_usage(device_id)
        await msg.answer(f"✅ مصرف ریست شد / Usage reset for {device_id}", reply_markup=users_menu())
    elif action == "block":
        new_block = not bool(user["is_blocked"])
        set_user_block(device_id, new_block)
        await msg.answer(f"✅ وضعیت بلاک: {new_block} برای {device_id}", reply_markup=users_menu())
    await state.clear()

# --- Settings ---
def kb_speed(value):
    """"1536" reads much better as "1.5 MB/s" on a speed control."""
    try:
        kbps = int(value)
    except (TypeError, ValueError):
        return str(value)
    if kbps <= 0:
        return "بدون سقف"
    if kbps < 1024:
        return f"{kbps} KB/s"
    return f"{kbps / 1024:.1f} MB/s"


def theme_label(key):
    for name, label in THEMES:
        if name == key:
            return label
    return key or "aurora"


def settings_menu():
    s = all_settings()
    fair = fairness_summary()
    crashes = crash_stats()
    kb = [
        [InlineKeyboardButton(text=f"حجم پیش‌فرض: {s.get('default_quota_gb','5')} GB", callback_data="set:default_quota_gb")],
        [InlineKeyboardButton(text=f"نام اپ: {s.get('app_name','MITARSOM VPN')}", callback_data="set:app_name")],
        [InlineKeyboardButton(text=f"پشتیبانی: {s.get('support_username','-') or '-'}", callback_data="set:support_username")],
        [InlineKeyboardButton(text=f"کانال اجباری: {s.get('force_join_channel','-') or '-'}", callback_data="set:force_join_channel")],
        [InlineKeyboardButton(text=f"قفل با احضای عضویت: {'✅ روشن' if s.get('verify_join','1') == '1' else '❌ خاموش'}", callback_data="toggle:verify_join")],
        [InlineKeyboardButton(text=f"🎨 تم برنامه: {theme_label(s.get('app_theme','aurora'))}", callback_data="theme:pick")],
        [InlineKeyboardButton(text="⬆️ نویگیشن بالا", callback_data="nav:top"),
         InlineKeyboardButton(text="⬇️ نویگیشن پایین", callback_data="nav:bottom")],
        [InlineKeyboardButton(text="📣 نوتیفیکیشن برای همه", callback_data="bc:send"),
         InlineKeyboardButton(text="🗂 اطلاعیه‌ها", callback_data="bc:list")],
        [InlineKeyboardButton(text="🔐 تست قفل کانال", callback_data="lock:probe")],
        [InlineKeyboardButton(text=f"⚖️ محدودیت سرعت: {'✅ فعال' if fair['enabled'] else '❌ خاموش'}", callback_data="toggle:fair_mode")],
        [InlineKeyboardButton(text=f"پهنای لینک: {kb_speed(fair['capacity'])}", callback_data="set:link_capacity_kbps")],
        [InlineKeyboardButton(text=f"سقف هر کاربر: {kb_speed(fair['ceiling'])}", callback_data="set:max_speed_kbps"),
         InlineKeyboardButton(text=f"کف: {kb_speed(fair['floor'])}", callback_data="set:min_speed_kbps")],
        [InlineKeyboardButton(text=f"🟢 الان آنلاین: {fair['online']} · سهم هرکس: {kb_speed(fair['cap'])}", callback_data="fair:view")],
        [InlineKeyboardButton(text=f"🐞 گزارش خرابی اپ: {crashes['total']}", callback_data="crash:view")],
        [InlineKeyboardButton(text=f"نگهداری: {s.get('maintenance','0')}", callback_data="set:maintenance")],
        [InlineKeyboardButton(text=f"زبان پیش‌فرض: {s.get('default_lang','fa')}", callback_data="set:default_lang")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:main")],
    ]
    return InlineKeyboardMarkup(inline_keyboard=kb)

@router.callback_query(F.data == "m:settings")
async def cb_settings(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await cb.message.edit_text("⚙️ تنظیمات / Settings\nروی هر مورد بزنید تا تغییر دهید.", reply_markup=settings_menu())
    await cb.answer()

@router.callback_query(F.data.startswith("toggle:"))
async def cb_toggle_key(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    key = cb.data.split(":", 1)[1]
    new = "0" if get_setting(key, "1") == "1" else "1"
    set_setting(key, new)
    await cb.message.edit_text("⚙️ تنظیمات / Settings", reply_markup=settings_menu())
    await cb.answer("Saved")

@router.callback_query(F.data.startswith("set:"))
async def cb_set_key(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    key = cb.data.split(":",1)[1]
    await state.set_state(SettingsEdit.value)
    await state.update_data(key=key)
    prompts = {
        "default_quota_gb": "حجم پیش‌فرض (گیگابایت) را بفرستید / Send default quota GB:",
        "app_name": "نام اپ را بفرستید / Send app name:",
        "support_username": "یوزرنیم پشتیبانی (بدون @) یا '-' / Support username:",
        "force_join_channel": "کانال اجباری (@channel) یا '-' / Force join channel:",
        "maintenance": "حالت نگهداری؟ 0 یا 1 / Maintenance? 0 or 1:",
        "default_lang": "زبان پیش‌فرض fa یا en / Default lang fa or en:",
        "link_capacity_kbps": "کل پهنای لینک چقدر است؟ (KB/s، عدد خالی) / Total link capacity in KB/s:",
        "max_speed_kbps": "سقف سرعت هر کاربر (KB/s). برای حذف سقف '-' بفرستید / Per-user ceiling in KB/s:",
        "min_speed_kbps": "حداقل سرعتی که به هر کاربر می‌ماند (KB/s) / Per-user floor in KB/s:",
    }
    await cb.message.edit_text(prompts.get(key, f"Send value for {key}:"), reply_markup=back_menu("m:settings"))
    await cb.answer()


NUMERIC_KEYS = {"link_capacity_kbps", "max_speed_kbps", "min_speed_kbps", "default_quota_gb"}

@router.message(SettingsEdit.value)
async def set_value(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    key = data["key"]
    val = msg.text.strip()
    if val == "-": val = ""
    if key in NUMERIC_KEYS:
        if not val.isdigit():
            return await msg.answer("فقط عدد صحیح بفرستید (بدون واحد). / Whole number please.")
        set_setting(key, str(int(val)))
        await state.clear()
        fresh = fairness_summary()
        return await msg.answer(
            f"✅ ذخیره شد / Saved: {key} = {val}\n\n"
            f"الان آنلاین: {fresh['online']} · سهم هر کاربر: {kb_speed(fresh['cap'])}",
            reply_markup=settings_menu(),
        )
    set_setting(key, val)
    await state.clear()
    await msg.answer(f"✅ ذخیره شد / Saved: {key} = {val}", reply_markup=settings_menu())


@router.callback_query(F.data == "crash:view")
async def cb_crash_view(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    rows = list_crashes(8)
    stats = crash_stats()
    if not rows:
        text = ("🐞 هنوز هیچ خرابی‌ای از گوشی‌ها به این پنل نرسیده.\n\n"
                "از نسخهٔ ۱.۳.۵ به بعد هر بار که اپ وسط کار بسته شود، استک‌تریس همین‌جا می‌آید\n"
                "و در بخش «درباره» خود اپ هم خوانده می‌شود.")
    else:
        head = [f"🐞 {stats['total']} گزارش از {stats['devices']} دستگاه · آخرین: {stats['last']}", ""]
        for r in rows:
            dev = (r.get("device_id") or "-")[-8:]
            head.append(f"• {r.get('created_at','')} · v{r.get('version') or '?'} · {dev} · {r.get('kind','crash')}")
            head.append("   " + (r.get("summary") or ""))
            for line in (r.get("lines") or [])[:4]:
                head.append("   " + line[:110])
            head.append("")
        text = "\n".join(head)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="🧹 پاک کردن", callback_data="crash:clear"),
         InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:settings")],
    ])
    await cb.message.edit_text(text[:3800], reply_markup=kb)
    await cb.answer()

@router.callback_query(F.data == "crash:clear")
async def cb_crash_clear(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    clear_crashes()
    await cb.message.edit_text("🐞 گزارشی نیست.", reply_markup=settings_menu())
    await cb.answer("Cleared")


@router.callback_query(F.data == "fair:view")
async def cb_fair_view(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    f = fairness_summary()
    text = (
        "⚖️ <b>محدودیت منصفانه سرعت / Fair speed cap</b>\n\n"
        f"وضعیت: <b>{'فعال ✅' if f['enabled'] else 'خاموش ❌'}</b>\n"
        f"کاربران آنلاین (تا {f['window']} ثانیه پیش): <b>{f['online']}</b>\n"
        f"پهنای کل لینک: <b>{kb_speed(f['capacity'])}</b>\n"
        f"سقف هر کاربر: <b>{kb_speed(f['ceiling'])}</b>\n"
        f"کف هر کاربر: <b>{kb_speed(f['floor'])}</b>\n\n"
        f"➡️ در این لحظه به هر کاربر <b>{kb_speed(f['cap'])}</b> (down و up جدا) داده می‌شود.\n\n"
        "فرمول: پهنای لینک تقسیم بر تعداد آنلاین‌ها، بین کف و سقف.\n"
        "عدد <b>0</b> در «سقف هر کاربر» یعنی بدون سقف.\n"
        "اگر «محدودیت سرعت» خاموش باشد، اپ هیچ محدودیتی اعمال نمی‌کند."
    )
    await cb.message.edit_text(text, reply_markup=back_menu("m:settings"), parse_mode="HTML")
    await cb.answer()

# --- Theme / Nav / Broadcast ---
def theme_menu():
    current = get_setting("app_theme", "aurora")
    row = []
    kb = []
    for key, label in THEMES:
        row.append(InlineKeyboardButton(text=("✅ " if key == current else "") + label, callback_data="theme:set:" + key))
        if len(row) == 2:
            kb.append(row)
            row = []
    if row:
        kb.append(row)
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:settings")])
    return InlineKeyboardMarkup(inline_keyboard=kb)

@router.callback_query(F.data == "theme:pick")
async def cb_theme_pick(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await cb.message.edit_text("🎨 تم برنامه / App theme:", reply_markup=theme_menu())
    await cb.answer()

@router.callback_query(F.data.startswith("theme:set:"))
async def cb_theme_set(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    name = cb.data.split(":", 2)[2]
    set_setting("app_theme", name)
    await cb.message.edit_text(f"✅ تم به «{name}» تغییر کرد. برنامه را یک‌بار ببندید و باز کنید.", reply_markup=theme_menu())
    await cb.answer("Theme saved")

@router.callback_query(F.data.startswith("nav:"))
async def cb_nav_edit(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    target = cb.data.split(":", 1)[1]
    await state.set_state(NavEdit.lines)
    await state.update_data(target=target)
    current = get_setting("nav_" + target, "") or "-"
    await cb.message.edit_text(
        f"🧭 آیتم‌های نویگیشن {'بالا' if target == 'top' else 'پایین'}\n\n"
        "هر خط یک دکمه: <b>عنوان|لینک</b>\n"
        "نمونه:\n<code>کانال|@mitarsom</code>\n<code>پشتیبانی|@hhitl</code>\n<code>سرورها|app:servers</code>\n\n"
        f"مقدار فعلی:\n<code>{current}</code>\n\n"
        "برای حذف همه، '-' بفرستید.",
        reply_markup=back_menu("m:settings"), parse_mode="HTML"
    )
    await cb.answer()

@router.message(NavEdit.lines)
async def nav_lines(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    target = data["target"]
    raw = (msg.text or "").strip()
    if raw == "-":
        raw = ""
    set_setting("nav_" + target, raw)
    await state.clear()
    await msg.answer(f"✅ نویگیشن {'بالا' if target == 'top' else 'پایین'} ذخیره شد.\n\n{raw or '(خالی)'}")

@router.callback_query(F.data == "bc:send")
async def cb_broadcast(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(Broadcast.text)
    await cb.message.edit_text("📣 متن نوتیفیکیشن برای همه کاربران را بفرستید:", reply_markup=back_menu("m:settings"))
    await cb.answer()

@router.message(Broadcast.text)
async def bc_text(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(text=(msg.text or "").strip())
    await state.set_state(Broadcast.url)
    await msg.answer("لینک دکمه (اختیاری) - اگر نمی‌خواهید '-' بفرستید:")

@router.message(Broadcast.url)
async def bc_url(msg: Message, state: FSMContext, bot: Bot):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    text = (data.get("text") or "").strip()
    url = (msg.text or "").strip()
    if url == "-":
        url = ""
    await state.clear()
    if not text:
        return await msg.answer("متن خالی بود؛ اطلاعیه‌ای ثبت نشد. / Empty text, nothing saved.",
                                reply_markup=settings_menu())
    nid = add_notice(text, url)
    await msg.answer(
        f"✅ اطلاعیه شماره {nid} ثبت شد و در اپ به همه کاربران نشان داده می‌شود.\n\n"
        f"{text}\n\n📤 در حال ارسال تلگرامی به کاربران متصل..."
    )
    asyncio.create_task(deliver_broadcast(bot, msg.from_user.id, nid, text, url))


@router.callback_query(F.data == "bc:list")
async def cb_bc_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    notices = list_notices(10)
    if not notices:
        await cb.message.edit_text("هنوز اطلاعیه‌ای ارسال نشده. / No notices yet.", reply_markup=back_menu("m:settings"))
        return await cb.answer()
    lines = ["🗂 <b>آخرین اطلاعیه‌ها</b>\n"]
    for n in notices:
        d = notice_delivery(n["id"])
        shown = n["created_at"].replace("T", " ").split(".")[0] if n.get("created_at") else "-"
        lines.append(f"<b>#{n['id']}</b> · {shown}")
        lines.append(f"   {(n['body'] or '')[:90]}{'…' if len(n['body'] or '') > 90 else ''}")
        lines.append(f"   👁 در اپ دیده: <b>{d['seen']}</b>/{d['devices']} · 📨 تلگرام: <b>{d['tg_sent']}</b>"
                     + (f" · ⛔️ {d['tg_failed']}" if d["tg_failed"] else ""))
        lines.append("")
    await cb.message.edit_text("\n".join(lines)[:3900], reply_markup=back_menu("m:settings"), parse_mode="HTML")
    await cb.answer()


async def deliver_broadcast(bot: Bot, admin_id: int, notice_id: int, text: str, url: str):
    """Telegram is the only channel that reaches a closed app, so push the notice there too."""
    kb = None
    if url:
        kb = InlineKeyboardMarkup(inline_keyboard=[[InlineKeyboardButton(text="🔗 مشاهده", url=url)]])
    sent = 0
    failed = 0
    for uid in bound_tg_ids():
        try:
            await bot.send_message(uid, text, reply_markup=kb)
            sent += 1
        except Exception:
            failed += 1
        await asyncio.sleep(0.05)
    record_notice_push(notice_id, sent, failed)
    result = f"📣 اطلاعیه #{notice_id} · ارسال تلگرامی: {sent} ارسال شد"
    if failed:
        result += f" · {failed} ناموفق (کاربر ربات را بلاک کرده)"
    if sent == 0:
        result += "\nهیچ کاربری به تلگرام متصل نیست؛ اطلاعیه فقط با باز کردن اپ دیده می‌شود."
    await bot.send_message(admin_id, result)

@router.callback_query(F.data == "lock:probe")
async def cb_lock_probe(cb: CallbackQuery, bot: Bot):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    channel = channel_handle(get_setting("force_join_channel", ""))
    verify = get_setting("verify_join", "1") == "1"
    stats = count_bound_users()
    lines = [
        "🔐 <b>وضعیت قفل کانال</b>",
        f"کانال: <b>@{channel or 'تنظیم نشده'}</b>",
        f"احراز عضویت: <b>{'روشن ✅' if verify else 'خاموش ❌'}</b>",
        f"کاربران ثبت‌شده: <b>{stats['total']}</b> · متصل به تلگرام: <b>{stats['bound']}</b>",
    ]
    if channel:
        try:
            me = await bot.get_me()
            member = await bot.get_chat_member("@" + channel, me.id)
            if member.status in ("administrator", "creator"):
                lines.append(f"✅ ربات ادمین کانال است ({member.status}) — قفل کار می‌کند.")
            else:
                lines.append(f"⚠️ ربات فقط عضو عادی است ({member.status}) — برای احراز عضویت باید ادمین باشد.")
        except Exception as e:
            lines.append(f"⛔️ ربات نمی‌تواند کانال را بخواند: <code>{str(e)[:110]}</code>\nربات را ادمین کانال کنید (با حق مدیریت اعضا).")
    await cb.message.edit_text("\n".join(lines), reply_markup=back_menu("m:settings"), parse_mode="HTML")
    await cb.answer()

# --- Main ---
async def on_startup(bot: Bot):
    # set webhook-less polling; start API
    set_bot(bot)
    try:
        me = await bot.get_me()
        if me.username:
            set_setting("bot_username", me.username)
    except Exception as e:
        log.warning("bot username lookup failed: %s", e)
    app = create_api_app()
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, API_HOST, API_PORT)
    await site.start()
    log.info("API started on %s:%s", API_HOST, API_PORT)

async def main():
    if not BOT_TOKEN:
        raise SystemExit("BOT_TOKEN env is required")
    # load .env if present
    init_db()
    # ensure owner in admins table optionally
    bot = Bot(token=BOT_TOKEN)
    dp = Dispatcher(storage=SqliteStorage())
    dp.include_router(router)
    dp.startup.register(on_startup)
    await dp.start_polling(bot)

# extra commands
@router.message(Command("id"))
async def cmd_id(msg: Message):
    await msg.answer(f"Your ID: <code>{msg.from_user.id}</code>", parse_mode="HTML")

@router.message(Command("addadmin"))
async def cmd_addadmin(msg: Message):
    if msg.from_user.id != current_owner():
        return await msg.answer("فقط مالک ربات می‌تواند ادمین اضافه کند.")
    parts = (msg.text or "").split()
    if len(parts) < 2:
        return await msg.answer("Usage: /addadmin <user_id>")
    add_admin(int(parts[1]))
    await msg.answer("Admin added.")

@router.message(Command("deladmin"))
async def cmd_deladmin(msg: Message):
    if msg.from_user.id != current_owner():
        return await msg.answer("فقط مالک ربات می‌تواند ادمین حذف کند.")
    parts = (msg.text or "").split()
    if len(parts) < 2:
        return await msg.answer("Usage: /deladmin <user_id>")
    remove_admin(int(parts[1]))
    await msg.answer("Admin removed.")

@router.message(Command("admins"))
async def cmd_admins(msg: Message):
    if not admin_only(msg.from_user.id): return
    admins = list_admins()
    text = f"Owner: {current_owner()}\nAdmins:\n" + "\n".join([str(a["user_id"]) for a in admins])
    await msg.answer(text)

if __name__ == "__main__":
    asyncio.run(main())







