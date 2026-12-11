import os
import gzip
import io
import json
import asyncio
import zipfile
import logging
from datetime import datetime
from dotenv import load_dotenv

load_dotenv()

from aiogram import Bot, Dispatcher, F, Router
from aiogram.filters import CommandStart, Command
from aiogram.types import (Message, CallbackQuery, InlineKeyboardMarkup, InlineKeyboardButton,
                           BufferedInputFile)
from aiogram.exceptions import TelegramAPIError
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
    ad_stats_summary, ad_delivery, list_ads_with_stats, usage_summary,
    count_online, speed_cap_kbps, fairness_summary, online_window_s,
    add_notice, list_notices, latest_notice, notice_delivery, record_notice_push,

    list_crashes, crash_stats, clear_crashes,
    UI_STRING_KEYS, WHEEL_DEFAULTS, STICKER_SLOTS, SLOT_RE,
    get_ui_strings, set_ui_string, delete_ui_string, clear_ui_strings, get_ui_stickers,
    upsert_ui_sticker, delete_ui_sticker,
    wheel_all, wheel_segments, upsert_wheel_prize, list_spins, clear_spins,
    add_panel, list_panels, get_panel, update_panel, delete_panel,
    list_endpoints, get_endpoint,
    wipe_users_keep_latest, sticker_dir,)
from api import create_api_app, set_bot, channel_handle
import panel
import stickerlib as sl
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

class PanelAdd(StatesGroup):
    name = State()
    url = State()
    username = State()
    password = State()
    protocol = State()

class PanelTest(StatesGroup):
    device_id = State()

class WheelPrize(StatesGroup):
    label = State()
    emoji = State()
    kind = State()
    amount = State()
    weight = State()

class StrEdit(StatesGroup):
    value = State()

class StickerWait(StatesGroup):
    slot = State()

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
        [InlineKeyboardButton(text="🎬 دکمه «تماشای تبلیغ» (نوار پایین اپ)", callback_data="ad:bar")],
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
    for k, v in s["by_placement"].items():
        text += f"• {k}: {v['impressions']} imp / {v['clicks']} clicks\n"
    rows = s.get("ads") or []
    if rows:
        text += "\n📋 <b>جدول تبلیغ‌ها (۱۰ تبلیغ آخر)</b>\n"
        text += "📲 = تعداد گوشی‌هایی که نوتیف تبلیغ روی آن‌ها نمایش داده شد\n\n"
        for r in rows:
            mark = "✅" if r["enabled"] else "❌"
            title = (r["title"] or "-")[:22]
            text += (f"{mark} <b>#{r['id']}</b> [{r['type']}] {r['placement']} · {title}\n"
                     f"   📲 <b>{r['delivered']}</b> نفر دریافت · 👁 {r['impressions']} نمایش · 👆 {r['clicks']} کلیک\n")
    await cb.message.edit_text(text[:3900], reply_markup=ads_menu(), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data == "ad:list")
async def cb_ad_list(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.update_data(ad_view="all")
    ads = list_ads_with_stats()
    if not ads:
        await cb.message.edit_text("هیچ تبلیغی ثبت نشده / No ads.", reply_markup=ads_menu())
        return await cb.answer()
    text = "📋 <b>Ads</b>\n\n"
    kb = []
    for a in ads[:25]:
        status = "✅" if a["enabled"] else "❌"
        text += f"{status} <b>#{a['id']}</b> [{a['type']}] {a['placement']} - {a['title'][:20]}\n"
        text += f"   📲 ارسال شده به {a['delivered']} نفر · 👁 {a['impressions']} نمایش · 👆 {a['clicks']} کلیک\n"
        kb.append([
            InlineKeyboardButton(text=f"{'🔴' if a['enabled'] else '🟢'} #{a['id']}", callback_data=f"ad:toggle:{a['id']}"),
            InlineKeyboardButton(text=f"🗑 #{a['id']}", callback_data=f"ad:del:{a['id']}"),
        ])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:ads")])
    await cb.message.edit_text(text[:3900], reply_markup=InlineKeyboardMarkup(inline_keyboard=kb), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("ad:toggle:"))
async def cb_ad_toggle(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    aid = int(cb.data.split(":")[2])
    ads = [a for a in list_ads() if a["id"] == aid]
    if not ads: return await cb.answer("Not found", show_alert=True)
    a = ads[0]
    upsert_ad(a["type"], a["placement"], 0 if a["enabled"] else 1, a["title"], a["body"], a["image_url"], a["click_url"], a["admob_app_id"], a["admob_unit_id"], ad_id=aid)
    await cb.answer("Updated")
    if (await state.get_data()).get("ad_view") == "bar":
        return await render_ad_bar(cb)
    await cb_ad_list(cb, state)

@router.callback_query(F.data.startswith("ad:del:"))
async def cb_ad_del(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    aid = int(cb.data.split(":")[2])
    delete_ad(aid)
    await cb.answer("Deleted")
    if (await state.get_data()).get("ad_view") == "bar":
        return await render_ad_bar(cb)
    await cb_ad_list(cb, state)

@router.callback_query(F.data == "ad:bar")
async def cb_ad_bar(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.update_data(ad_view="bar")
    await render_ad_bar(cb)
    await cb.answer()


async def render_ad_bar(cb: CallbackQuery):
    """The bottom-bar «تماشای تبلیغ» button: its switch, its reward and only its own campaigns."""
    on = get_setting("ad_enabled", "1") == "1" and get_setting("connect_ad_enabled", "1") == "1"
    rows = [a for a in list_ads_with_stats() if a["placement"] == "connect_full"]
    text = ("🎬 <b>دکمه «تماشای تبلیغ»</b>\n"
            "دکمهٔ نوار پایین صفحهٔ اصلی اپ؛ کاربر یک تبلیغ فول‌اسکرین می‌بیند و حجم جایزه می‌گیرد.\n\n"
            f"وضعیت دکمه: {'✅ روشن' if on else '❌ خاموش — در اپ پنهان است'}\n"
            f"🏆 جایزه هر تماشا: <b>{get_setting('ad_reward_gb', '1')} GB</b>\n"
            f"🚦 سقف روزانه: {get_setting('ad_reward_daily_cap', '3')} جایزه برای هر گوشی\n"
            f"⏳ حداقل تماشا: {get_setting('ad_reward_min_ms', '12000')} میلی‌ثانیه\n\n")
    kb = [[InlineKeyboardButton(text="🔴 خاموش کردن دکمه" if on else "🟢 روشن کردن دکمه",
                                callback_data="ad:bar:onoff")],
          [InlineKeyboardButton(text="➕ ثبت تبلیغ برای همین دکمه", callback_data="ad:bar:add")],
          [InlineKeyboardButton(text="🏆 تغییر جایزه هر تماشا", callback_data="set:cfg:wheel:ad_reward_gb")]]
    if rows:
        text += "📋 تبلیغ‌های این دکمه:\n"
        for a in rows[:15]:
            mark = "✅" if a["enabled"] else "❌"
            text += (f"{mark} <b>#{a['id']}</b> [{a['type']}] {(a['title'] or '-')[:24]}\n"
                     f"   👁 {a['impressions']} نمایش · 👆 {a['clicks']} کلیک\n")
            kb.append([
                InlineKeyboardButton(text=f"{'🔴' if a['enabled'] else '🟢'} #{a['id']}",
                                     callback_data=f"ad:toggle:{a['id']}"),
                InlineKeyboardButton(text=f"🗑 #{a['id']}", callback_data=f"ad:del:{a['id']}"),
            ])
    else:
        text += "هنوز تبلیغی برای این دکمه ثبت نشده؛ با «➕ ثبت تبلیغ» یکی بسازید (جایگاه خودکار connect_full است).\n"
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="m:ads")])
    await cb.message.edit_text(text[:3900], reply_markup=InlineKeyboardMarkup(inline_keyboard=kb),
                               parse_mode="HTML")


@router.callback_query(F.data == "ad:bar:onoff")
async def cb_ad_bar_onoff(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    on = get_setting("ad_enabled", "1") == "1" and get_setting("connect_ad_enabled", "1") == "1"
    if on:
        set_setting("connect_ad_enabled", "0")
    else:
        set_setting("ad_enabled", "1")
        set_setting("connect_ad_enabled", "1")
    await render_ad_bar(cb)
    await cb.answer("ذخیره شد؛ با همگام‌سازی بعدی اپ اعمال می‌شود")


@router.callback_query(F.data == "ad:bar:add")
async def cb_ad_bar_add(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(AddAd.type)
    await state.update_data(preset_placement="connect_full")
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="✋ تبلیغ خودم (عکس/متن/لینک تلگرام)", callback_data="adtype:manual")],
        [InlineKeyboardButton(text="🧩 Google AdMob", callback_data="adtype:google")],
        [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="ad:bar")],
    ])
    await cb.message.edit_text("➕ تبلیغ برای دکمهٔ «تماشای تبلیغ»\nجایگاه: connect_full (خودکار)\nنوع تبلیغ؟",
                               reply_markup=kb)
    await cb.answer()


@router.callback_query(F.data == "ad:add")
async def cb_ad_add(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(AddAd.type)
    await state.update_data(preset_placement="")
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
    data = await state.get_data()
    preset = data.get("preset_placement") or ""
    if preset:
        await state.update_data(placement=preset)
        if t == "google":
            await state.set_state(AddAd.admob_app_id)
            await cb.message.edit_text("AdMob App ID را بفرستید (یا '-' اگر نمی‌خواهید):")
        else:
            await state.set_state(AddAd.title)
            await cb.message.edit_text("عنوان تبلیغ / Ad title:")
        return await cb.answer()
    await state.set_state(AddAd.placement)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="بالای صفحه / Top banner", callback_data="adpl:top")],
        [InlineKeyboardButton(text="موقع اتصال (متن کوتاه) / On connect", callback_data="adpl:connect")],
        [InlineKeyboardButton(text="📺 فول‌اسکرین موقع اتصال / Full screen on connect", callback_data="adpl:connect_full")],
        [InlineKeyboardButton(text="📺 فول‌اسکرین موقع قطع / Full screen on disconnect", callback_data="adpl:disconnect_full")],
        [InlineKeyboardButton(text="🔔 نوتیفیکیشن گوشی / Phone notification", callback_data="adpl:notification")],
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
    ad_type = data.get("type", "manual")
    placement = data.get("placement", "top")
    aid = upsert_ad(ad_type, placement, 1, data.get("title",""), data.get("body",""), data.get("image_url",""), data.get("click_url",""), "", "")
    await state.clear()
    if placement == "notification":
        note = ("\n\n🔔 این تبلیغ به‌صورت <b>نوتیفیکیشن اپ</b> روی گوشی همه کاربران ارسال می‌شود."
                "\nتعداد گوشی‌هایی که نوتیف روی آن‌ها نمایش داده شده را در «📋 لیست تبلیغات» "
                "و «📊 آمار تبلیغات» (خط 📲) می‌توانید ببینید.")
        await msg.answer(f"✅ تبلیغ ذخیره شد. ID: {aid}{note}", reply_markup=ads_menu(), parse_mode="HTML")
        return
    note = " (تا بازدید کاربر از کانال بسته نمی‌شود)" if ad_type == "channel" else ""
    await msg.answer(f"✅ تبلیغ ذخیره شد{note}. ID: {aid}", reply_markup=ads_menu())

# --- Users ---
def users_menu():
    kb = [
        [InlineKeyboardButton(text="📋 لیست کاربران / List users", callback_data="usr:list")],
        [InlineKeyboardButton(text="🎛 تنظیم حجم کاربر / Set quota", callback_data="usr:setquota")],
        [InlineKeyboardButton(text="♻️ ریست مصرف / Reset usage", callback_data="usr:reset")],
        [InlineKeyboardButton(text="⛔️ بلاک/آن‌بلاک / Block-Unblock", callback_data="usr:block")],
        [InlineKeyboardButton(text="🧹 پاک کردن همه کاربران به‌جز آخرین", callback_data="usr:nuke")],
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
    try:
        # the admin's volume change must reach the user's own panel client too
        await panel.sync_quota(device_id)
    except Exception:
        pass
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


def online_window_text():
    try:
        return f"{online_window_s()} ثانیه"
    except Exception:
        return "-"


# --- Categorized settings panel ---
# One description per key so the admin always knows what a switch does before touching it.
CATEGORIES = {
    "channel": {
        "label": "🔐 کانال و عضویت / Channel",
        "header": "🔐 <b>کانال و عضویت اجباری</b>\nهرچه اینجا ست می‌شود، شرط ورود کاربر به برنامه است: کانال، بررسی عضویت و آیدی ربات.",
        "items": [
            ("set", "force_join_channel", "📢 کانال اجباری",
             "آیدی کانالی که کاربر باید عضو شود (با @ یا لینک کامل). برای حذف '-' بفرستید."),
            ("toggle", "verify_join", "🔎 احراز عضویت",
             "روشن = ربات با تلگرام چک می‌کند کاربر واقعاً عضو کانال باشد. خاموش = فقط پیام عضویت نشان داده می‌شود."),
            ("set", "bot_username", "🤖 آیدی ربات",
             "نام کاربری ربات که در اپ نشان داده می‌شود (اتصال به ربات). با @ یا بدون @؛ خالی = خودکار از تلگرام."),
            ("btn", "lock:probe", "🔐 تست قفل کانال",
             "همین حالا بررسی می‌کند ربات ادمین کانال هست و قفل واقعاً کار می‌کند."),
        ],
    },
    "app": {
        "label": "🎨 ظاهر برنامه / Appearance",
        "header": "🎨 <b>ظاهر برنامه</b>\nنام، تم رنگی و جای منوی ناوبری در اپ اندروید. تغییرات با همگام‌سازی یا باز‌کردن مجدد اپ اعمال می‌شود.",
        "items": [
            ("set", "app_name", "📛 نام اپ",
             "نامی که بالای برنامه نمایش داده می‌شود. مثال: MITARSOM VPN"),
            ("set", "default_lang", "🌐 زبان پیش‌فرض",
             "زبان اولیه اپ برای کاربر جدید: فقط fa یا en"),
            ("btn", "theme:pick", "🎨 تم برنامه", None, "theme"),
            ("btn", "nav:top", "⬆️ نویگیشن بالا", None, "navtop"),
            ("btn", "nav:bottom", "⬇️ نویگیشن پایین", None, "navbottom"),
        ],
    },
    "quota": {
        "label": "📦 حجم و کاربران / Quota & users",
        "header": "📦 <b>حجم و کاربران</b>\nحجم پیش‌فرض هر کاربر تازه و حالت نگهداری کل سرویس.",
        "items": [
            ("set", "default_quota_gb", "📦 حجم پیش‌فرض",
             "حجم اولیه هر کاربر جدید به گیگابایت (عدد خالی). مثال: 5 یا 10"),
            ("set", "maintenance", "🚧 حالت نگهداری",
             "1 = برنامه برای همه در حالت نگهداری است و اتصال قطع می‌شود. 0 = عادی."),
        ],
    },
    "fair": {
        "label": "⚖️ عدالت سرعت / Fair speed",
        "header": "⚖️ <b>عدالت سرعت</b>\nپهنای کل لینک بین کاربران آنلاین تقسیم می‌شود تا یک نفر کل خط را نبلعد. همه سرعت‌ها بر حسب KB/s.",
        "items": [
            ("toggle", "fair_mode", "⚖️ محدودیت سرعت",
             "روشن = اپ سهم منصفانه هر کاربر را اعمال می‌کند. خاموش = بدون هیچ محدودیتی."),
            ("set", "link_capacity_kbps", "🔗 پهنای لینک",
             "کل پهنای لینک سرور بر حسب KB/s (عدد خالی، بدون واحد). مثال: 6144 ≈ 6 Mbps"),
            ("set", "max_speed_kbps", "🔝 سقف هر کاربر",
             "حداکثر سرعت هر کاربر (KB/s). 0 = بدون سقف. مثال: 1536"),
            ("set", "min_speed_kbps", "🔰 کف هر کاربر",
             "حداقل سرعتی که حتی در شلوغی به هر کاربر می‌ماند (KB/s). مثال: 96"),
            ("set", "online_window_s", "🕐 پنجره آنلاین",
             "کاربری که تا این ثانیه قبل آخرین heartbeat را زده، آنلاین حساب می‌شود. عدد بین 15 تا 3600. مثال: 120"),
            ("btn", "fair:view", "📊 وضعیت فعلی محدودیت", None, "fair"),
        ],
    },
    "ads": {
        "label": "📣 تبلیغات / Ads",
        "header": "📣 <b>تبلیغات</b>\nکلیدهای خاموش/روشن هر جایگاه. بقیه کار تبلیغ (افزودن، لیست، آمار 📲) در منوی «📣 تبلیغات» است.",
        "items": [
            ("toggle", "ad_enabled", "📣 همه تبلیغات",
             "کلید اصلی. خاموش = هیچ تبلیغی به گوشی نمی‌رسد."),
            ("toggle", "top_banner_enabled", "🔝 بنر بالا",
             "روشن = بنر بالای صفحه اصلی برنامه نمایش داده می‌شود."),
            ("toggle", "connect_ad_enabled", "📺 تبلیغ اتصال/قطع",
             "روشن = تبلیغ‌های موقع اتصال (متنی و فول‌اسکرین) نمایش داده می‌شوند."),
            ("toggle", "notif_ad_enabled", "🔔 نوتیف تبلیغاتی",
             "روشن = تبلیغ با جایگاه «نوتیفیکیشن گوشی» روی نوار اعلان ارسال می‌شود."),
            ("btn", "m:ads", "📣 مدیریت و آمار تبلیغات",
             "افزودن، لیست و آمار 📲 گوشی‌هایی که تبلیغ را دریافت کرده‌اند."),
        ],
    },
    "notify": {
        "label": "🔔 اطلاعیه‌ها و نوتیفیکیشن / Notices",
        "header": "🔔 <b>اطلاعیه‌ها و نوتیفیکیشن</b>\nعنوان نوتیفیکیشن‌هایی که اپ روی گوشی نشان می‌دهد و ارسال پیام برای همه کاربران.",
        "items": [
            ("set", "notice_title", "📣 عنوان اطلاعیه",
             "تیتری که بالای نوتیف اطلاعیه‌ها (broadcast) روی گوشی نوشته می‌شود. مثال: اطلاعیه"),
            ("set", "notif_title", "🛡 عنوان نوتیف VPN",
             "تیتر نوتیفیکیشن‌های خودِ برنامه (اتصال/قطع VPN) روی گوشی. مثال: Ayande VPN"),
            ("btn", "bc:send", "📣 نوشتن و ارسال نوتیف برای همه", None, "bcsend"),
            ("btn", "bc:list", "🗂 لیست اطلاعیه‌ها", None, "bclist"),
        ],
    },
    "support": {
        "label": "🛠 پشتیبانی و عیب‌یابی / Support",
        "header": "🛠 <b>پشتیبانی و عیب‌یابی</b>\nآیدی پشتیبانی که در اپ نشان داده می‌شود و گزارش خرابی‌های ارسال‌شده از گوشی‌ها.",
        "items": [
            ("set", "support_username", "🛠 پشتیبانی",
             "یوزرنیم پشتیبانی که در برنامه نشان داده می‌شود (بدون @). برای حذف '-' بفرستید."),
            ("btn", "crash:view", "🐞 گزارش خرابی اپ", None, "crash"),
        ],
    },
    "panel": {
        "label": "🖥 پنل 3x-ui / Private clients",
        "header": "🖥 <b>پنل 3x-ui و سرور اختصاصی</b>\nبا وارد کردن آدرس + یوزرنیم + پسورد پنل 3x-ui، هر کاربر کلاینت <b>اختصاصی خودش</b> را روی پنل می‌گیرد. مدارک پنل فقط پیش سرور می‌ماند؛ کاربر هرگز لینک یا رمز پنل را نمی‌بیند.",
        "items": [
            ("toggle", "panel_enabled", "🖥 فعال‌سازی پنل",
             "روشن = ساخت خودکار کلاینت اختصاصی برای کاربران. خاموش = همه‌چیز مثل قبل، بدون پنل."),
            ("set", "panel_server_host", "🌐 آدرس اتصال کاربران",
             "آدرس/IP که گوشی‌ها با آن به سرور وصل می‌شوند (نه آدرس پنل مدیریت!). مثال: 5.1.2.3 یا vpn.example.com"),
            ("set", "panel_limit_ip", "👤 محدودیت IP کلاینت",
             "هر کلاینت چند IP هم‌زمان حق داشته باشد (عدد خالی). پیشنهاد: 1"),
            ("toggle", "panel_auto_assign", "⚙️ واگذاری خودکار",
             "روشن = هر بار که کاربری حجم می‌گیرد (گردونه، تبلیغ، جایزه اول) حجم روی کلاینت اختصاصی‌اش هم اعمال می‌شود."),
            ("btn", "pnl:add", "➕ افزودن پنل",
             "ویزارد: نام ← آدرس ← یوزرنیم ← پسورد ← پروتکل ← انتخاب inbound از روی پنل."),
            ("btn", "pnl:test", "🔌 تست اتصال",
             "همین حالا وارد پنل‌ها می‌شود و تعداد inboundها را نشان می‌دهد."),
            ("btn", "pnl:list", "📋 لیست پنل‌ها",
             "نمایش با رمز ماسک‌شده + دکمه حذف.", "panels"),
            ("btn", "pnl:testdev", "🧪 ساخت اکانت تست",
             "با یک device_id آزمایش می‌کند کلاینت اختصاصی درست ساخته می‌شود."),
            ("btn", "pnl:eps", "📄 کلاینت‌های ساخته‌شده",
             "۱۵ کلاینت آخرِ user_endpoints با وضعیت همگام‌سازی.", "eps"),
        ],
    },
    "wheel": {
        "label": "🎡 گردونه شانس / Wheel",
        "header": "🎡 <b>گردونه جایزه</b>\nهر کاربر به‌صورت پیش‌فرض هر ۴۸ ساعت یک بار می‌چرخاند. قرعه‌کشی سمت سرور است. جایزه حجمی روی کلاینت اختصاصی کاربر هم اعمال می‌شود.",
        "items": [
            ("toggle", "wheel_enabled", "🎡 فعال بودن گردونه",
             "خاموش = صفحه گردونه در اپ غیرفعال و پاسخ spin می‌شود «off»."),
            ("toggle", "claim_guard", "🛡 پاسداری جایزه نصب اول",
             "روشن = جایزه حجم نصب اول (fp) فقط یک بار به هر اثر انگشت دستگاه داده می‌شود؛ پاک کردن داده یا نصب مجدد فایده ندارد. خاموش = رفتار قدیمی."),
            ("set", "wheel_cooldown_h", "⏱ فاصله دو چرخش",
             "هر چند ساعت یک بار کاربر می‌تواند بچرخاند (عدد خالی). پیش‌فرض 48."),
            ("set", "first_claim_gb", "🎁 حجم نصب اول",
             "چند گیگابایت به اولین نصب هر دستگاه (عدد اعشاری مجاز). پیش‌فرض 1"),
            ("set", "ad_reward_gb", "📺 جایزه هر تبلیغ",
             "به ازای تماشای کامل یک تبلیغ فول‌اسکرین چند گیگ حجم داده می‌شود (اعشاری مجاز). پیش‌فرض 1"),
            ("set", "ad_reward_daily_cap", "🚦 سقف روزانه تبلیغ",
             "هر دستگاه حداکثر چند جایزه تبلیغ در روز بگیرد (عدد خالی، 0 = نامحدود). پیش‌فرض 3"),
            ("set", "ad_reward_min_ms", "⏳ حداقل زمان تماشا",
             "تبلیغ باید دست‌کم چند میلی‌ثانیه باز مانده باشد تا جایزه بگیرد. پیش‌فرض 12000"),
            ("btn", "whl:edit", "🎯 ویرایش ۸ خانهٔ گردونه",
             "متن، ایموجی، نوع جایزه (حجم/روز/اختصاصی/پوچ)، مقدار و شانس هر خانه."),
            ("btn", "whl:last", "🧾 آخرین چرخش‌ها",
             "۱۵ چرخش اخیر کاربران با خانه‌ای که آمده."),
        ],
    },
    "strings": {
        "label": "✍️ متن‌های اپ / App texts",
        "header": "✍️ <b>متن‌های برنامه</b>\nهر دکمه و برچسب اپ را از همین‌جا عوض کنید؛ بدون نیاز به APK جدید، با همگام‌سازی اپ اعمال می‌شود.",
        "items": [
            ("btn", "str:list", "📝 ویرایش متن‌ها",
             "لیست همهٔ کلیدهای متن با مقدار فعلی؛ روی هرکدام بزنید و متن جدید بفرستید.", "strcount"),
            ("btn", "str:reset", "♻️ بازگردانی همه",
             "همهٔ متن‌های دست‌نویس پاک می‌شوند و اپ به متن‌های پیش‌فرض خودش برمی‌گردد."),
        ],
    },
    "stickers": {
        "label": "😊 ایموجی و استیکر / Stickers",
        "header": ("😊 <b>ایموجی و استیکر اپ</b>\n"
                   "روی خانه‌ای بزنید، بعد <b>استیکر متحرک تلگرام، گیف، ویدیو، عکس یا فایل tgs/json</b> "
                   "بفرستید؛ ربات خودش آن را به Lottie تبدیل می‌کند، <b>پنج نسخه با رنگ تم</b> می‌سازد و "
                   "شما یکی را انتخاب می‌کنید — بدون ساخت APK جدید. "
                   "از <b>🎨 استیکر اختصاصی هر تم</b> می‌توانید برای هر پوسته استیکر جدا بگذارید."),
        "items": [
            ("btn", "stk:pertheme", "🎨 استیکر اختصاصی هر تم",
             "برای هر پوسته یک استیکر؛ پنج نسخه با رنگ همان تم ساخته می‌شود و انتخابی شما ذخیره می‌شود."),
            ("btn", "stk:header", "🖼 هدر برنامه", "ایموجی کنار نام آینده VPN."),
            ("btn", "stk:power_on", "🟢 دکمه وصل", "استیکر وسط دایره وقتی وصل هستید."),
            ("btn", "stk:power_off", "🔴 دکمه قطع", "استیکر وسط دایره وقتی قطع هستید."),
            ("btn", "stk:splash", "🚀 صفحه شروع", "استیکر اسپلش."),
            ("btn", "stk:wheel", "🎡 گردونه", "استیکر صفحه گردونه."),
            ("btn", "stk:prize", "🏆 جایزه", "استیکر پنجره جایزه."),
            ("btn", "stk:test", "🧪 نوار پایین: تست", "آیکن تست سرعت."),
            ("btn", "stk:volume", "🎁 نوار پایین: حجم", "آیکن افزودن حجم."),
            ("btn", "stk:channel", "📣 نوار پایین: کانال", "آیکن کانال تلگرام."),
            ("btn", "stk:ad", "🪙 نوار پایین: تبلیغ", "آیکن تبلیغ جایزه‌دار."),
            ("btn", "stk:servers", "🖥 منو: سرورها", "آیکن ردیف سرورها."),
            ("btn", "stk:themes", "🎨 منو: تم‌ها", "آیکن ردیف پوسته‌ها."),
            ("btn", "stk:usage", "📊 منو: مصرف", "آیکن ردیف مصرف."),
            ("btn", "stk:about", "📝 منو: درباره ما", "آیکن ردیف درباره ما."),
            ("btn", "stk:support", "🛟 منو: پشتیبانی", "آیکن ردیف پشتیبانی."),
            ("btn", "stk:reload", "🔄 منو: بروزرسانی", "آیکن ردیف بروزرسانی از سرور."),
            ("btn", "stk:quota", "🪙 آیکن حجم/سکه", "برای ردیف‌های سفارشی منو با هدف app:quota."),
            ("btn", "stk:gift", "🎁 آیکن هدیه", "برای ردیف‌های سفارشی منو با هدف app:gift."),
            ("btn", "stk:phone", "📱 آیکن تماس", "برای ردیف‌های سفارشی منو با هدف app:phone."),
            ("btn", "stk:del:header", "🗑 حذف هدر", None),
            ("btn", "stk:del:power_on", "🗑 حذف دکمه وصل", None),
            ("btn", "stk:del:power_off", "🗑 حذف دکمه قطع", None),
            ("btn", "stk:del:splash", "🗑 حذف اسپلش", None),
            ("btn", "stk:del:wheel", "🗑 حذف گردونه", None),
            ("btn", "stk:del:prize", "🗑 حذف جایزه", None),
            ("btn", "stk:clearall", "🧹 حذف همه استیکرها", "همهٔ استیکرهای دست‌نویس پاک می‌شوند."),
        ],
    },
}


def _dyn_label(kind, key, s, fair, crashes):
    """Button label that carries the CURRENT value of the setting."""
    on = lambda v: "✅ روشن" if (v or "1") == "1" else "❌ خاموش"
    if kind == "toggle":
        return f"{on(s.get(key))} · {key}"
    if key == "default_quota_gb":
        return f"📦 حجم پیش‌فرض: {s.get('default_quota_gb', '5')} GB"
    if key == "app_name":
        return f"📛 نام اپ: {s.get('app_name', 'MITARSOM VPN')}"
    if key == "default_lang":
        return f"🌐 زبان پیش‌فرض: {s.get('default_lang', 'fa')}"
    if key == "maintenance":
        return f"🚧 نگهداری: {on(s.get('maintenance', '0'))}"
    if key == "support_username":
        return f"🛠 پشتیبانی: @{(s.get('support_username') or '').lstrip('@') or '-'}"
    if key == "force_join_channel":
        ch = channel_handle(s.get("force_join_channel", ""))
        return f"📢 کانال اجباری: @{ch or '-'}"
    if key == "bot_username":
        return f"🤖 آیدی ربات: @{(s.get('bot_username') or '').lstrip('@') or 'خودکار'}"
    if key == "notice_title":
        return f"📣 عنوان اطلاعیه: {s.get('notice_title') or 'اطلاعیه'}"
    if key == "notif_title":
        return f"🛡 عنوان نوتیف VPN: {s.get('notif_title') or 'Ayande VPN'}"
    if key == "link_capacity_kbps":
        return f"🔗 پهنای لینک: {kb_speed(fair['capacity'])}"
    if key == "max_speed_kbps":
        return f"🔝 سقف کاربر: {kb_speed(fair['ceiling'])}"
    if key == "min_speed_kbps":
        return f"🔰 کف کاربر: {kb_speed(fair['floor'])}"
    if key == "online_window_s":
        return f"🕐 پنجره آنلاین: {online_window_text()}"
    if key == "wheel_cooldown_h":
        return f"⏱ فاصله دو چرخش: {s.get('wheel_cooldown_h', '48')} ساعت"
    if key == "first_claim_gb":
        return f"🎁 حجم نصب اول: {s.get('first_claim_gb', '1')} GB"
    if key == "ad_reward_gb":
        return f"📺 جایزه هر تبلیغ: {s.get('ad_reward_gb', '1')} GB"
    if key == "ad_reward_daily_cap":
        return f"🚦 سقف روزانه تبلیغ: {s.get('ad_reward_daily_cap', '3')}"
    if key == "ad_reward_min_ms":
        return f"⏳ حداقل زمان تماشا: {s.get('ad_reward_min_ms', '12000')} ms"
    if key == "panel_server_host":
        return f"🌐 آدرس اتصال کاربران: {s.get('panel_server_host') or 'تنظیم نشده ⚠️'}"
    if key == "panel_limit_ip":
        return f"👤 محدودیت IP هر کلاینت: {s.get('panel_limit_ip', '1')}"
    return f"{key}: {s.get(key, '-') or '-'}"


def _btn_text(bkey, s, fair, crashes):
    if bkey == "theme":
        return f"🎨 تم فعلی: {theme_label(s.get('app_theme', 'aurora'))}"
    if bkey == "navtop":
        n = len([x for x in (s.get("nav_top") or "").splitlines() if x.strip()])
        return f"⬆️ نویگیشن بالا: {n} آیتم" if n else "⬆️ نویگیشن بالا: بدون آیتم"
    if bkey == "navbottom":
        n = len([x for x in (s.get("nav_bottom") or "").splitlines() if x.strip()])
        return f"⬇️ نویگیشن پایین: {n} آیتم" if n else "⬇️ نویگیشن پایین: بدون آیتم"
    if bkey == "fair":
        return f"📊 الان آنلاین: {fair['online']} · سهم هرکس: {kb_speed(fair['cap'])}"
    if bkey == "crash":
        return f"🐞 گزارش خرابی: {crashes['total']} مورد از {crashes['devices']} دستگاه"
    if bkey == "bcsend":
        return "📣 نوشتن و ارسال نوتیف برای همه"
    if bkey == "bclist":
        return "🗂 لیست اطلاعیه‌ها و آمار دیده‌شدن"
    if bkey == "panels":
        return f"📋 لیست پنل‌ها: {len(list_panels())} پنل"
    if bkey == "eps":
        return f"📄 کلاینت‌های اختصاصی: {len(list_endpoints(200))} مورد"
    if bkey == "strcount":
        return f"📝 ویرایش متن‌ها ({len(get_ui_strings())} متن دست‌نویس)"
    return bkey


def category_menu(cat):
    """One screen per category: every item = a description line + a current-value button."""
    spec = CATEGORIES[cat]
    s = all_settings()
    fair = fairness_summary()
    crashes = crash_stats()
    lines = [spec["header"], ""]
    kb = []
    for item in spec["items"]:
        kind = item[0]
        if kind in ("set", "toggle"):
            _, key, emoji_label, desc = item
            cb = f"{kind}:cfg:{cat}:{key}"
            lines.append(f"🏷 {emoji_label} — {desc}")
            kb.append([InlineKeyboardButton(text=_dyn_label(kind, key, s, fair, crashes), callback_data=cb)])
        else:
            _, cb, static, desc = item[0], item[1], item[2], (item[3] if len(item) > 3 else None)
            bkey = item[4] if len(item) > 4 else None
            label = _btn_text(bkey, s, fair, crashes) if bkey else static
            if desc:
                lines.append(f"🏷 {static} — {desc}")
            kb.append([InlineKeyboardButton(text=label, callback_data=cb)])
        lines.append("")
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت به تنظیمات", callback_data="m:settings")])
    text = "\n".join(lines)
    return InlineKeyboardMarkup(inline_keyboard=kb), text[:3900]


def settings_menu(cat=None):
    """Category screen markup; no/unknown arg = root category list (keeps old call sites working)."""
    if cat in CATEGORIES:
        kb, _ = category_menu(cat)
        return kb
    return settings_root_menu()


def settings_root_menu():
    kb = [[InlineKeyboardButton(text=spec["label"], callback_data=f"cfg:{name}")]
          for name, spec in CATEGORIES.items()]
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت / Back", callback_data="m:main")])
    return InlineKeyboardMarkup(inline_keyboard=kb)


async def settings_back(state):
    """Where action screens (🔐/⚖️/🐞) return to: the category the admin came from, else root."""
    try:
        cat = (await state.get_data() or {}).get("cfg_cat")
    except Exception:
        cat = None
    if cat in CATEGORIES:
        return back_menu(f"cfg:{cat}")
    return back_menu("m:settings")


@router.callback_query(F.data == "m:settings")
async def cb_settings(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    text = ("⚙️ <b>تنظیمات برنامه</b>\n\nهر دسته یک صفحه دارد؛ داخل هر دسته توضیح کامل آن گزینه "
            "نوشته شده و روی دکمهٔ مقدار فعلی بزنید تا تغییرش دهید.")
    await cb.message.edit_text(text, reply_markup=settings_root_menu(), parse_mode="HTML")
    await cb.answer()


@router.callback_query(F.data.startswith("cfg:"))
async def cb_cfg_category(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    cat = cb.data.split(":", 1)[1]
    if cat not in CATEGORIES: return await cb.answer("Unknown category", show_alert=True)
    # Remember where the admin is so action screens (📊/🐞) can return to the same category.
    await state.update_data(cfg_cat=cat)
    kb, text = category_menu(cat)
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer()


@router.callback_query(F.data.startswith("toggle:"))
async def cb_toggle_key(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    raw = cb.data.split(":", 1)[1]
    parts = raw.split(":")
    cat, key = (parts[1], ":".join(parts[2:])) if parts[0] == "cfg" else ("", raw)
    new = "0" if get_setting(key, "1") == "1" else "1"
    set_setting(key, new)
    if cat in CATEGORIES:
        kb, text = category_menu(cat)
        await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    else:
        await cb.message.edit_text("⚙️ تنظیمات / Settings", reply_markup=settings_menu())
    await cb.answer("Saved")


@router.callback_query(F.data.startswith("set:"))
async def cb_set_key(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    raw = cb.data.split(":", 1)[1]
    parts = raw.split(":")
    cat, key = (parts[1], ":".join(parts[2:])) if parts[0] == "cfg" else ("", raw)
    await state.update_data(key=key, cat=cat)
    await state.set_state(SettingsEdit.value)
    desc = ""
    for item in CATEGORIES.get(cat, {}).get("items", []):
        if len(item) >= 4 and item[0] in ("set", "toggle") and item[1] == key:
            desc = f"🏷 {item[2]} — {item[3]}\n\n"
            break
    prompts = {
        "default_quota_gb": "حجم پیش‌فرض هر کاربر جدید به گیگابایت (عدد خالی) بفرستید.\nمثال: 5 یا 10",
        "app_name": "نام اپ را بفرستید.\nمثال: MITARSOM VPN",
        "support_username": "یوزرنیم پشتیبانی (بدون @) یا '-' برای حذف.",
        "force_join_channel": "آیدی کانال اجباری (مثال: @mitarsom یا لینک کامل) یا '-' برای حذف.",
        "bot_username": "نام کاربری ربات (با @ یا بدون @، مثال: @mitarsom_bot) یا '-' برای خالی/خودکار.",
        "maintenance": "حالت نگهداری؟ 1 = کل برنامه در حالت نگهداری، 0 = عادی",
        "default_lang": "زبان پیش‌فرض: فقط fa یا en",
        "link_capacity_kbps": "کل پهنای لینک بر حسب KB/s (عدد خالی).\nمثال: 6144 ≈ 6 Mbps",
        "max_speed_kbps": "سقف سرعت هر کاربر (KB/s). 0 = بدون سقف. مثال: 1536",
        "min_speed_kbps": "حداقل سرعت هر کاربر در شلوغی (KB/s). مثال: 96",
        "online_window_s": "پنجره آنلاین (ثانیه، عدد بین 15 تا 3600). مثال: 120",
        "notice_title": "تیتری که بالای نوتیف اطلاعیه‌ها روی گوشی نوشته می‌شود.\nمثال: اطلاعیه",
        "notif_title": "تیتر نوتیفیکیشن‌های اتصال/قطع VPN روی گوشی.\nمثال: Ayande VPN",
        "wheel_cooldown_h": "هر چند ساعت یک‌بار کاربر می‌تواند گردونه را بچرخاند (عدد خالی).\nپیش‌فرض: 48",
        "first_claim_gb": "حجم جایزه نصب اول به گیگابایت (اعشاری مجاز، مثال: 1 یا 0.5).",
        "ad_reward_gb": "جایزه هر تماشای کامل تبلیغ فول‌اسکرین به گیگابایت (اعشاری مجاز).",
        "ad_reward_daily_cap": "سقف تعداد جایزه تبلیغ برای هر دستگاه در روز (عدد خالی، 0 = نامحدود).",
        "ad_reward_min_ms": "حداقل میلی‌ثانیه‌ای که تبلیغ باید باز باشد تا جایزه تعلق بگیرد. مثال: 12000",
        "panel_server_host": "آدرس/IP که گوشی کاربران با آن به سرور وصل می‌شود (آدرس پنل مدیریت نه!).\nمثال: 5.1.2.3 یا vpn.example.com",
        "panel_limit_ip": "تعداد IP هم‌زمان مجاز برای هر کلاینت اختصاصی (عدد خالی). پیشنهاد: 1",
    }
    cur = get_setting(key, "")
    head = f"مقدار فعلی: <code>{cur or '-'}</code>\n\n"
    await cb.message.edit_text(f"{desc}{head}{prompts.get(key, f'Send value for {key}:')}",
                               reply_markup=back_menu(f"cfg:{cat}" if cat in CATEGORIES else "m:settings"),
                               parse_mode="HTML")
    await cb.answer()


NUMERIC_KEYS = {"link_capacity_kbps", "max_speed_kbps", "min_speed_kbps", "default_quota_gb",
                "online_window_s", "wheel_cooldown_h", "ad_reward_daily_cap", "ad_reward_min_ms",
                "panel_limit_ip"}
FLOAT_KEYS = {"first_claim_gb", "ad_reward_gb"}


def normalize_handle(raw):
    """Strip @, t.me links and whitespace from a Telegram handle; ''/'-' clears it."""
    value = (raw or "").strip()
    if value in ("", "-"):
        return ""
    for prefix in ("https://t.me/", "http://t.me/", "t.me/", "https://telegram.me/", "telegram.me/", "@"):
        if value.lower().startswith(prefix):
            value = value[len(prefix):]
            break
    return value.split("/")[0].strip().lstrip("@")


@router.message(SettingsEdit.value)
async def set_value(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    key = data["key"]
    cat = data.get("cat") or ""

    async def done():
        # state.clear() would also forget which category screen we are on; keep that memory alive
        await state.clear()
        if cat in CATEGORIES:
            await state.update_data(cfg_cat=cat)
        elif cat:
            # Legacy bare "cfg:x" keys written before the category prefix existed.
            await state.update_data(cfg_cat=cat[4:] if cat.startswith("cfg:") else cat)

    raw = (msg.text or "").strip()
    markup = settings_menu(cat if cat in CATEGORIES else None)
    if key == "default_lang":
        v = raw.lower()
        if v not in ("fa", "en"):
            return await msg.answer("فقط fa یا en مجاز است. دوباره بفرستید. / Only fa or en.")
        set_setting(key, v)
        await done()
        return await msg.answer(f"✅ ذخیره شد / Saved: {key} = {v}", reply_markup=markup)
    if key == "bot_username":
        v = normalize_handle(raw)
        set_setting(key, v)
        await done()
        done_text = f"✅ ذخیره شد / Saved: bot_username = @{v}" if v else "✅ bot_username خالی شد (از تلگرام خودکار پر می‌شود)."
        return await msg.answer(done_text, reply_markup=markup)
    if key == "maintenance":
        if raw not in ("0", "1"):
            return await msg.answer("فقط 0 یا 1 بفرستید. / Only 0 or 1.")
        set_setting(key, raw)
        await done()
        return await msg.answer(f"✅ ذخیره شد / Saved: maintenance = {raw}", reply_markup=markup)
    if key == "online_window_s":
        if not raw.isdigit():
            return await msg.answer("فقط عدد صحیح (ثانیه) بفرستید. / Whole seconds please.")
        n = int(raw)
        if n < 15 or n > 3600:
            return await msg.answer("❌ مقدار نامعتبر: پنجره آنلاین باید بین 15 تا 3600 ثانیه باشد "
                                    "(مثلاً 120). دوباره بفرستید.")
        set_setting(key, str(n))
        await done()
        return await msg.answer(f"✅ ذخیره شد: کاربری تا {n} ثانیه پیش آنلاین حساب می‌شود.",
                                reply_markup=markup)
    if key in FLOAT_KEYS:
        try:
            fnum = float(raw)
        except ValueError:
            return await msg.answer("یک عدد (مثلاً 1 یا 0.5) بفرستید. / Number please.")
        if not 0 <= fnum <= 1000:
            return await msg.answer("مقدار باید بین 0 تا 1000 باشد. دوباره بفرستید.")
        set_setting(key, str(fnum))
        await done()
        return await msg.answer(f"✅ ذخیره شد: {key} = {fnum}", reply_markup=markup)
    val = raw
    if val == "-": val = ""
    if key in NUMERIC_KEYS:
        if not val.isdigit():
            return await msg.answer("فقط عدد صحیح بفرستید (بدون واحد). / Whole number please.")
        set_setting(key, str(int(val)))
        await done()
        fresh = fairness_summary()
        extra = ""
        if key in ("link_capacity_kbps", "max_speed_kbps", "min_speed_kbps"):
            extra = f"\n\nالان آنلاین: {fresh['online']} · سهم هر کاربر: {kb_speed(fresh['cap'])}"
        return await msg.answer(f"✅ ذخیره شد / Saved: {key} = {val}{extra}", reply_markup=markup)
    set_setting(key, val)
    await done()
    await msg.answer(f"✅ ذخیره شد / Saved: {key} = {val}", reply_markup=markup)


@router.callback_query(F.data == "crash:view")
async def cb_crash_view(cb: CallbackQuery, state: FSMContext):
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
        [InlineKeyboardButton(text="🧹 پاک کردن", callback_data="crash:clear")],
    ])
    kb += (await settings_back(state)).inline_keyboard
    await cb.message.edit_text(text[:3800], reply_markup=InlineKeyboardMarkup(inline_keyboard=kb))
    await cb.answer()

@router.callback_query(F.data == "crash:clear")
async def cb_crash_clear(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    clear_crashes()
    try:
        cat = (await state.get_data() or {}).get("cfg_cat")
    except Exception:
        cat = None
    await cb.message.edit_text("🐞 گزارشی نیست.", reply_markup=settings_menu(cat if cat in CATEGORIES else None))
    await cb.answer("Cleared")


@router.callback_query(F.data == "fair:view")
async def cb_fair_view(cb: CallbackQuery, state: FSMContext):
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
    await cb.message.edit_text(text, reply_markup=await settings_back(state), parse_mode="HTML")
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
async def cb_lock_probe(cb: CallbackQuery, bot: Bot, state: FSMContext):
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
    await cb.message.edit_text("\n".join(lines), reply_markup=await settings_back(state), parse_mode="HTML")
    await cb.answer()

# --- Users: one-button cleanup ---
@router.callback_query(F.data == "usr:nuke")
async def cb_usr_nuke(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    total = count_users()
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text=f"⚠️ بله، {max(0, total - 1)} کاربر حذف شود", callback_data="usr:nuke:yes")],
        [InlineKeyboardButton(text="انصراف", callback_data="m:users")],
    ])
    await cb.message.edit_text(
        f"🧹 <b>پاک کردن همه کاربران به‌جز آخرین</b>\n\n"
        f"الان {total} کاربر ثبت شده. با تأیید، همه به‌جز <b>جدیدترین</b> کاربر حذف می‌شوند؛ "
        "به‌همراه لاگ مصرف، اطلاعیه‌های دیده‌شده و کلاینت‌های اختصاصی ساخته‌شده روی پنل.\n"
        "این کار برگشت‌پذیر نیست.",
        reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data == "usr:nuke:yes")
async def cb_usr_nuke_yes(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    res = wipe_users_keep_latest()
    kept = f"<code>{res['kept'][:14]}</code>" if res["kept"] else "کاربری وجود ندارد"
    await cb.message.edit_text(
        f"🧹 انجام شد: {res['deleted']} کاربر حذف شد.\nمانده: {kept}",
        reply_markup=users_menu(), parse_mode="HTML")
    await cb.answer("Done")

# --- 3x-ui panel wizard ---
@router.callback_query(F.data == "pnl:add")
async def cb_pnl_add(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(PanelAdd.name)
    await cb.message.edit_text("🖥 نام پنل را بفرستید (مثلاً «سرور آلمان»):", reply_markup=back_menu("cfg:panel"))
    await cb.answer()

@router.message(PanelAdd.name)
async def pnl_name(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(name=(msg.text or "").strip() or "panel")
    await state.set_state(PanelAdd.url)
    await msg.answer("🌐 آدرس کامل پنل مدیریت 3x-ui را بفرستید (با http/https):\nمثال: https://5.5.5.5:2054/path")

@router.message(PanelAdd.url)
async def pnl_url(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    raw = (msg.text or "").strip().rstrip("/")
    if not raw.startswith(("http://", "https://")):
        return await msg.answer("آدرس باید با http:// یا https:// شروع شود. دوباره بفرستید.")
    await state.update_data(url=raw)
    await state.set_state(PanelAdd.username)
    await msg.answer("👤 نام کاربری پنل را بفرستید:")

@router.message(PanelAdd.username)
async def pnl_user(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(username=(msg.text or "").strip())
    await state.set_state(PanelAdd.password)
    await msg.answer("🔑 رمز عبور پنل را بفرستید (فقط پیش سرور می‌ماند و به کاربران نشان داده نمی‌شود):")

@router.message(PanelAdd.password)
async def pnl_pw(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(password=(msg.text or "").strip())
    await state.set_state(PanelAdd.protocol)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="VLESS", callback_data="pproto:vless"),
         InlineKeyboardButton(text="VMESS", callback_data="pproto:vmess")],
        [InlineKeyboardButton(text="TROJAN", callback_data="pproto:trojan")],
        [InlineKeyboardButton(text="⬅️ انصراف", callback_data="cfg:panel")],
    ])
    await msg.answer("📡 پروتکل پیش‌فرض کلاینت‌ها؟", reply_markup=kb)

@router.callback_query(PanelAdd.protocol, F.data.startswith("pproto:"))
async def pnl_proto(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return
    proto = cb.data.split(":", 1)[1].lower()
    data = await state.get_data()
    await state.clear()
    pid = add_panel(data.get("name", "panel"), data.get("url", ""), data.get("username", ""),
                    data.get("password", ""), protocol=proto)
    okl, obj = await panel.list_inbounds(data.get("url", ""), data.get("username", ""), data.get("password", ""))
    if not okl:
        await cb.message.edit_text(
            f"⚠️ پنل «{data.get('name')}» ذخیره شد اما اتصال برقرار نشد:\n<code>{obj}</code>\n\n"
            "با «🔌 تست اتصال» دوباره امتحان کنید؛ inbound را هم می‌توانید بعداً ست کنید.",
            reply_markup=settings_menu("panel"), parse_mode="HTML")
        return await cb.answer("Saved, but login failed")
    match = next((r for r in obj if r["protocol"] == proto), obj[0] if obj else None)
    if match:
        update_panel(pid, inbound_id=match["id"], port=match["port"] or 0)
    kb = [[InlineKeyboardButton(text=f"#{r['id']} {r['remark'] or r['protocol']}:{r['port']}",
                                callback_data=f"pnl:pick:{pid}:{r['id']}")] for r in obj[:12]]
    kb.append([InlineKeyboardButton(text="⬅️ همین کافیه، ذخیره شد", callback_data="cfg:panel")])
    text = (f"✅ پنل «{data.get('name')}» وصل شد — {len(obj)} inbound.\n"
            f"🎯 inbound خودکار: #{match['id']} {match['remark']} (انتخاب‌شده)\n"
            "اگر خانه دیگری را می‌خواهید از لیست بزنید:")
    await cb.message.edit_text(text[:3900], reply_markup=InlineKeyboardMarkup(inline_keyboard=kb))
    await cb.answer("Panel saved")

@router.callback_query(F.data.startswith("pnl:pick:"))
async def pnl_pick(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    _, _, pid, iid = cb.data.split(":")
    update_panel(int(pid), inbound_id=int(iid))
    await cb.answer("Inbound انتخاب شد")
    await cb.message.edit_text(f"✅ inbound #{iid} برای پنل #{pid} ذخیره شد.",
                               reply_markup=settings_menu("panel"))

def pnl_list_view():
    ps = list_panels()
    if not ps:
        return ("📋 هیچ پنلی ثبت نشده. با «➕ افزودن پنل» شروع کنید.",
                InlineKeyboardMarkup(inline_keyboard=[
                    [InlineKeyboardButton(text="➕ افزودن پنل", callback_data="pnl:add")],
                    [InlineKeyboardButton(text="⬅️ بازگشت", callback_data="cfg:panel")]]))
    lines = ["📋 <b>پنل‌های 3x-ui</b> (رمزها ماسک است؛ فقط پیش سرور می‌ماند)\n"]
    kb = []
    for p in ps:
        mark = "✅" if p["enabled"] else "❌"
        lines.append(f"{mark} <b>#{p['id']} {p['name']}</b> — <code>{p['base_url']}</code>\n"
                     f"   👤 {p['username']} · 🔑 •••• · {p['protocol']} · inbound #{p['inbound_id'] or '-'}")
        kb.append([InlineKeyboardButton(text=f"🗑 حذف #{p['id']} {p['name'][:14]}", callback_data=f"pnl:del:{p['id']}")])
    kb.append([InlineKeyboardButton(text="➕ افزودن پنل", callback_data="pnl:add")])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="cfg:panel")])
    return ("\n".join(lines)[:3900], InlineKeyboardMarkup(inline_keyboard=kb))

@router.callback_query(F.data == "pnl:list")
async def cb_pnl_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    text, kb = pnl_list_view()
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("pnl:del:"))
async def cb_pnl_del(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    delete_panel(int(cb.data.split(":")[2]))
    text, kb = pnl_list_view()
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer("Panel deleted")

@router.callback_query(F.data == "pnl:test")
async def cb_pnl_test(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    ps = list_panels()
    if not ps:
        return await cb.answer("پنلی ثبت نشده", show_alert=True)
    await cb.message.edit_text("🔌 در حال تست اتصال...")
    lines = [f"🔌 <b>تست اتصال به {len(ps)} پنل</b>", f"🖥 کلید اصلی پنل: {'روشن ✅' if get_setting('panel_enabled', '0') == '1' else 'خاموش ❌'}", ""]
    for p in ps[:5]:
        okl, obj = await panel.list_inbounds(p["base_url"], p["username"], p["password"])
        if okl:
            lines.append(f"✅ <b>{p['name']}</b> — ورود موفق · {len(obj)} inbound:")
            for r in obj[:6]:
                lines.append(f"   • #{r['id']} {r['remark'] or '-'} [{r['protocol']}:{r['port']}]")
        else:
            lines.append(f"⛔️ <b>{p['name']}</b> — <code>{obj}</code>")
        lines.append("")
    await cb.message.edit_text("\n".join(lines)[:3900], reply_markup=back_menu("cfg:panel"), parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data == "pnl:testdev")
async def cb_pnl_testdev(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    await state.set_state(PanelTest.device_id)
    await cb.message.edit_text("🧪 یک device_id (واقعی یا آزمایشی) بفرستید تا کلاینت تستی ساخته شود:",
                               reply_markup=back_menu("cfg:panel"))
    await cb.answer()

@router.message(PanelTest.device_id)
async def pnl_testdev_msg(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    dev = (msg.text or "").strip()
    await state.clear()
    if not dev:
        return await msg.answer("device_id خالی بود.")
    res = await panel.assign(dev, float(get_setting("first_claim_gb", "1") or 1), source="manual")
    ep = get_endpoint(dev)
    if res["endpoint"] in ("created", "exists"):
        text = (f"✅ وضعیت: {res['endpoint']}\n📧 email: <code>{(ep or {}).get('email', '-')}</code>\n"
                f"🔗 لینک (فقط برای شما؛ هرگز به کاربر داده نمی‌شود):\n<code>{(ep or {}).get('link', '-')}</code>")
    else:
        text = f"⛔️ نتیجه: {res['endpoint']} — {res['panel_error'] or 'بدون جزئیات'}"
    await msg.answer(text, reply_markup=settings_menu("panel"), parse_mode="HTML")

@router.callback_query(F.data == "pnl:eps")
async def cb_pnl_eps(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    rows = list_endpoints(15)
    if not rows:
        await cb.message.edit_text("📄 هنوز کلاینت اختصاصی‌ای ساخته نشده.",
                                   reply_markup=settings_menu("panel"))
        return await cb.answer()
    lines = ["📄 <b>کلاینت‌های اختصاصی ساخته‌شده (۱۵ مورد اخیر)</b>\n"]
    for r in rows:
        sync = "🔄 همگام" if r["synced"] else "⏳ نیازمند همگام‌سازی"
        lines.append(f"• <code>{(r['device_id'] or '')[:10]}</code> · 📧 {r['email'] or '-'} · "
                     f"🏷 {r['source']} · 📦 {fmt_bytes(r['granted_bytes'])} · {sync}\n   🕒 {seen_short(r.get('updated_at'))}")
    await cb.message.edit_text("\n".join(lines)[:3900], reply_markup=back_menu("cfg:panel"), parse_mode="HTML")
    await cb.answer()

# --- Prize wheel admin ---
WHEEL_KIND_FA = {"gb": "حجم", "days": "روز", "none": "پوچ", "endpoint": "سرور اختصاصی"}

def wheel_edit_view():
    rows = {r["slot"]: r for r in wheel_all()}
    lines = ["🎯 <b>خانه‌های گردونه</b>",
             "روی هر خانه بزنید: متن ← ایموجی ← نوع ← مقدار ← شانس. تا ۸ خانه.",
             "اگر چیزی ست نکنید، ۸ خانه پیش‌فرض (با دو خانه پوچ) استفاده می‌شود.\n"]
    kb = []
    for slot, lb, em, kd, am, wt in WHEEL_DEFAULTS:
        r = rows.get(slot)
        if r:
            amt = f" {r['amount']:g}" if r["kind"] in ("gb", "days") else ""
            txt = f"{'✅' if r['enabled'] else '🚫'} {slot + 1}. {r['emoji']} {r['label']} ({WHEEL_KIND_FA.get(r['kind'], r['kind'])}{amt} · شانس {r['weight']})"
        else:
            txt = f"⚪ {slot + 1}. {em} {lb} (پیش‌فرض · {WHEEL_KIND_FA[kd]} · شانس {wt})"
        lines.append(txt)
        kb.append([InlineKeyboardButton(text=txt[:64], callback_data=f"whl:slot:{slot}")])
    kb.append([InlineKeyboardButton(text="🧾 چرخش‌های اخیر", callback_data="whl:last")])
    kb.append([InlineKeyboardButton(text="🔓 باز کردن چرخش بعدی", callback_data="whl:reset")])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="cfg:wheel")])
    return ("\n".join(lines)[:3900], InlineKeyboardMarkup(inline_keyboard=kb))

@router.callback_query(F.data == "whl:reset")
async def cb_whl_reset(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    n = len(list_spins(1000))
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="⚠️ بله، همه %d چرخش پاک شود" % n, callback_data="whl:reset:yes")],
        [InlineKeyboardButton(text="انصراف", callback_data="whl:edit")],
    ])
    await cb.message.edit_text(
        "🔓 ساعت انتظار گردونه از روی آخرین چرخش هر دستگاه حساب می‌شود.\n"
        "با پاک کردن %d چرخش، همه (از جمله گوشی خودتان) دوباره حق چرخش پیدا می‌کنند.\n"
        "تاریخچه جوایز هم پاک می‌شود؛ حجم‌های داده‌شده دست‌نخورده می‌مانند." % n, reply_markup=kb)
    await cb.answer()

@router.callback_query(F.data == "whl:reset:yes")
async def cb_whl_reset_yes(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    n = clear_spins()
    text, kb = wheel_edit_view()
    await cb.message.edit_text("✅ %d چرخش پاک شد؛ گردونه برای همه باز است.\n\n" % n + text,
                               reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data == "whl:edit")
async def cb_whl_edit(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    text, kb = wheel_edit_view()
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("whl:slot:"))
async def cb_whl_slot(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    slot = int(cb.data.split(":")[2])
    cur = next((r for r in wheel_all() if r["slot"] == slot), None)
    default = next((d for d in WHEEL_DEFAULTS if d[0] == slot), None)
    await state.set_state(WheelPrize.label)
    await state.update_data(slot=slot)
    now = f"{cur['emoji']} {cur['label']}" if cur else (f"{default[1]} {default[2]} (پیش‌فرض)" if default else "-")
    await cb.message.edit_text(f"🏷 خانه {slot + 1} — متن جدید جایزه را بفرستید (بدون ایموجی):\nمقدار فعلی: {now}")
    await cb.answer()

@router.message(WheelPrize.label)
async def whl_label(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    await state.update_data(label=(msg.text or "").strip()[:40] or "جایزه")
    await state.set_state(WheelPrize.emoji)
    await msg.answer("😀 یک ایموجی برای این خانه بفرستید (یا '-' برای 🎁):")

@router.message(WheelPrize.emoji)
async def whl_emoji(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    raw = (msg.text or "").strip()
    if raw == "-":
        raw = "🎁"
    await state.update_data(emoji=raw[:8])
    await state.set_state(WheelPrize.kind)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="📦 حجم (GB)", callback_data="whlkind:gb"),
         InlineKeyboardButton(text="📅 روز (مهلت)", callback_data="whlkind:days")],
        [InlineKeyboardButton(text="🔗 سرور اختصاصی", callback_data="whlkind:endpoint"),
         InlineKeyboardButton(text="🍂 پوچ", callback_data="whlkind:none")],
    ])
    await msg.answer("🎯 نوع جایزه این خانه؟", reply_markup=kb)

@router.callback_query(WheelPrize.kind, F.data.startswith("whlkind:"))
async def whl_kind(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return
    kind = cb.data.split(":", 1)[1]
    await state.update_data(kind=kind)
    await state.set_state(WheelPrize.amount)
    if kind == "none":
        await state.update_data(amount=0)
        await state.set_state(WheelPrize.weight)
        await cb.message.edit_text("⚖️ شانس این خانه (عدد 1 تا 1000)؟ هرچه بزرگ‌تر، بیشتر می‌آید.")
    elif kind == "endpoint":
        await state.update_data(amount=1)
        await state.set_state(WheelPrize.weight)
        await cb.message.edit_text("⚖️ شانس ساخت سرور اختصاصی (عدد 1 تا 1000)؟ (پیشنهاد: عدد کوچک)")
    else:
        unit = "گیگابایت حجم" if kind == "gb" else "روز اعتبار"
        await cb.message.edit_text(f"💠 مقدار {unit} را عدد بفرستید (مثلاً 1 یا 3):")
    await cb.answer()

@router.message(WheelPrize.amount)
async def whl_amount(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    try:
        amt = float((msg.text or "").strip())
        if amt < 0 or amt > 1000:
            raise ValueError
    except ValueError:
        return await msg.answer("عدد معتبر (0 تا 1000) بفرستید.")
    await state.update_data(amount=amt)
    await state.set_state(WheelPrize.weight)
    await msg.answer("⚖️ شانس این خانه (عدد 1 تا 1000)؟")

@router.message(WheelPrize.weight)
async def whl_weight(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    try:
        wt = int((msg.text or "").strip())
        if wt < 1 or wt > 1000:
            raise ValueError
    except ValueError:
        return await msg.answer("عدد صحیح 1 تا 1000 بفرستید.")
    data = await state.get_data()
    await state.clear()
    old = next((r for r in wheel_all() if r["slot"] == data["slot"]), None)
    upsert_wheel_prize(data["slot"], data["label"], data["emoji"], data["kind"],
                       data.get("amount", 0), wt, enabled=1 if not old else old["enabled"])
    text, kb = wheel_edit_view()
    await msg.answer(f"✅ خانه {int(data['slot']) + 1} ذخیره شد.", reply_markup=kb)

@router.callback_query(F.data == "whl:last")
async def cb_whl_last(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    rows = list_spins(15)
    if not rows:
        await cb.message.edit_text("🧾 هنوز چرخشی ثبت نشده.", reply_markup=back_menu("cfg:wheel"))
        return await cb.answer()
    lines = ["🧾 <b>۱۵ چرخش اخیر</b>\n"]
    for r in rows:
        lines.append(f"• <code>{(r['device_id'] or '')[:10]}</code> · خانه {int(r['slot']) + 1} "
                     f"· {r['label']} ({WHEEL_KIND_FA.get(r['kind'], r['kind'])} {r['amount']:g}) · {seen_short(r.get('created_at'))}")
    await cb.message.edit_text("\n".join(lines)[:3900], reply_markup=back_menu("cfg:wheel"), parse_mode="HTML")
    await cb.answer()

# --- App strings admin ---
def str_list_view():
    cur = get_ui_strings()
    lines = ["✍️ <b>متن‌های برنامه</b>",
             "روی کلید هر متن بزنید و جدیدش را بفرستید. '-' = بازگشت به پیش‌فرض خود اپ.\n"]
    for key, fa, _ in UI_STRING_KEYS:
        v = cur.get(key)
        lines.append(f"<code>{key}</code> — {fa} — {v if v else '(پیش‌فرض اپ)'}")
    kb, row = [], []
    for key, fa, _ in UI_STRING_KEYS:
        row.append(InlineKeyboardButton(text=key[:24], callback_data=f"str:k:{key}"))
        if len(row) == 2:
            kb.append(row)
            row = []
    if row:
        kb.append(row)
    kb.append([InlineKeyboardButton(text="♻️ بازگردانی همه", callback_data="str:reset")])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت", callback_data="cfg:strings")])
    return ("\n".join(lines)[:3900], InlineKeyboardMarkup(inline_keyboard=kb))

@router.callback_query(F.data == "str:list")
async def cb_str_list(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    text, kb = str_list_view()
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer()

@router.callback_query(F.data.startswith("str:k:"))
async def cb_str_key(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    key = cb.data.split(":", 2)[2]
    meta = next((m for m in UI_STRING_KEYS if m[0] == key), None)
    if not meta: return await cb.answer("کلید ناشناخته", show_alert=True)
    await state.set_state(StrEdit.value)
    await state.update_data(str_key=key)
    cur = get_ui_strings().get(key)
    await cb.message.edit_text(
        f"✍️ <b>{key}</b> — {meta[1]}\n🏷 {meta[2]}\n\nمقدار فعلی: <code>{cur or '(پیش‌فرض اپ)'}</code>\n\n"
        "متن جدید را بفرستید ('-' = حذف و بازگشت به پیش‌فرض):",
        reply_markup=back_menu("str:list"), parse_mode="HTML")
    await cb.answer()

@router.message(StrEdit.value)
async def str_value(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    key = (await state.get_data() or {}).get("str_key")
    await state.clear()
    if key not in [k for k, _, _ in UI_STRING_KEYS]:
        return await msg.answer("کلید نامعتبر بود؛ چیزی ذخیره نشد.")
    raw = (msg.text or "").strip()
    if raw == "-":
        delete_ui_string(key)
        return await msg.answer(f"♻️ «{key}» به پیش‌فرض اپ برگشت.", reply_markup=settings_menu("strings"))
    if len(raw) > 300:
        return await msg.answer("حداکثر ۳۰۰ کاراکتر؛ دوباره بفرستید.")
    set_ui_string(key, raw)
    return await msg.answer(f"✅ ذخیره شد: {key} = {raw}", reply_markup=settings_menu("strings"))

@router.callback_query(F.data == "str:reset")
async def cb_str_reset(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="⚠️ بله، همه متن‌ها پاک شود", callback_data="str:reset:yes")],
        [InlineKeyboardButton(text="انصراف", callback_data="str:list")],
    ])
    await cb.message.edit_text(f"♻️ {len(get_ui_strings())} متن دست‌نویس پاک شود و اپ به پیش‌فرض‌های خودش برگردد؟",
                               reply_markup=kb)
    await cb.answer()

@router.callback_query(F.data == "str:reset:yes")
async def cb_str_reset_yes(cb: CallbackQuery):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    clear_ui_strings()
    text, kb = str_list_view()
    await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
    await cb.answer("Cleared")

# --- Stickers / custom emoji -> Lottie ---
def _lottie_from_blob(raw):
    """Turns a Telegram animated sticker into the Lottie dict the app plays.

    A .tgs payload is a *gzip* compressed Lottie JSON; a premium custom emoji can also arrive as a zip
    holding the json, and a hand-made file may be plain json. All three are the same animation, so all
    three are read here instead of guessing one extension.
    """
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)
    elif raw[:4] in (b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08"):
        with zipfile.ZipFile(io.BytesIO(raw)) as zf:
            names = [n for n in zf.namelist() if n.lower().endswith(".json")]
            if not names:
                raise ValueError("no json inside the archive")
            raw = zf.read(names[0])
    lottie = json.loads(raw.decode("utf-8", "replace").lstrip("﻿"))
    if not isinstance(lottie, dict):
        raise ValueError("not a lottie object")
    if not any(k in lottie for k in ("v", "layers", "w", "h")):
        raise ValueError("json is not a lottie animation")
    return lottie


# theme -> (accent, secondary), copied from values/palette.xml so a sticker the bot paints matches the
# exact colors of the screen it will sit on.
THEME_ACCENT = {
    "aurora": ("#4DD6FF", "#2F7BFF"), "sunset": ("#FFD08A", "#FF7A45"),
    "mint": ("#7DF0C4", "#21C08B"), "grape": ("#C4A6FF", "#8B5CF6"),
    "ember": ("#FFB27A", "#FF5A3C"), "slate": ("#707684", "#5B5F6B"),
    "orchid": ("#E062BF", "#DB4AB7"), "ruby": ("#FF493C", "#FF2C1E"),
    "amber": ("#FFA73C", "#FF981E"), "lemon": ("#FFEA00", "#FFD800"),
    "emerald": ("#28EA9D", "#15D889"), "azure": ("#6083FF", "#4871FF"),
    "violet": ("#A281FA", "#926EF9"),
}
# A per-theme sticker is stored under exactly the key the app reads (UiText/ThemePicker: theme_<name>).
THEME_KEYS = {"theme_" + name for name, _ in THEMES}


def sticker_key_ok(key):
    return bool(key) and bool(SLOT_RE.match(key)) and (key in STICKER_SLOTS or key in THEME_KEYS)


def theme_of_key(key):
    return key[6:] if (key or "").startswith("theme_") else ""


async def _media_bytes(msg, bot):
    """(bytes, file name) for whatever the admin sent: sticker, GIF, video, photo or an uploaded file."""
    if msg.sticker:
        st = msg.sticker
        fid = st.file_id
        fmt = (getattr(st, "format", "") or "").lower()
        if st.is_video or fmt == "video":
            name = "sticker.webm"
        elif getattr(st, "type", "") == "custom_emoji":
            name = "emoji.tgs"
        elif st.is_animated or fmt == "animated":
            name = "sticker.tgs"
        else:
            name = "sticker.webp"
    elif msg.animation:
        fid, name = msg.animation.file_id, (msg.animation.file_name or "anim.mp4")
    elif msg.video:
        fid, name = msg.video.file_id, (msg.video.file_name or "video.mp4")
    elif msg.document:
        fid, name = msg.document.file_id, (msg.document.file_name or "file.bin")
    elif msg.photo:
        fid, name = msg.photo[-1].file_id, "photo.jpg"
    else:
        raise ValueError("نه استیکر بود، نه فایل")
    holder = msg.sticker or msg.animation or msg.video or msg.document or (msg.photo[-1] if msg.photo else None)
    if holder is not None and (getattr(holder, "file_size", 0) or 0) > 5 * 1024 * 1024:
        raise ValueError("فایل بیشتر از ۵ مگابایت است؛ تلگرام دانلودش را به ربات اجازه نمی‌دهد.")
    tmp = os.path.join(sticker_dir(), "_incoming.tmp")
    await bot.download(fid, destination=tmp)
    with open(tmp, "rb") as f:
        raw = f.read()
    try:
        os.remove(tmp)
    except OSError:
        pass
    return raw, name


async def _ask_sticker(msg, state, key):
    """Prompts for the artwork and parks the wizard in StickerWait.slot."""
    await state.set_state(StickerWait.slot)
    await state.update_data(slot=key, pending=[])
    what = ("استیکر تم «%s»" % theme_of_key(key)) if theme_of_key(key) else ("خانهٔ «%s»" % key)
    await msg.answer(
        f"😊 <b>{what}</b>\n"
        "هر کدام از اینها را بفرستید؛ خودم به Lottie تبدیل می‌کنم:\n"
        "• استیکر متحرک تلگرام (TGS)\n"
        "• <b>ایموجی پرمیوم</b>: همان ایموجی را به‌صورت یک پیام متنی بفرستید؛ خودم فایل TGS اش را از تلگرام می‌گیرم\n"
        "• استیکر ویدیویی، گیف (GIF) یا وب‌ام\n"
        "• عکس (PNG / JPG / WebP) — یک نفسِ نرم به آن می‌دهم تا زنده به نظر برسد\n"
        "• فایل tgs / json / zip که خودتان ساخته‌اید\n\n"
        "پس از تبدیل، پنج نسخه با رنگ همین تم می‌سازم و شما یکی را انتخاب می‌کنید.\n"
        "برای انصراف، یک متن ساده بفرستید.",
        reply_markup=back_menu("cfg:stickers"), parse_mode="HTML")

def theme_sticker_menu():
    """The per-theme sticker screen: one row per palette, marked with what is already custom."""
    have = {r["slot"] for r in get_ui_stickers()}
    lines = ["😊 <b>استیکر اختصاصی هر تم</b>",
             "یک تم را انتخاب کنید، بعد استیکر، گیف، ویدیو، عکس یا فایل <b>Lottie/tgs</b> بفرستید. "
             "ربات پنج نسخه با رنگ همان تم می‌سازد؛ هر چه انتخاب کنید جای استیکر قبلی آن تم را "
             "می‌گیرد و فایل قبلی پاک می‌شود.", ""]
    kb = []
    for name, label in THEMES:
        mark = "✅" if ("theme_" + name) in have else "▫️"
        kb.append([InlineKeyboardButton(text="%s %s" % (mark, label), callback_data="stk:theme:" + name)])
    kb.append([InlineKeyboardButton(text="🗑 حذف همهٔ استیکرهای تم‌ها", callback_data="stk:delthemes")])
    kb.append([InlineKeyboardButton(text="⬅️ بازگشت به استیکرها", callback_data="cfg:stickers")])
    return InlineKeyboardMarkup(inline_keyboard=kb), "\n".join(lines)[:3900]


@router.callback_query(F.data.startswith("stk:"))
async def cb_stk(cb: CallbackQuery, state: FSMContext):
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    raw = cb.data.split(":", 1)[1]
    if raw == "clearall":
        kb = InlineKeyboardMarkup(inline_keyboard=[
            [InlineKeyboardButton(text="⚠️ بله، همه حذف شوند", callback_data="stk:clearall:yes")],
            [InlineKeyboardButton(text="انصراف", callback_data="cfg:stickers")],
        ])
        await cb.message.edit_text(f"🧹 هر {len(STICKER_SLOTS)} استیکر دست‌نویس اپ پاک شود؟", reply_markup=kb)
        return await cb.answer()
    if raw == "pertheme":
        kb, text = theme_sticker_menu()
        await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
        return await cb.answer()
    if raw == "delthemes":
        for key in sorted(THEME_KEYS):
            delete_ui_sticker(key)
        kb, text = theme_sticker_menu()
        await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
        return await cb.answer("حذف شد")
    if raw == "clearall:yes":
        for slot in list(STICKER_SLOTS) + sorted(THEME_KEYS):
            delete_ui_sticker(slot)
        kb, text = category_menu("stickers")
        await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
        return await cb.answer("Cleared")
    if raw.startswith("del:"):
        slot = raw[4:]
        if sticker_key_ok(slot):
            delete_ui_sticker(slot)
        kb, text = category_menu("stickers")
        await cb.message.edit_text(text, reply_markup=kb, parse_mode="HTML")
        return await cb.answer("Deleted")
    if raw.startswith("theme:"):
        key = "theme_" + raw[6:]
        if key not in THEME_KEYS:
            return await cb.answer("چنین تمی نداریم", show_alert=True)
        await _ask_sticker(cb.message, state, key)
        return await cb.answer()
    if sticker_key_ok(raw):
        await _ask_sticker(cb.message, state, raw)
        return await cb.answer()
    await cb.answer("نامعلوم")

@router.message(StickerWait.slot, F.sticker | F.animation | F.video | F.document | F.photo)
async def stk_media(msg: Message, state: FSMContext, bot: Bot):
    """Whatever format the admin owns is decoded here, then five themed versions of it are offered."""
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    key = data.get("slot") or ""
    if not sticker_key_ok(key):
        await state.clear()
        return await msg.answer("❌ خانه نامعتبر؛ از منوی استیکرها دوباره شروع کنید.")
    try:
        raw, name = await _media_bytes(msg, bot)
    except Exception as e:
        return await msg.answer(f"⛔️ دانلود نشد: {str(e)[:140]}")
    st = msg.sticker
    await _sticker_offer(msg, state, key, raw, name, ((st.emoji if st else "") or key)[:32])


@router.message(StickerWait.slot,
                F.entities.func(lambda es: bool(es) and any(getattr(e, "type", "") == "custom_emoji" for e in es)))
async def stk_premium(msg: Message, state: FSMContext, bot: Bot):
    """A premium emoji is NOT a sticker update: Telegram sends it as text with a custom_emoji entity,
    which is why it used to fall into the cancel handler. Resolve the id to the real sticker and feed
    that file (tgs / webm / webp) through the same conversion pipeline."""
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    key = data.get("slot") or ""
    if not sticker_key_ok(key):
        await state.clear()
        return await msg.answer("❌ خانه نامعتبر؛ از منوی استیکرها دوباره شروع کنید.")
    ids = [e.custom_emoji_id for e in (msg.entities or [])
           if getattr(e, "type", "") == "custom_emoji" and getattr(e, "custom_emoji_id", None)]
    if not ids:
        return await msg.answer("⛔️ ایموجی پرمیومی در پیام نبود؛ دوباره بفرستید.")
    busy = await msg.answer("⏳ ایموجی پرمیوم را از تلگرام می‌گیرم…")
    try:
        found = await bot.get_custom_emoji_stickers(ids[:1])
        if not found:
            raise ValueError("telegram returned no sticker")
        st = found[0]
        name = "emoji.webm" if st.is_video else ("emoji.tgs" if st.is_animated else "emoji.webp")
        tmp = os.path.join(sticker_dir(), "_incoming.tmp")
        await bot.download(st.file_id, destination=tmp)
        with open(tmp, "rb") as f:
            raw = f.read()
        try:
            os.remove(tmp)
        except OSError:
            pass
    except Exception as e:
        return await busy.edit_text(
            f"⛔️ تلگرام این ایموجی را نداد: {str(e)[:140]}\n"
            "دوباره بفرستید، یا یک متن ساده برای انصراف.")
    await busy.delete()
    await _sticker_offer(msg, state, key, raw, name, ((st.emoji or "") or key)[:32])


async def _sticker_offer(msg: Message, state: FSMContext, key: str, raw: bytes, name: str, emoji: str):
    """Shared tail of the wizard: convert once, build the five themed versions, show the previews."""
    data = await state.get_data()
    theme = data.get("theme") or theme_of_key(key) or (get_setting("app_theme", "aurora") or "aurora")
    accent, second = THEME_ACCENT.get(theme, THEME_ACCENT["aurora"])
    busy = await msg.answer("⏳ دارم تبدیل می‌کنم؛ چند لحظه…")
    try:
        lottie, kind, frames, fps = sl.convert(raw, name)
    except sl.Unsupported as e:
        return await busy.edit_text(f"⛔️ {e}\n\nدوباره بفرستید، یا متنی بفرستید تا انصراف دهم.")
    except Exception as e:
        return await busy.edit_text(f"⛔️ تبدیل ناموفق: {str(e)[:160]}")
    versions = sl.variants(lottie, kind, frames=frames, fps=(fps or 12.0), accent=accent,
                           second=second, theme_label=theme_label(theme))
    paths = sl.save_pending(key, [v[2] for v in versions], sticker_dir())
    await state.update_data(pending=paths, kind=kind, theme=theme, emoji=(emoji or key)[:32])
    shown = 0
    if kind == "frames":
        for i, (vkey, label, _lop, vf) in enumerate(versions):
            gif = sl.gif_from_frames(vf or [], fps=(fps or 12.0))
            if gif:
                await msg.answer_animation(BufferedInputFile(gif, filename="%s_%d.gif" % (key, i)),
                                           caption="%d · %s" % (i + 1, label))
                shown += 1
    if not shown:
        card = sl.swatch_card(sl.swatch_rows(versions, accent, second, lottie))
        if card:
            await msg.answer_photo(BufferedInputFile(card, filename="palette.png"),
                                   caption="🎨 پنج نسخه با رنگ تم «%s» — انیمیشن همان استیکر شماست،"
                                           " فقط رنگ‌ها عوض شده‌اند." % theme_label(theme))
    kb = InlineKeyboardMarkup(inline_keyboard=[
        [InlineKeyboardButton(text="%d · %s" % (i + 1, label), callback_data="svk:%s:%d" % (key, i))]
        for i, (_vkey, label, _lop, _vf) in enumerate(versions)
    ] + [[InlineKeyboardButton(text="🗑 هیچ‌کدام، انصراف", callback_data="cfg:stickers")]])
    await msg.answer("کدام نسخه ذخیره شود؟ همان گزینه‌ای که الان در اپ برای این خانه هست پاک می‌شود.",
                     reply_markup=kb)


@router.callback_query(F.data.startswith("svk:"))
async def cb_stk_pick(cb: CallbackQuery, state: FSMContext):
    """Stores the chosen version under the wizard's key and deletes the sticker that was there."""
    if not admin_only(cb.from_user.id): return await cb.answer("No access", show_alert=True)
    parts = cb.data.split(":")
    key, idx = (parts[1] if len(parts) > 1 else ""), (parts[2] if len(parts) > 2 else "0")
    if not sticker_key_ok(key):
        await state.clear()
        return await cb.answer("خانه نامعتبر", show_alert=True)
    data = await state.get_data()
    paths = data.get("pending") or []
    i = int(idx or 0)
    if i >= len(paths) or not paths[i] or not os.path.isfile(paths[i]):
        await state.clear()
        return await cb.answer("پیش‌نمایش کهنه شده؛ دوباره استیکر بفرستید.", show_alert=True)
    with open(paths[i], "rb") as f:
        blob = f.read()
    final = os.path.join(sticker_dir(), key + ".json")
    try:
        # write-then-rename again: the app must never fetch a half-written animation
        tmp = final + ".part"
        with open(tmp, "wb") as f:
            f.write(blob)
        os.replace(tmp, final)
    except OSError as e:
        return await cb.answer("ذخیره نشد: %s" % str(e)[:120], show_alert=True)
    for stale in (key + ".tgs", key + ".json.part"):
        try:
            os.remove(os.path.join(sticker_dir(), stale))
        except OSError:
            pass
    sl.drop_pending(paths)
    upsert_ui_sticker(key, (data.get("emoji") or key)[:32], "", "stickers/%s.json" % key)
    await state.clear()
    await cb.answer("ذخیره شد")
    await cb.message.answer(
        f"✅ استیکر «{key}» با نسخهٔ {i + 1} جایگزین شد و فایل قبلی پاک شد — {len(blob)} بایت Lottie.\n"
        "اپ تا همگام‌سازی بعدی (حداکثر پنج دقیقه) آن را نشان می‌دهد.",
        reply_markup=settings_menu("stickers"))


@router.message(StickerWait.slot, F.text)
async def stk_cancel(msg: Message, state: FSMContext):
    if not admin_only(msg.from_user.id): return
    data = await state.get_data()
    sl.drop_pending(data.get("pending") or [])
    await state.clear()
    kb, text = category_menu("stickers")
    await msg.answer("🧹 انصراف گرفتم؛ چیزی ذخیره نشد.", reply_markup=kb)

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







