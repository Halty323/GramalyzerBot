"""
Gramalyzer views reader: exact view counts for every channel, public or private.

The Bot API never reports views. Telegram's full API (MTProto) does, and a bot may use it with its own token: once
signed in, channels.getMessages returns each post with its views, forwards, comments and reactions. That works in
private channels too, as long as the bot is a member (it is an admin of every channel Gramalyzer manages).

Optionally, a person's own Telegram account can be added as a second reader (READER_USER_SESSION, made with
login.py). It reads channels the bot isn't in: any public channel by its username, and private channels the account
has joined. The bot is always asked first; the account only fills in what the bot can't read.

This small service does only that, for the backend (views/MtprotoViews.java), on the compose network:

    GET  /health  -> {"ready": true, "bot": "gramalyzer_bot", "user": "nikita"} or {"ready": false, "reason": "..."}
    POST /views {"chatId": -1001234567890, "username": "mychannel", "messageIds": [5, 6, 7]}
                  -> {"posts": {"5": {"views": 120, "forwards": 3, "replies": 1, "reactions": 9}}, "missing": [7],
                      "via": "bot"}
    POST /thumb {"chatId": -1001234567890, "username": "mychannel", "messageId": 5}
                  -> a small JPEG of the post's picture (a photo's ~320px size, a video's thumbnail), 404 without one

chatId (a Bot API channel id) or username is needed; with both, the bot reads by id and the account by username.
It needs TELEGRAM_API_ID and TELEGRAM_API_HASH, which anyone gets for free at https://my.telegram.org ->
"API development tools", plus TELEGRAM_BOT_TOKEN and/or READER_USER_SESSION. Without them it stays up and answers
/health with the reason, and the backend falls back to the public web preview (public channels only).
"""

import asyncio
import logging
import os
import re
import time

from aiohttp import web

log = logging.getLogger("views-reader")

# Telegram returns at most 100 messages per channels.getMessages call.
BATCH = 100
# A request may ask for this many ids at once; the backend asks for far fewer.
MAX_IDS = 2000
USERNAME = re.compile(r"^[A-Za-z][A-Za-z0-9_]{3,31}$")
# Post lists show pictures small; this width still looks sharp on a phone.
THUMB_WIDTH = 320


class NoAccess(Exception):
    """The reader can't see this channel (not a member, private, or unknown)."""


def channel_id(chat_id: int) -> int:
    """The MTProto channel id of a Bot API chat id (-1001234567890 -> 1234567890)."""
    if chat_id >= 0:
        raise ValueError("not a channel id")
    cid = -chat_id - 1_000_000_000_000
    if cid <= 0:
        raise ValueError("not a channel id")
    return cid


def counters(message) -> dict | None:
    """What one message tells about its reach, or None for a deleted (empty) message."""
    if message is None or type(message).__name__ == "MessageEmpty":
        return None
    views = getattr(message, "views", None)
    forwards = getattr(message, "forwards", None)
    replies = getattr(getattr(message, "replies", None), "replies", None)
    reactions = None
    results = getattr(getattr(message, "reactions", None), "results", None)
    if results is not None:
        reactions = sum(getattr(r, "count", 0) or 0 for r in results)
    return {"views": views, "forwards": forwards, "replies": replies, "reactions": reactions}


def pick_thumb(message):
    """The size of a post's picture to send: the smallest one at least THUMB_WIDTH wide, else the widest; None if none."""
    photo, doc = getattr(message, "photo", None), getattr(message, "document", None)
    sizes = list(getattr(photo, "sizes", None) or []) if photo is not None else list(getattr(doc, "thumbs", None) or []) if doc is not None else []
    sizes = [s for s in sizes if isinstance(getattr(s, "w", None), int)]  # leaves out the tiny inline previews
    if not sizes:
        return None
    wide = [s for s in sizes if s.w >= THUMB_WIDTH]
    return min(wide, key=lambda s: s.w) if wide else max(sizes, key=lambda s: s.w)


def no_access(e: Exception) -> bool:
    name = type(e).__name__
    return isinstance(e, (NoAccess, ValueError)) or any(w in name for w in ("Private", "Forbidden", "Invalid", "NotFound"))


class Client:
    """One signed-in MTProto client (the bot, or a person's account). One request to Telegram at a time."""

    def __init__(self, kind: str, api_id: str | None, api_hash: str | None, secret: str | None, session: str):
        self.kind, self.api_id, self.api_hash, self.secret, self.session = kind, api_id, api_hash, secret, session
        self.client = None
        self.name = None
        self.reason = None
        self.lock = asyncio.Lock()
        self.retry_at = 0.0
        self.dialogs_loaded = False

    def missing_settings(self) -> str | None:
        if not self.secret:
            return "TELEGRAM_BOT_TOKEN is not set" if self.kind == "bot" else "READER_USER_SESSION is not set"
        if not self.api_id or not self.api_hash:
            return "TELEGRAM_API_ID and TELEGRAM_API_HASH are not set (free at https://my.telegram.org)"
        if not str(self.api_id).strip().isdigit():
            return "TELEGRAM_API_ID must be a number"
        return None

    async def start(self) -> bool:
        """Signs in when needed; False (with a reason) when it can't. Failed sign-ins are retried after a pause."""
        if self.client is not None and self.client.is_connected():
            return True
        self.reason = self.missing_settings()
        if self.reason or time.monotonic() < self.retry_at:
            return False
        from telethon import TelegramClient  # imported here so tests run without a network
        from telethon.sessions import StringSession

        try:
            if self.kind == "bot":
                # The session file keeps the bot signed in across restarts; Telegram limits how often a bot signs in.
                client = TelegramClient(self.session, int(self.api_id), self.api_hash, flood_sleep_threshold=60,
                                        receive_updates=False)
                await client.start(bot_token=self.secret)
            else:
                client = TelegramClient(StringSession(self.secret), int(self.api_id), self.api_hash,
                                        flood_sleep_threshold=60, receive_updates=False)
                await client.connect()
                if not await client.is_user_authorized():
                    raise RuntimeError("the account session expired; make a new one with login.py")
            me = await client.get_me()
            self.client, self.name, self.reason = client, me.username or str(me.id), None
            log.info("%s signed in as @%s", self.kind, self.name)
            return True
        except Exception as e:  # noqa: BLE001 - every failure is reported the same way
            self.reason = f"{self.kind} sign-in failed: {type(e).__name__}: {e}"
            self.retry_at = time.monotonic() + 300
            log.warning("%s", self.reason)
            return False

    async def channel(self, chat_id: int | None, username: str | None):
        from telethon import types

        if self.kind == "bot":
            if chat_id is None:
                raise NoAccess("the bot reads channels by id")
            # access_hash 0: a bot may use it for a channel it is in (core.telegram.org/api/peers)
            return types.InputChannel(channel_id(chat_id), 0)
        if username:
            return await self.client.get_input_entity(username)
        if chat_id is None:
            raise NoAccess("no channel given")
        peer = types.PeerChannel(channel_id(chat_id))
        try:
            return await self.client.get_input_entity(peer)
        except ValueError:
            if self.dialogs_loaded:
                raise NoAccess("the account hasn't joined this channel")
            await self.client.get_dialogs()  # fills the cache with the access hashes of joined channels
            self.dialogs_loaded = True
            return await self.client.get_input_entity(peer)

    async def read(self, chat_id: int | None, username: str | None, ids: list[int]) -> tuple[dict, list[int]]:
        from telethon import functions, types

        found: dict[str, dict] = {}
        missing: list[int] = []
        async with self.lock:
            channel = await self.channel(chat_id, username)
            for i in range(0, len(ids), BATCH):
                part = ids[i:i + BATCH]
                res = await self.client(functions.channels.GetMessagesRequest(
                    channel=channel, id=[types.InputMessageID(m) for m in part]))
                by_id = {m.id: m for m in getattr(res, "messages", [])}
                for m in part:
                    c = counters(by_id.get(m))
                    if c is None:
                        missing.append(m)
                    else:
                        found[str(m)] = c
        return found, missing

    async def thumb(self, chat_id: int | None, username: str | None, message_id: int) -> bytes | None:
        from telethon import functions, types

        async with self.lock:
            channel = await self.channel(chat_id, username)
            res = await self.client(functions.channels.GetMessagesRequest(channel=channel, id=[types.InputMessageID(message_id)]))
            message = next((m for m in getattr(res, "messages", []) if getattr(m, "id", None) == message_id), None)
            size = None if message is None else pick_thumb(message)
            if size is None:
                return None
            return await self.client.download_media(message, file=bytes, thumb=size) or None


class Reader:
    """The bot first, then the person's account (if any) for what the bot can't read."""

    def __init__(self, bot: Client, user: Client | None = None):
        self.bot, self.user = bot, user

    def clients(self) -> list[Client]:
        return [c for c in (self.bot, self.user) if c is not None and not c.missing_settings()]

    def missing_settings(self) -> str | None:
        return None if self.clients() else self.bot.missing_settings()

    async def health(self) -> dict:
        ready = {c.kind: await c.start() for c in self.clients()}
        reasons = [c.reason for c in (self.bot, self.user) if c is not None and c.reason]
        return {"ready": any(ready.values()), "bot": self.bot.name if ready.get("bot") else None,
                "user": self.user.name if self.user and ready.get("user") else None,
                "reason": None if any(ready.values()) else (reasons[0] if reasons else self.bot.missing_settings())}

    async def read(self, chat_id: int | None, username: str | None, ids: list[int]) -> tuple[dict, list[int], str]:
        """Raises NoAccess when no reader can see the channel, RuntimeError when none is signed in."""
        errors = []
        started = False
        for c in self.clients():
            if not await c.start():
                continue
            started = True
            try:
                found, missing = await c.read(chat_id, username, ids)
                return found, missing, c.kind
            except Exception as e:  # noqa: BLE001
                if not no_access(e):
                    raise
                errors.append(f"{c.kind}: {type(e).__name__}")
        if not started:
            raise RuntimeError(self.bot.reason or (self.user.reason if self.user else None) or "not signed in")
        raise NoAccess(", ".join(errors) or "no access")

    async def thumb(self, chat_id: int | None, username: str | None, message_id: int) -> bytes | None:
        """The first reader that can see the channel answers; raises like read()."""
        errors = []
        started = False
        for c in self.clients():
            if not await c.start():
                continue
            started = True
            try:
                return await c.thumb(chat_id, username, message_id)
            except Exception as e:  # noqa: BLE001
                if not no_access(e):
                    raise
                errors.append(f"{c.kind}: {type(e).__name__}")
        if not started:
            raise RuntimeError(self.bot.reason or (self.user.reason if self.user else None) or "not signed in")
        raise NoAccess(", ".join(errors) or "no access")


def parse_request(body) -> tuple[int | None, str | None, list[int]]:
    if not isinstance(body, dict):
        raise ValueError("expected a JSON object")
    chat_id, username, ids = body.get("chatId"), body.get("username"), body.get("messageIds")
    if chat_id is not None:
        if not isinstance(chat_id, int) or isinstance(chat_id, bool):
            raise ValueError("chatId must be a number")
        channel_id(chat_id)
    if username is not None:
        if not isinstance(username, str) or not USERNAME.match(username.lstrip("@")):
            raise ValueError("username is not a channel username")
        username = username.lstrip("@")
    if chat_id is None and username is None:
        raise ValueError("chatId or username is needed")
    if not isinstance(ids, list) or not all(isinstance(i, int) and not isinstance(i, bool) and i > 0 for i in ids):
        raise ValueError("messageIds must be a list of positive numbers")
    if len(ids) > MAX_IDS:
        raise ValueError(f"at most {MAX_IDS} ids at once")
    return chat_id, username, sorted(set(ids))


def app(reader: Reader, secret: str | None = None) -> web.Application:
    def allowed(request: web.Request) -> bool:
        return not secret or request.headers.get("X-Reader-Secret") == secret

    async def health(request: web.Request):
        if not allowed(request):
            return web.json_response({"error": "forbidden"}, status=403)
        return web.json_response(await reader.health())

    async def views(request: web.Request):
        if not allowed(request):
            return web.json_response({"error": "forbidden"}, status=403)
        try:
            chat_id, username, ids = parse_request(await request.json())
        except Exception as e:  # noqa: BLE001 - bad JSON or bad fields
            return web.json_response({"error": str(e)}, status=400)
        try:
            found, missing, via = await reader.read(chat_id, username, ids)
        except NoAccess as e:
            return web.json_response({"error": "no_access", "reason": str(e)}, status=403)
        except RuntimeError as e:
            return web.json_response({"error": "not_ready", "reason": str(e)}, status=503)
        except Exception as e:  # noqa: BLE001 - flood waits over a minute, network trouble
            log.info("Reading %s failed: %s: %s", chat_id or username, type(e).__name__, e)
            return web.json_response({"error": type(e).__name__, "reason": str(e)}, status=502)
        return web.json_response({"posts": found, "missing": missing, "via": via})

    async def thumb(request: web.Request):
        if not allowed(request):
            return web.json_response({"error": "forbidden"}, status=403)
        try:
            body = await request.json()
            message_id = body.get("messageId") if isinstance(body, dict) else None
            chat_id, username, _ = parse_request({**body, "messageIds": [message_id]})
        except Exception as e:  # noqa: BLE001 - bad JSON or bad fields
            return web.json_response({"error": str(e)}, status=400)
        try:
            data = await reader.thumb(chat_id, username, message_id)
        except NoAccess as e:
            return web.json_response({"error": "no_access", "reason": str(e)}, status=403)
        except RuntimeError as e:
            return web.json_response({"error": "not_ready", "reason": str(e)}, status=503)
        except Exception as e:  # noqa: BLE001
            log.info("Picture of %s/%s failed: %s: %s", chat_id or username, message_id, type(e).__name__, e)
            return web.json_response({"error": type(e).__name__, "reason": str(e)}, status=502)
        if not data:
            return web.json_response({"error": "no_picture"}, status=404)
        return web.Response(body=data, content_type="image/jpeg", headers={"Cache-Control": "private, max-age=86400"})

    a = web.Application(client_max_size=256 * 1024)
    a.router.add_get("/health", health)
    a.router.add_post("/views", views)
    a.router.add_post("/thumb", thumb)
    return a


def from_env() -> Reader:
    api_id, api_hash = os.getenv("TELEGRAM_API_ID"), os.getenv("TELEGRAM_API_HASH")
    bot = Client("bot", api_id, api_hash, os.getenv("TELEGRAM_BOT_TOKEN"), os.getenv("READER_SESSION", "/data/bot"))
    user_session = os.getenv("READER_USER_SESSION")
    user = Client("user", api_id, api_hash, user_session, "") if user_session else None
    return Reader(bot, user)


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    reader = from_env()
    if reader.missing_settings():
        log.warning("Not reading views: %s. The backend uses public web previews instead.", reader.missing_settings())
    web.run_app(app(reader, os.getenv("READER_SECRET") or None), host=os.getenv("READER_HOST", "0.0.0.0"),
                port=int(os.getenv("READER_PORT", "8081")), print=None)


if __name__ == "__main__":
    main()
