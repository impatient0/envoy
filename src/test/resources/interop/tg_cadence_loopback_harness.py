"""Self-contained Python loopback harness booting real tg-cadence ASGI, Humanizer, and WebhookDispatcher."""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import json
import logging
import random
import socket
import time
from datetime import datetime, timezone
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import httpx
import uvicorn
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route
from starlette.types import Receive, Scope, Send
from telethon.tl import types
from telethon.tl.functions.account import UpdateStatusRequest
from telethon.tl.functions.messages import SendReactionRequest, SetTypingRequest

from tg_cadence.auth import mint_token
from tg_cadence.config import Settings
from tg_cadence.db import SqliteStore
from tg_cadence.humanizer import Humanizer
from tg_cadence.mcp_server import create_asgi_app
from tg_cadence.models import MessageRecord
from tg_cadence.tg_client import TelegramAdapter
from tg_cadence.webhook import WebhookDispatcher


class _FastMonotonicClock:
    """Fast monotonic clock advancing motor delays virtually while keeping long viewport holds real."""

    def __init__(self) -> None:
        self._offset = 0.0

    def monotonic(self) -> float:
        return time.monotonic() + self._offset

    async def sleep(self, seconds: float) -> None:
        # Motor pauses are <= 20s; >= 30s holds stay real-time so Java can observe daemon_in_chat and call leave_chat.
        if seconds >= 30.0:
            await asyncio.sleep(seconds)
            return
        if seconds > 0.0:
            self._offset += seconds
        await asyncio.sleep(0.002)


class _StubTelethonClient:
    """In-memory Telethon stub satisfying TelegramAdapter and Humanizer without Telegram network."""

    def __init__(self, owner_user_id: int, entities: dict[int, types.User]) -> None:
        self.me = types.User(
            id=owner_user_id,
            first_name="Owner",
            is_self=True,
        )
        self.entities = dict(entities)
        self.handlers: list[tuple[Any, Any]] = []
        self.next_msg_id = 1000
        self.send_message_calls: list[dict[str, Any]] = []
        self.reaction_calls: list[dict[str, Any]] = []
        self.read_ack_calls: list[tuple[Any, Any]] = []

    async def connect(self) -> None:
        return None

    async def disconnect(self) -> None:
        return None

    async def is_user_authorized(self) -> bool:
        return True

    async def get_me(self) -> types.User:
        return self.me

    async def add_event_handler(self, cb: Any, builder: Any) -> None:
        self.handlers.append((cb, builder))

    async def remove_event_handler(self, cb: Any, builder: Any) -> None:
        self.handlers = [(c, b) for c, b in self.handlers if c is not cb or b is not builder]

    async def get_entity(self, target: Any) -> Any:
        if not isinstance(target, int) and hasattr(target, "id"):
            return target
        if target in self.entities:
            return self.entities[target]
        raise ValueError(f"Unknown entity {target}")

    async def get_dialogs(self, limit: int = 50) -> list[Any]:
        del limit
        return []

    async def get_messages(
        self,
        entity: Any,
        limit: int = 30,
        *,
        offset_id: int = 0,
        add_offset: int = 0,
        ids: int | None = None,
    ) -> Any:
        del entity, limit, offset_id, add_offset
        if ids is not None:
            return None
        return []

    async def send_read_acknowledge(self, *args: Any, **kwargs: Any) -> None:
        self.read_ack_calls.append((args, kwargs))

    async def send_message(
        self,
        chat_id: int,
        text: str,
        *,
        reply_to: int | None = None,
    ) -> types.Message:
        self.next_msg_id += 1
        msg_id = self.next_msg_id
        self.send_message_calls.append(
            {"chat_id": chat_id, "text": text, "reply_to": reply_to, "msg_id": msg_id}
        )
        return types.Message(
            id=msg_id,
            peer_id=types.PeerUser(chat_id),
            date=datetime.fromtimestamp(int(time.time()), tz=timezone.utc),
            message=text,
            out=True,
        )

    async def __call__(self, request: Any) -> Any:
        if isinstance(request, (UpdateStatusRequest, SetTypingRequest)):
            return True
        if isinstance(request, SendReactionRequest):
            self.reaction_calls.append(
                {
                    "peer": request.peer,
                    "msg_id": request.msg_id,
                    "reaction": list(request.reaction or []),
                }
            )
            return True
        raise AssertionError(f"Unexpected TL request: {request!r}")


async def _seed_initial_data(store: SqliteStore, now_ts: int) -> None:
    # ADR 0006 §2: Cadence Protocol v1.2 connectors store strictly Telegram chat metadata (zero tags/policy fields).
    await store.upsert_contact(
        101,
        display_name="Alice",
        username="alice",
        read_inbox_max_id=10,
        now=now_ts,
    )
    await store.upsert_contact(
        202,
        display_name="Bob",
        username="bob",
        read_inbox_max_id=0,
        now=now_ts,
    )
    await store.upsert_contact(
        303,
        display_name="Charlie",
        username="charlie",
        read_inbox_max_id=0,
        now=now_ts,
    )
    await store.upsert_contact(
        505,
        display_name="ObserveOlive",
        username="olive",
        read_inbox_max_id=0,
        now=now_ts,
    )
    await store.upsert_contact(
        606,
        display_name="PausedPete",
        username="pete",
        read_inbox_max_id=0,
        now=now_ts,
    )
    await store.upsert_messages(
        [
            # Earlier authentic human turns on chat 101 so get_style_profile returns stratified samples.
            MessageRecord(
                chat_id=101,
                msg_id=1,
                sender_id=101,
                is_outgoing=False,
                origin="peer",
                text="morning! did you sleep well?",
                timestamp=now_ts - 5000,
                ingested_at=now_ts - 5000,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=2,
                sender_id=999000,
                is_outgoing=True,
                origin="human",
                text="yeah solid 7 hours",
                timestamp=now_ts - 4950,
                ingested_at=now_ts - 4950,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=3,
                sender_id=101,
                is_outgoing=False,
                origin="peer",
                text="nice, ready for the demo?",
                timestamp=now_ts - 1200,
                ingested_at=now_ts - 1200,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=4,
                sender_id=999000,
                is_outgoing=True,
                origin="human",
                text="almost",
                timestamp=now_ts - 1150,
                ingested_at=now_ts - 1150,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=5,
                sender_id=999000,
                is_outgoing=True,
                origin="human",
                text="just wrapping up the tests",
                timestamp=now_ts - 1140,
                ingested_at=now_ts - 1140,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=6,
                sender_id=101,
                is_outgoing=False,
                origin="peer",
                text="ping me when you head out",
                timestamp=now_ts - 600,
                ingested_at=now_ts - 600,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=7,
                sender_id=999000,
                is_outgoing=True,
                origin="human",
                text="will do, grabbing my jacket and heading down in five minutes",
                timestamp=now_ts - 550,
                ingested_at=now_ts - 550,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=10,
                sender_id=101,
                is_outgoing=False,
                origin="peer",
                text="hey, want coffee tomorrow?",
                timestamp=now_ts - 120,
                ingested_at=now_ts - 120,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=11,
                sender_id=999000,
                is_outgoing=True,
                origin="human",
                text="sure, around 2pm",
                timestamp=now_ts - 90,
                ingested_at=now_ts - 90,
            ),
            MessageRecord(
                chat_id=101,
                msg_id=12,
                sender_id=101,
                is_outgoing=False,
                origin="peer",
                text="awesome, see you at the cafe",
                timestamp=now_ts - 60,
                ingested_at=now_ts - 60,
            ),
            MessageRecord(
                chat_id=202,
                msg_id=20,
                sender_id=202,
                is_outgoing=False,
                origin="peer",
                text="please send the invoice",
                timestamp=now_ts - 30,
                ingested_at=now_ts - 30,
            ),
            MessageRecord(
                chat_id=303,
                msg_id=30,
                sender_id=303,
                is_outgoing=False,
                origin="peer",
                text="yo",
                timestamp=now_ts - 30,
                ingested_at=now_ts - 30,
            ),
            MessageRecord(
                chat_id=505,
                msg_id=50,
                sender_id=505,
                is_outgoing=False,
                origin="peer",
                text="observe seed",
                timestamp=now_ts - 30,
                ingested_at=now_ts - 30,
            ),
            MessageRecord(
                chat_id=606,
                msg_id=60,
                sender_id=606,
                is_outgoing=False,
                origin="peer",
                text="paused seed",
                timestamp=now_ts - 30,
                ingested_at=now_ts - 30,
            ),
        ]
    )
    # Seed historical last_human_message_at well outside takeover cooldown so step 3 writes remain allowed.
    await store.record_human_activity(101, now_ts - 5000, is_human_message=True, now=now_ts)


def _bind_ephemeral_loopback_socket() -> tuple[socket.socket, int]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind(("127.0.0.1", 0))
    sock.listen(128)
    sock.setblocking(False)
    port = int(sock.getsockname()[1])
    return sock, port


def _unused_local_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return int(probe.getsockname()[1])


async def _run_harness(args: argparse.Namespace) -> None:
    sock, port = _bind_ephemeral_loopback_socket()
    unused_webhook_port = _unused_local_port()
    db_path = Path(args.db_path)
    settings = Settings(
        _env_file=None,
        tg_api_id=123456,
        tg_api_hash="h" * 32,
        owner_user_id=args.owner_user_id,
        session_path=db_path.parent / "telegram.session",
        db_path=db_path,
        denylisted_chat_ids=[404],
        mcp_host="127.0.0.1",
        mcp_port=port,
        mcp_secret=args.mcp_secret,
        webhook_url=f"http://127.0.0.1:{unused_webhook_port}/webhooks/tg-cadence",
        webhook_secret=args.webhook_secret,
    )

    alice_entity = types.User(
        id=101,
        first_name="Alice",
        username="alice",
        status=types.UserStatusOnline(expires=datetime.fromtimestamp(int(time.time()) + 300, tz=timezone.utc)),
    )
    bob_entity = types.User(
        id=202,
        first_name="Bob",
        username="bob",
        status=types.UserStatusOnline(expires=datetime.fromtimestamp(int(time.time()) + 300, tz=timezone.utc)),
    )
    charlie_entity = types.User(
        id=303,
        first_name="Charlie",
        username="charlie",
        status=types.UserStatusOnline(expires=datetime.fromtimestamp(int(time.time()) + 300, tz=timezone.utc)),
    )
    olive_entity = types.User(
        id=505,
        first_name="ObserveOlive",
        username="olive",
        status=types.UserStatusOnline(expires=datetime.fromtimestamp(int(time.time()) + 300, tz=timezone.utc)),
    )
    pete_entity = types.User(
        id=606,
        first_name="PausedPete",
        username="pete",
        status=types.UserStatusOnline(expires=datetime.fromtimestamp(int(time.time()) + 300, tz=timezone.utc)),
    )
    fake_client = _StubTelethonClient(
        args.owner_user_id,
        {
            101: alice_entity,
            202: bob_entity,
            303: charlie_entity,
            505: olive_entity,
            606: pete_entity,
        },
    )
    fast_clock = _FastMonotonicClock()
    next_event_msg_id = 300

    async with SqliteStore.from_settings(settings) as store:
        await _seed_initial_data(store, int(time.time()))
        async with TelegramAdapter(settings, store, client=fake_client) as adapter:
            async with Humanizer(
                settings,
                store,
                adapter,
                sleep_fn=fast_clock.sleep,
                monotonic_fn=fast_clock.monotonic,
                wall_time_fn=time.time,
                rng=random.Random(0),
            ) as humanizer:
                async with httpx.AsyncClient(timeout=10.0, trust_env=False) as webhook_http_client, WebhookDispatcher(
                    settings,
                    store,
                    adapter,
                    humanizer=humanizer,
                    host="127.0.0.1",
                    port=port,
                    http_client=webhook_http_client,
                ) as webhook:
                    mcp_app = create_asgi_app(
                        settings,
                        store,
                        adapter=adapter,
                        humanizer=humanizer,
                        host="127.0.0.1",
                        port=port,
                    )

                    async def health(_request: Request) -> JSONResponse:
                        return JSONResponse({"status": "ok", "port": port})

                    async def trigger_takeover(request: Request) -> JSONResponse:
                        nonlocal next_event_msg_id
                        body = await request.json()
                        chat_id = int(body["chat_id"])
                        text = str(body.get("text", "manual owner reply"))
                        if body.get("webhook_url"):
                            settings.webhook_url = str(body["webhook_url"])
                        next_event_msg_id += 1
                        msg = types.Message(
                            id=next_event_msg_id,
                            peer_id=types.PeerUser(chat_id),
                            date=datetime.fromtimestamp(int(time.time()), tz=timezone.utc),
                            message=text,
                            out=True,
                        )
                        event = SimpleNamespace(
                            is_private=True,
                            is_group=False,
                            is_channel=False,
                            chat_id=chat_id,
                            message=msg,
                        )
                        await adapter._on_new_message_event(event)
                        await webhook.wait_for_idle()
                        return JSONResponse({"status": "ok", "msg_id": next_event_msg_id})

                    async def trigger_peer_message(request: Request) -> JSONResponse:
                        nonlocal next_event_msg_id
                        body = await request.json()
                        chat_id = int(body["chat_id"])
                        text = str(body["text"])
                        webhook_url = str(body["webhook_url"])
                        edited = bool(body.get("edited", False))
                        settings.webhook_url = webhook_url
                        if body.get("msg_id") is not None:
                            msg_id = int(body["msg_id"])
                        else:
                            next_event_msg_id += 1
                            msg_id = next_event_msg_id
                        now_dt = datetime.fromtimestamp(int(time.time()), tz=timezone.utc)
                        msg = types.Message(
                            id=msg_id,
                            peer_id=types.PeerUser(chat_id),
                            date=now_dt,
                            edit_date=now_dt if edited else None,
                            message=text,
                            out=False,
                        )
                        entity = fake_client.entities.get(chat_id)
                        event = SimpleNamespace(
                            is_private=True,
                            is_group=False,
                            is_channel=False,
                            chat_id=chat_id,
                            message=msg,
                            chat=entity,
                            sender=entity,
                        )
                        if edited:
                            await adapter._on_message_edited_event(event)
                        else:
                            await adapter._on_new_message_event(event)
                        await webhook.wait_for_idle()
                        return JSONResponse({"status": "ok", "msg_id": msg_id})

                    async def trigger_peer_typing(request: Request) -> JSONResponse:
                        body = await request.json()
                        chat_id = int(body["chat_id"])
                        typing = bool(body["typing"])
                        webhook_url = str(body["webhook_url"])
                        settings.webhook_url = webhook_url
                        action = (
                            types.SendMessageTypingAction()
                            if typing
                            else types.SendMessageCancelAction()
                        )
                        update = SimpleNamespace(user_id=chat_id, action=action)
                        await adapter._on_raw_user_typing(update)
                        await webhook.wait_for_idle()
                        return JSONResponse({"status": "ok", "chat_id": chat_id, "typing": typing})

                    async def set_read_only_mode(request: Request) -> JSONResponse:
                        body = await request.json()
                        settings.read_only_mode = bool(body["enabled"])
                        return JSONResponse({"status": "ok", "read_only_mode": settings.read_only_mode})

                    async def set_webhook_url(request: Request) -> JSONResponse:
                        body = await request.json()
                        settings.webhook_url = str(body["webhook_url"])
                        return JSONResponse({"status": "ok", "webhook_url": settings.webhook_url})

                    control_app = Starlette(
                        routes=[
                            Route("/_harness/health", health, methods=["GET"]),
                            Route("/_harness/trigger_takeover", trigger_takeover, methods=["POST"]),
                            Route("/_harness/trigger_peer_message", trigger_peer_message, methods=["POST"]),
                            Route("/_harness/trigger_peer_typing", trigger_peer_typing, methods=["POST"]),
                            Route("/_harness/set_read_only_mode", set_read_only_mode, methods=["POST"]),
                            Route("/_harness/set_webhook_url", set_webhook_url, methods=["POST"]),
                        ]
                    )

                    async def root_asgi(scope: Scope, receive: Receive, send: Send) -> None:
                        if scope["type"] == "http" and scope.get("path", "").startswith("/_harness/"):
                            await control_app(scope, receive, send)
                            return
                        await mcp_app(scope, receive, send)

                    config = uvicorn.Config(
                        root_asgi,
                        host="127.0.0.1",
                        port=port,
                        log_level="warning",
                        access_log=False,
                    )
                    server = uvicorn.Server(config)
                    serve_task = asyncio.create_task(server.serve(sockets=[sock]))
                    try:
                        deadline = time.monotonic() + 10.0
                        while not server.started:
                            if serve_task.done():
                                await serve_task
                                raise RuntimeError("uvicorn server exited before becoming ready")
                            if time.monotonic() > deadline:
                                raise TimeoutError("Timed out waiting for uvicorn startup")
                            await asyncio.sleep(0.01)

                        # ADR 0006 §1: /mcp uses mode="control" in Cadence Protocol v1.2.
                        control_token = mint_token(args.mcp_secret, "*", "control")
                        ro_token = mint_token(args.mcp_secret, "*", "ro")
                        print(
                            json.dumps(
                                {
                                    "ready": True,
                                    "port": port,
                                    "base_url": f"http://127.0.0.1:{port}",
                                    "control_token": control_token,
                                    "ro_token": ro_token,
                                }
                            ),
                            flush=True,
                        )
                        await serve_task
                    finally:
                        if not serve_task.done():
                            server.should_exit = True
                            with contextlib.suppress(Exception):
                                await serve_task
                        with contextlib.suppress(OSError):
                            sock.close()


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(name)s: %(message)s")
    parser = argparse.ArgumentParser(description="Boot tg-cadence loopback harness for Envoy cross-SDK tests.")
    parser.add_argument("--db-path", required=True)
    parser.add_argument("--mcp-secret", required=True)
    parser.add_argument("--webhook-secret", required=True)
    parser.add_argument("--owner-user-id", type=int, default=999000)
    args = parser.parse_args()
    with contextlib.suppress(KeyboardInterrupt):
        asyncio.run(_run_harness(args))


if __name__ == "__main__":
    main()
