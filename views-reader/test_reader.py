"""Tests for the views reader without Telegram: cd views-reader && python -m pytest (needs pytest-aiohttp)."""

import types

import pytest

import reader as r

CHAT = -1001234567890


def msg(**kw):
    return types.SimpleNamespace(**kw)


def test_channel_id():
    assert r.channel_id(CHAT) == 1234567890
    for bad in (5, -5, -1000000000000):
        with pytest.raises(ValueError):
            r.channel_id(bad)


def test_counters():
    m = msg(views=120, forwards=3, replies=msg(replies=4),
            reactions=msg(results=[msg(count=5), msg(count=2)]))
    assert r.counters(m) == {"views": 120, "forwards": 3, "replies": 4, "reactions": 7}
    assert r.counters(msg(views=None)) == {"views": None, "forwards": None, "replies": None, "reactions": None}
    assert r.counters(None) is None
    assert r.counters(type("MessageEmpty", (), {})()) is None


def test_parse_request():
    assert r.parse_request({"chatId": CHAT, "messageIds": [3, 1, 3]}) == (CHAT, None, [1, 3])
    assert r.parse_request({"username": "@my_channel", "messageIds": [1]}) == (None, "my_channel", [1])
    for bad in ({}, {"chatId": 5, "messageIds": [1]}, {"chatId": CHAT, "messageIds": [0]},
                {"chatId": True, "messageIds": [1]}, {"chatId": CHAT, "messageIds": "1"}, [],
                {"messageIds": [1]}, {"username": "a b", "messageIds": [1]}):
        with pytest.raises(ValueError):
            r.parse_request(bad)


class FakeClient(r.Client):
    """Reads every id but 7, or fails with the given error."""

    def __init__(self, kind, ready=True, error=None, secret="s"):
        super().__init__(kind, "1", "h", secret, "/tmp/x")
        self.ready, self.error, self.calls = ready, error, 0
        self.name = kind + "_name"

    async def start(self):
        if not self.ready:
            self.reason = f"{self.kind} sign-in failed"
        return self.ready

    async def read(self, chat_id, username, ids):
        self.calls += 1
        if self.error:
            raise self.error
        return {str(i): {"views": i * 10, "forwards": 0, "replies": None, "reactions": 1} for i in ids if i != 7}, [7]

    async def thumb(self, chat_id, username, message_id):
        self.calls += 1
        if self.error:
            raise self.error
        return None if message_id == 7 else b"\xff\xd8jpeg" + bytes([message_id])


class ChannelPrivateError(Exception):
    pass


class FloodWaitError(Exception):
    pass


async def test_views(aiohttp_client):
    client = await aiohttp_client(r.app(r.Reader(FakeClient("bot"))))
    res = await client.post("/views", json={"chatId": CHAT, "messageIds": [5, 7]})
    assert res.status == 200
    assert await res.json() == {"posts": {"5": {"views": 50, "forwards": 0, "replies": None, "reactions": 1}},
                                "missing": [7], "via": "bot"}
    assert (await client.post("/views", json={"chatId": 1})).status == 400


async def test_not_ready(aiohttp_client):
    client = await aiohttp_client(r.app(r.Reader(FakeClient("bot", ready=False))))
    health = await (await client.get("/health")).json()
    assert health["ready"] is False and "sign-in" in health["reason"]
    assert (await client.post("/views", json={"chatId": CHAT, "messageIds": [5]})).status == 503


async def test_no_settings(aiohttp_client):
    client = await aiohttp_client(r.app(r.Reader(r.Client("bot", None, None, "t", "x"))))
    health = await (await client.get("/health")).json()
    assert health == {"ready": False, "bot": None, "user": None,
                      "reason": "TELEGRAM_API_ID and TELEGRAM_API_HASH are not set (free at https://my.telegram.org)"}


async def test_account_fills_in_for_the_bot(aiohttp_client):
    bot, user = FakeClient("bot", error=ChannelPrivateError("no")), FakeClient("user")
    client = await aiohttp_client(r.app(r.Reader(bot, user)))
    res = await client.post("/views", json={"chatId": CHAT, "username": "rival", "messageIds": [5]})
    assert res.status == 200 and (await res.json())["via"] == "user"
    assert bot.calls == 1 and user.calls == 1


async def test_nobody_has_access(aiohttp_client):
    client = await aiohttp_client(r.app(r.Reader(FakeClient("bot", error=ChannelPrivateError("no")))))
    res = await client.post("/views", json={"chatId": CHAT, "messageIds": [5]})
    assert res.status == 403 and (await res.json())["error"] == "no_access"


async def test_telegram_trouble(aiohttp_client):
    bot, user = FakeClient("bot", error=FloodWaitError("wait 300")), FakeClient("user")
    client = await aiohttp_client(r.app(r.Reader(bot, user)))
    res = await client.post("/views", json={"chatId": CHAT, "messageIds": [5]})
    assert res.status == 502 and user.calls == 0


async def test_secret(aiohttp_client):
    client = await aiohttp_client(r.app(r.Reader(FakeClient("bot")), secret="s3"))
    assert (await client.get("/health")).status == 403
    assert (await client.get("/health", headers={"X-Reader-Secret": "s3"})).status == 200


def test_missing_settings():
    assert "BOT_TOKEN" in r.Client("bot", "1", "h", None, "x").missing_settings()
    assert "USER_SESSION" in r.Client("user", "1", "h", None, "x").missing_settings()
    assert "API_ID" in r.Client("bot", None, "h", "t", "x").missing_settings()
    assert "number" in r.Client("bot", "abc", "h", "t", "x").missing_settings()
    assert r.Client("bot", "123", "h", "t", "x").missing_settings() is None


def test_pick_thumb():
    sizes = [msg(type="i"), msg(type="s", w=90), msg(type="m", w=320), msg(type="x", w=800), msg(type="y", w=1280)]
    assert r.pick_thumb(msg(photo=msg(sizes=sizes), document=None)).type == "m"
    assert r.pick_thumb(msg(photo=msg(sizes=sizes[:2]), document=None)).type == "s", "too small ones: the widest"
    video = msg(photo=None, document=msg(thumbs=[msg(type="i"), msg(type="m", w=320, h=180)]))
    assert r.pick_thumb(video).type == "m"
    assert r.pick_thumb(msg(photo=None, document=msg(thumbs=None))) is None
    assert r.pick_thumb(msg(photo=None, document=None)) is None


async def test_thumb(aiohttp_client):
    bot, user = FakeClient("bot", error=ChannelPrivateError("no")), FakeClient("user")
    client = await aiohttp_client(r.app(r.Reader(bot, user)))
    res = await client.post("/thumb", json={"chatId": CHAT, "username": "rival", "messageId": 5})
    assert res.status == 200 and res.content_type == "image/jpeg" and (await res.read()).startswith(b"\xff\xd8")
    assert (await client.post("/thumb", json={"chatId": CHAT, "messageId": 7})).status == 404
    assert (await client.post("/thumb", json={"chatId": CHAT, "messageId": 0})).status == 400
    assert (await client.post("/thumb", json={"messageId": 5})).status == 400
