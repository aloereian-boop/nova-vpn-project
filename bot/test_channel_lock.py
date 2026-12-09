import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
import xml.etree.ElementTree as ET

from aiohttp.test_utils import TestClient, TestServer

import api
import db


class ChannelLockTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.db_patch = patch.object(db, "DB_PATH", str(Path(self.temp.name) / "vpn.db"))
        self.db_patch.start()
        db.init_db()
        db.set_setting("force_join_channel", "@aynde")
        db.set_setting("bot_username", "test_bot")
        db.bind_device_tg("test-device", 1234)
        self.bot_patch = patch.object(api, "_BOT", None)
        self.bot_patch.start()
        self.client = TestClient(TestServer(api.create_api_app()))
        await self.client.start_server()

    async def asyncTearDown(self):
        await self.client.close()
        self.bot_patch.stop()
        self.db_patch.stop()
        self.temp.cleanup()

    def set_membership(self, status="member", error=None, bot_status="administrator"):
        async def get_chat_member(channel, tg_id):
            self.assertEqual(channel, "@aynde")
            if tg_id == 99:
                return SimpleNamespace(status=bot_status)
            if error:
                raise error
            return SimpleNamespace(status=status)
        bot = SimpleNamespace(id=99, get_chat_member=AsyncMock(side_effect=get_chat_member))
        api.set_bot(bot)
        return bot

    async def status(self, device="test-device"):
        response = await self.client.get("/api/v1/channel/status", headers={"X-Device-Id": device})
        self.assertEqual(response.status, 200)
        body = await response.json()
        self.assertTrue(body["ok"])
        return body["data"]

    async def test_confirmed_members_only(self):
        for state in ("member", "administrator", "creator", "left", "kicked", "restricted", "unknown"):
            with self.subTest(state=state):
                bot = self.set_membership(state)
                result = await self.status()
                self.assertEqual(result["joined"], state in api.JOIN_OK)
                self.assertTrue(result["bound"])
                self.assertEqual(result["reason"], state)
                self.assertEqual(result["channel"], "aynde")
                self.assertEqual(result["bot_username"], "test_bot")
                self.assertEqual(bot.get_chat_member.await_count, 2)

    async def test_bot_offline_stays_locked(self):
        result = await self.status()
        self.assertFalse(result["joined"])
        self.assertEqual(result["reason"], "bot_offline")

    async def test_non_admin_bot_cannot_confirm(self):
        for state in ("member", "left", "kicked"):
            with self.subTest(state=state):
                bot = self.set_membership(bot_status=state)
                result = await self.status()
                self.assertFalse(result["joined"])
                self.assertEqual(result["reason"], "bot_not_admin")
                self.assertEqual(bot.get_chat_member.await_count, 1)

    async def test_telegram_errors_never_confirm(self):
        for message in ("member list is inaccessible", "Forbidden", "chat_not_found", "user_not_participant", "timeout", "rate limited"):
            with self.subTest(message=message):
                self.set_membership(error=RuntimeError(message))
                for _ in range(4):
                    self.assertFalse((await self.status())["joined"])

    async def test_admin_check_error_stays_locked(self):
        api.set_bot(SimpleNamespace(id=99, get_chat_member=AsyncMock(side_effect=TimeoutError())))
        result = await self.status()
        self.assertFalse(result["joined"])
        self.assertEqual(result["reason"], "check_error")

    async def test_missing_channel_stays_locked(self):
        for channel in ("", "-", "@"):
            with self.subTest(channel=channel):
                db.set_setting("force_join_channel", channel)
                result = await self.status()
                self.assertTrue(result["verify"])
                self.assertFalse(result["joined"])
                self.assertEqual(result["reason"], "channel_not_configured")

    async def test_unbound_and_unknown_devices_stay_locked(self):
        db.upsert_user("unbound-device")
        bot = self.set_membership()
        for device in ("unknown-device", "unbound-device"):
            result = await self.status(device)
            self.assertFalse(result["bound"])
            self.assertFalse(result["joined"])
        bot.get_chat_member.assert_not_awaited()

    async def test_only_explicit_admin_disable_bypasses_policy(self):
        for value in ("", "invalid", "false", "1"):
            with self.subTest(value=value):
                db.set_setting("verify_join", value)
                result = await self.status()
                self.assertTrue(result["verify"])
                self.assertFalse(result["joined"])
        db.set_setting("verify_join", "0")
        result = await self.status()
        self.assertFalse(result["verify"])
        self.assertFalse(result["joined"])
        self.assertEqual(result["reason"], "disabled")

    async def test_missing_device_is_rejected(self):
        response = await self.client.get("/api/v1/channel/status")
        self.assertEqual(response.status, 401)
        self.assertFalse((await response.json())["ok"])

    async def test_membership_is_rechecked_after_leaving(self):
        self.set_membership("member")
        self.assertTrue((await self.status())["joined"])
        self.set_membership("left")
        self.assertFalse((await self.status())["joined"])
        self.set_membership(error=TimeoutError())
        self.assertFalse((await self.status())["joined"])


class LayoutTests(unittest.TestCase):
    def test_navigation_bars_are_removed(self):
        layout = Path(__file__).resolve().parents[1] / "android-app/app/src/main/res/layout/activity_main.xml"
        root = ET.parse(layout).getroot()
        attr = "{http://schemas.android.com/apk/res/android}id"
        ids = {node.get(attr) for node in root.iter()}
        self.assertNotIn("@+id/topNavScroll", ids)
        self.assertNotIn("@+id/bottomNavScroll", ids)

    def test_server_inside_card_and_ad_above_it(self):
        layout = Path(__file__).resolve().parents[1] / "android-app/app/src/main/res/layout/activity_main.xml"
        root = ET.parse(layout).getroot()
        attr = "{http://schemas.android.com/apk/res/android}id"
        parents = {child: node for node in root.iter() for child in list(node)}
        elements = {node.get(attr): node for node in root.iter() if node.get(attr)}
        card = elements["@+id/cardConnect"]
        self.assertIn(elements["@+id/speedRow"], list(card))
        self.assertIn(elements["@+id/cardServer"], list(card))
        ad = elements["@+id/adTopContainer"]
        self.assertNotIn(ad, list(card.iter()))
        self.assertEqual(parents[ad], parents[card])
        self.assertLess(list(parents[ad]).index(ad), list(parents[ad]).index(card))

    def test_bind_link_stays_with_telegram_app(self):
        source = (Path(__file__).resolve().parents[1] /
                  "android-app/app/src/main/java/com/mitarsom/vpn/data/Links.kt").read_text(encoding="utf-8")
        self.assertIn("tg://resolve?domain=", source)
        self.assertIn("start=", source)
        self.assertIn("tg://join?invite=", source)


if __name__ == "__main__":
    unittest.main()
