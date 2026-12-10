import json
from typing import Any, Optional

from aiogram.fsm.storage.base import BaseStorage

try:  # aiogram >=3.15
    from aiogram.fsm.storage.base import StorageKey
except ImportError:  # aiogram <=3.14 called it StateKey
    from aiogram.fsm.storage.base import StateKey as StorageKey

from db import db, now_iso


def _key_parts(key) -> tuple:
    return (
        int(getattr(key, "bot_id", 0) or 0),
        int(getattr(key, "chat_id", 0) or 0),
        int(getattr(key, "user_id", 0) or 0),
        int(getattr(key, "thread_id", 0) or 0),
        str(getattr(key, "business_connection_id", "") or ""),
        str(getattr(key, "destiny", "default") or "default"),
    )


class SqliteStorage(BaseStorage):
    """Wizards survive a restart: state lives in vpn.db next to the users table."""

    async def set_state(self, key: StorageKey, state: Any = None) -> None:
        value = getattr(state, "state", state)
        if value is not None and not isinstance(value, str):
            value = str(value)
        with db() as con:
            con.execute(
                """INSERT INTO fsm_state(bot_id,chat_id,user_id,thread_id,connection_id,destiny,state,updated_at)
                   VALUES(?,?,?,?,?,?,?,?)
                   ON CONFLICT(bot_id,chat_id,user_id,thread_id,connection_id,destiny)
                   DO UPDATE SET state=excluded.state, updated_at=excluded.updated_at""",
                (*_key_parts(key), value, now_iso()),
            )
            con.commit()

    async def get_state(self, key: StorageKey) -> Optional[str]:
        with db() as con:
            row = con.execute(
                "SELECT state FROM fsm_state WHERE bot_id=? AND chat_id=? AND user_id=?"
                " AND thread_id=? AND connection_id=? AND destiny=?", _key_parts(key)
            ).fetchone()
        return row["state"] if row else None

    async def set_data(self, key: StorageKey, data: dict) -> None:
        with db() as con:
            con.execute(
                """INSERT INTO fsm_data(bot_id,chat_id,user_id,thread_id,connection_id,destiny,data,updated_at)
                   VALUES(?,?,?,?,?,?,?,?)
                   ON CONFLICT(bot_id,chat_id,user_id,thread_id,connection_id,destiny)
                   DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at""",
                (*_key_parts(key), json.dumps(data or {}, default=str, ensure_ascii=False), now_iso()),
            )
            con.commit()

    async def get_data(self, key: StorageKey) -> dict:
        with db() as con:
            row = con.execute(
                "SELECT data FROM fsm_data WHERE bot_id=? AND chat_id=? AND user_id=?"
                " AND thread_id=? AND connection_id=? AND destiny=?", _key_parts(key)
            ).fetchone()
        if not row:
            return {}
        try:
            loaded = json.loads(row["data"] or "{}")
        except (TypeError, ValueError):
            return {}
        return loaded if isinstance(loaded, dict) else {}

    async def update_data(self, key: StorageKey, data: dict) -> dict:
        current = await self.get_data(key)
        current.update(data or {})
        await self.set_data(key, current)
        return current

    async def close(self) -> None:
        pass
