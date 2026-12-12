"""
Signs your own Telegram account in once and prints a session string for READER_USER_SESSION (optional; see reader.py).

    docker compose run --rm views python login.py

Telegram sends a login code to your Telegram app; enter it (and your 2-step password if you have one). Put the printed
string in .env as READER_USER_SESSION and restart: docker compose up -d views. Treat it like a password: it opens your
account. Remove it from .env and end the session in Telegram (Settings -> Devices) to sign out.

The account is only used to read view counts of channels the bot isn't in, a few requests an hour.
"""

import asyncio
import os
import sys


async def main():
    from telethon import TelegramClient
    from telethon.sessions import StringSession

    api_id, api_hash = os.getenv("TELEGRAM_API_ID"), os.getenv("TELEGRAM_API_HASH")
    if not api_id or not api_hash:
        sys.exit("Set TELEGRAM_API_ID and TELEGRAM_API_HASH first (free at https://my.telegram.org).")
    async with TelegramClient(StringSession(), int(api_id), api_hash) as client:
        await client.start()  # asks for the phone number, the code and the 2-step password
        me = await client.get_me()
        print(f"\nSigned in as @{me.username or me.id}. Add this line to .env:\n")
        print(f"READER_USER_SESSION={client.session.save()}\n")


if __name__ == "__main__":
    asyncio.run(main())
