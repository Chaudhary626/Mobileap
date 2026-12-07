#!/usr/bin/env python3
"""
Zero-dependency Python 3 asyncio TCP Relay for PrivateRemoteControl.

Protocol:
  - Client connects over TCP (default port 52443) and sends a 1-line ASCII header:
      AGENT:<32-hex-token>\n
      CTRL:<32-hex-token>\n
  - Waiting Agent holds open until a matching Controller connects.
  - Once matched, relay sends "OK\n" to both sockets and pumps raw bytes
    bidirectionally until either peer disconnects.
  - If no Agent is waiting for <token>, relay sends "ERR_OFFLINE\n" and closes.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import re
import signal
import socket
from dataclasses import dataclass

RELAY_HOST = os.environ.get("RELAY_HOST", "0.0.0.0")
RELAY_PORT = int(os.environ.get("RELAY_PORT", "52443"))
HANDSHAKE_TIMEOUT_SEC = 10.0
MAX_HANDSHAKE_BYTES = 64
PUMP_CHUNK_SIZE = 65536
TOKEN_PATTERN = re.compile(r"^(AGENT|CTRL):([0-9a-fA-F]{32})$")

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger("rc-relay")


@dataclass
class WaitingAgent:
    reader: asyncio.StreamReader
    writer: asyncio.StreamWriter
    bridged_future: asyncio.Future[bool]
    session_done_future: asyncio.Future[None]
    eof_task: asyncio.Task[bytes]
    peer_label: str


waiting_agents: dict[str, WaitingAgent] = {}


def configure_socket(writer: asyncio.StreamWriter) -> None:
    sock = writer.get_extra_info("socket")
    if sock is None:
        return
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except OSError:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        pass
    for opt_name, value in (("TCP_KEEPIDLE", 30), ("TCP_KEEPINTVL", 10), ("TCP_KEEPCNT", 3)):
        opt = getattr(socket, opt_name, None)
        if opt is not None:
            with contextlib.suppress(OSError):
                sock.setsockopt(socket.IPPROTO_TCP, opt, value)


async def close_writer(writer: asyncio.StreamWriter) -> None:
    if writer.is_closing():
        return
    writer.close()
    with contextlib.suppress(Exception):
        await asyncio.wait_for(writer.wait_closed(), timeout=2.0)


async def send_line_and_close(writer: asyncio.StreamWriter, line: bytes) -> None:
    with contextlib.suppress(Exception):
        writer.write(line)
        await asyncio.wait_for(writer.drain(), timeout=2.0)
    await close_writer(writer)


async def read_registration_line(reader: asyncio.StreamReader) -> str:
    raw = bytearray()
    while len(raw) < MAX_HANDSHAKE_BYTES:
        ch = await asyncio.wait_for(reader.readexactly(1), timeout=HANDSHAKE_TIMEOUT_SEC)
        if ch == b"\n":
            return raw.decode("ascii").rstrip("\r")
        raw.extend(ch)
    raise ValueError("Handshake line exceeded maximum allowed length")


async def pump_stream(
    src: asyncio.StreamReader,
    dst: asyncio.StreamWriter,
) -> None:
    while True:
        data = await src.read(PUMP_CHUNK_SIZE)
        if not data:
            break
        dst.write(data)
        await dst.drain()


async def bridge_pair(
    agent: WaitingAgent,
    ctrl_reader: asyncio.StreamReader,
    ctrl_writer: asyncio.StreamWriter,
    token_prefix: str,
    ctrl_label: str,
) -> None:
    agent_to_ctrl = asyncio.create_task(pump_stream(agent.reader, ctrl_writer))
    ctrl_to_agent = asyncio.create_task(pump_stream(ctrl_reader, agent.writer))
    try:
        done, pending = await asyncio.wait(
            {agent_to_ctrl, ctrl_to_agent},
            return_when=asyncio.FIRST_COMPLETED,
        )
        for task in pending:
            task.cancel()
        for task in pending:
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await task
        for task in done:
            with contextlib.suppress(Exception):
                task.result()
    finally:
        await asyncio.gather(
            close_writer(agent.writer),
            close_writer(ctrl_writer),
            return_exceptions=True,
        )
        if not agent.session_done_future.done():
            agent.session_done_future.set_result(None)
        log.info("Closed bridged session for token=%s... (%s <-> %s)", token_prefix, agent.peer_label, ctrl_label)


async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    peer = writer.get_extra_info("peername")
    peer_label = f"{peer[0]}:{peer[1]}" if peer else "unknown"
    configure_socket(writer)

    try:
        line = await read_registration_line(reader)
    except Exception as exc:
        log.debug("Invalid/timed-out handshake from %s: %s", peer_label, exc)
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return

    match = TOKEN_PATTERN.match(line)
    if not match:
        log.warning("Malformed registration line from %s", peer_label)
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return

    role = match.group(1)
    token = match.group(2).lower()
    token_prefix = token[:8]

    if role == "AGENT":
        previous = waiting_agents.pop(token, None)
        if previous is not None:
            log.info("Replacing stale waiting Agent for token=%s...", token_prefix)
            if not previous.bridged_future.done():
                previous.bridged_future.set_result(False)
            previous.eof_task.cancel()
            if not previous.session_done_future.done():
                previous.session_done_future.set_result(None)
            await close_writer(previous.writer)

        loop = asyncio.get_running_loop()
        bridged_future: asyncio.Future[bool] = loop.create_future()
        session_done_future: asyncio.Future[None] = loop.create_future()
        eof_task = asyncio.create_task(reader.read(1))
        entry = WaitingAgent(
            reader=reader,
            writer=writer,
            bridged_future=bridged_future,
            session_done_future=session_done_future,
            eof_task=eof_task,
            peer_label=peer_label,
        )
        waiting_agents[token] = entry
        log.info("Agent waiting for token=%s... from %s", token_prefix, peer_label)

        try:
            done, _ = await asyncio.wait(
                {bridged_future, eof_task},
                return_when=asyncio.FIRST_COMPLETED,
            )
            if bridged_future in done and bridged_future.result() is True:
                # Keep this server handler alive until bridge_pair() finishes
                await session_done_future
                return
        finally:
            current = waiting_agents.get(token)
            if current is entry:
                waiting_agents.pop(token, None)

        eof_task.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await eof_task
        await close_writer(writer)
        log.info("Waiting Agent disconnected before bridge for token=%s... (%s)", token_prefix, peer_label)
        return

    # CTRL role
    agent = waiting_agents.pop(token, None)
    if agent is None or agent.writer.is_closing() or agent.eof_task.done():
        if agent is not None:
            if not agent.bridged_future.done():
                agent.bridged_future.set_result(False)
            agent.eof_task.cancel()
            if not agent.session_done_future.done():
                agent.session_done_future.set_result(None)
            await close_writer(agent.writer)
        log.info("Controller requested offline token=%s... (%s)", token_prefix, peer_label)
        await send_line_and_close(writer, b"ERR_OFFLINE\n")
        return

    # Mark bridged BEFORE cancelling eof_task so waiting Agent never treats cancellation as EOF
    if not agent.bridged_future.done():
        agent.bridged_future.set_result(True)

    agent.eof_task.cancel()
    with contextlib.suppress(asyncio.CancelledError, Exception):
        await agent.eof_task

    try:
        agent.writer.write(b"OK\n")
        writer.write(b"OK\n")
        await asyncio.wait_for(
            asyncio.gather(agent.writer.drain(), writer.drain()),
            timeout=5.0,
        )
    except Exception as exc:
        log.warning("Failed sending OK handshake for token=%s...: %s", token_prefix, exc)
        if not agent.session_done_future.done():
            agent.session_done_future.set_result(None)
        await asyncio.gather(close_writer(agent.writer), close_writer(writer), return_exceptions=True)
        return

    log.info("Bridged Controller (%s) <-> Agent (%s) for token=%s...", peer_label, agent.peer_label, token_prefix)
    await bridge_pair(agent, reader, writer, token_prefix, peer_label)


async def run_server() -> None:
    server = await asyncio.start_server(handle_client, RELAY_HOST, RELAY_PORT)
    addrs = ", ".join(str(sock.getsockname()) for sock in (server.sockets or []))
    log.info("PrivateRemoteControl TCP Relay listening on %s", addrs)

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        with contextlib.suppress(NotImplementedError):
            loop.add_signal_handler(sig, stop_event.set)

    try:
        await stop_event.wait()
    finally:
        log.info("Shutting down relay server...")
        server.close()
        await server.wait_closed()
        for token, agent in list(waiting_agents.items()):
            waiting_agents.pop(token, None)
            if not agent.bridged_future.done():
                agent.bridged_future.set_result(False)
            agent.eof_task.cancel()
            if not agent.session_done_future.done():
                agent.session_done_future.set_result(None)
            await close_writer(agent.writer)


def main() -> None:
    try:
        asyncio.run(run_server())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
