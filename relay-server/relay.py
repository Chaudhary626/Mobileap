#!/usr/bin/env python3
"""
Zero-dependency Python 3 asyncio TCP Relay & Encrypted Vault for PrivateRemoteControl.

Protocol (TCP port 52443 by default):
  1. Live Relay:
     - AGENT:<32-hex-token>\n   -> Registers Agent socket until a Controller connects.
     - CTRL:<32-hex-token>\n    -> Bridges with waiting Agent; sends "OK\n" to both or "ERR_OFFLINE\n".
  2. Encrypted Failover Vault:
     - VAULT_PUSH:<32-hex-token>:<filename>\n
         Sends "OK\n" (or "ERR_DISK_FULL\n" / "ERR_INVALID\n"), then streams raw bytes
         directly to <RC_VAULT_DIR>/<token>/<sanitized_filename> until EOF.
     - VAULT_LIST:<32-hex-token>\n
         Returns JSON array [{"name": str, "size": int, "mtime": int}] + "\n" and closes.
     - VAULT_GET:<32-hex-token>:<filename>\n
         Streams the stored file bytes directly and closes (or "ERR_NOT_FOUND\n").
     - VAULT_DEL:<32-hex-token>:<filename>\n
         Deletes the stored file immediately and returns "OK\n" (or "ERR_NOT_FOUND\n").
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import re
import shutil
import signal
import socket
import time
from dataclasses import dataclass
from pathlib import Path

RELAY_HOST = os.environ.get("RELAY_HOST", "0.0.0.0")
RELAY_PORT = int(os.environ.get("RELAY_PORT", "52443"))
RC_VAULT_DIR = Path(os.environ.get("RC_VAULT_DIR", "/var/lib/rc-relay/vault"))
MAX_VAULT_BYTES = int(os.environ.get("MAX_VAULT_BYTES", str(250 * 1024 * 1024)))  # 250 MB per token
MIN_FREE_DISK_BYTES = int(os.environ.get("MIN_FREE_DISK_BYTES", str(2 * 1024**3)))  # 2 GB minimum free VPS space
VAULT_MAX_AGE_SEC = int(os.environ.get("VAULT_MAX_AGE_SEC", str(7 * 24 * 3600)))  # 7 days

HANDSHAKE_TIMEOUT_SEC = 10.0
VAULT_IDLE_TIMEOUT_SEC = 60.0
MAX_HANDSHAKE_BYTES = 256
PUMP_CHUNK_SIZE = 65536
SAFE_FILENAME_PATTERN = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
HEX_TOKEN_PATTERN = re.compile(r"^[0-9a-fA-F]{32}$")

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
active_vault_uploads: set[Path] = set()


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


def get_vault_root() -> Path:
    RC_VAULT_DIR.mkdir(parents=True, exist_ok=True)
    return RC_VAULT_DIR.resolve()


def sanitize_filename(raw_name: str) -> str | None:
    if not raw_name or "/" in raw_name or "\\" in raw_name:
        return None
    base = os.path.basename(raw_name)
    if base != raw_name or base in (".", ".."):
        return None
    if not SAFE_FILENAME_PATTERN.match(base):
        return None
    return base


def resolve_token_dir(token: str, create: bool = False) -> Path:
    root = get_vault_root()
    token_dir = (root / token.lower()).resolve()
    if token_dir.parent != root:
        raise ValueError("Invalid token path")
    if create:
        token_dir.mkdir(parents=True, exist_ok=True)
    return token_dir


def resolve_vault_file(token: str, raw_name: str, create_dir: bool = False) -> Path | None:
    safe_name = sanitize_filename(raw_name)
    if safe_name is None:
        return None
    token_dir = resolve_token_dir(token, create=create_dir)
    target = (token_dir / safe_name).resolve()
    if target.parent != token_dir:
        return None
    return target


def purge_expired_vault_files() -> int:
    root = get_vault_root()
    cutoff = time.time() - VAULT_MAX_AGE_SEC
    removed = 0
    for token_dir in root.iterdir():
        if not token_dir.is_dir():
            continue
        for entry in token_dir.iterdir():
            if not entry.is_file():
                continue
            with contextlib.suppress(OSError):
                if entry.stat().st_mtime < cutoff:
                    entry.unlink(missing_ok=True)
                    removed += 1
    if removed:
        log.info("Purged %d expired vault file(s) older than %d seconds", removed, VAULT_MAX_AGE_SEC)
    return removed


def has_minimum_free_disk() -> bool:
    root = get_vault_root()
    usage = shutil.disk_usage(root)
    return usage.free >= MIN_FREE_DISK_BYTES


def enforce_token_quota(token_dir: Path, reserve_bytes: int = 0, exclude: Path | None = None) -> None:
    if not token_dir.exists():
        return
    files: list[tuple[float, int, Path]] = []
    total_size = 0
    exclude_resolved = exclude.resolve() if exclude is not None else None
    for entry in token_dir.iterdir():
        if not entry.is_file():
            continue
        with contextlib.suppress(OSError):
            st = entry.stat()
            total_size += st.st_size
            if exclude_resolved is None or entry.resolve() != exclude_resolved:
                files.append((st.st_mtime, st.st_size, entry))

    limit = max(0, MAX_VAULT_BYTES - max(0, reserve_bytes))
    files.sort(key=lambda item: item[0])  # Oldest first (FIFO)
    for _, size, path in files:
        if total_size <= limit:
            break
        with contextlib.suppress(OSError):
            path.unlink(missing_ok=True)
            total_size -= size
            log.info("FIFO evicted vault file %s (%d bytes) to enforce per-token cap", path.name, size)


async def handle_vault_push(
    reader: asyncio.StreamReader,
    writer: asyncio.StreamWriter,
    token: str,
    raw_name: str,
    peer_label: str,
) -> None:
    token_prefix = token[:8]
    purge_expired_vault_files()

    target = resolve_vault_file(token, raw_name, create_dir=True)
    if target is None:
        log.warning("Rejected invalid vault filename %r from %s", raw_name, peer_label)
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return

    if not has_minimum_free_disk():
        log.error("Rejected VAULT_PUSH for token=%s...: VPS free disk below %d bytes", token_prefix, MIN_FREE_DISK_BYTES)
        await send_line_and_close(writer, b"ERR_DISK_FULL\n")
        return

    enforce_token_quota(target.parent, reserve_bytes=0, exclude=target)

    try:
        writer.write(b"OK\n")
        await asyncio.wait_for(writer.drain(), timeout=5.0)
    except Exception as exc:
        log.warning("Failed sending VAULT_PUSH OK to %s: %s", peer_label, exc)
        await close_writer(writer)
        return

    bytes_written = 0
    disk_check_accum = 0
    active_vault_uploads.add(target)
    try:
        with open(target, "wb") as out_file:
            while True:
                try:
                    chunk = await asyncio.wait_for(reader.read(PUMP_CHUNK_SIZE), timeout=VAULT_IDLE_TIMEOUT_SEC)
                except asyncio.TimeoutError:
                    log.info("VAULT_PUSH idle timeout for token=%s... (%s)", token_prefix, target.name)
                    break
                if not chunk:
                    break

                if bytes_written + len(chunk) > MAX_VAULT_BYTES:
                    log.warning(
                        "Single VAULT_PUSH exceeded %d-byte per-token cap for token=%s... (%s)",
                        MAX_VAULT_BYTES,
                        token_prefix,
                        target.name,
                    )
                    break

                enforce_token_quota(target.parent, reserve_bytes=len(chunk), exclude=target)
                disk_check_accum += len(chunk)
                if disk_check_accum >= 1024 * 1024:
                    disk_check_accum = 0
                    if not has_minimum_free_disk():
                        log.error("Aborting VAULT_PUSH for token=%s...: VPS free disk below minimum threshold", token_prefix)
                        break

                out_file.write(chunk)
                out_file.flush()
                bytes_written += len(chunk)
    except Exception as exc:
        log.warning("VAULT_PUSH stream error for token=%s... (%s): %s", token_prefix, target.name, exc)
    finally:
        active_vault_uploads.discard(target)
        await close_writer(writer)

    log.info(
        "VAULT_PUSH stored %d bytes in %s for token=%s... (%s)",
        bytes_written,
        target.name,
        token_prefix,
        peer_label,
    )


async def handle_vault_list(writer: asyncio.StreamWriter, token: str, peer_label: str) -> None:
    purge_expired_vault_files()
    token_dir = resolve_token_dir(token, create=False)
    items: list[dict[str, object]] = []
    if token_dir.is_dir():
        for entry in token_dir.iterdir():
            if not entry.is_file():
                continue
            if entry.resolve() in active_vault_uploads:
                continue
            with contextlib.suppress(OSError):
                st = entry.stat()
                items.append(
                    {
                        "name": entry.name,
                        "size": st.st_size,
                        "mtime": int(st.st_mtime),
                    }
                )
    items.sort(key=lambda item: (int(item["mtime"]), str(item["name"])))
    payload = (json.dumps(items, separators=(",", ":")) + "\n").encode("utf-8")
    log.info("VAULT_LIST returned %d file(s) for token=%s... (%s)", len(items), token[:8], peer_label)
    await send_line_and_close(writer, payload)


async def handle_vault_get(writer: asyncio.StreamWriter, token: str, raw_name: str, peer_label: str) -> None:
    target = resolve_vault_file(token, raw_name, create_dir=False)
    if target is None:
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return
    if not target.is_file():
        await send_line_and_close(writer, b"ERR_NOT_FOUND\n")
        return

    sent = 0
    try:
        with open(target, "rb") as in_file:
            while True:
                chunk = in_file.read(PUMP_CHUNK_SIZE)
                if not chunk:
                    break
                writer.write(chunk)
                await asyncio.wait_for(writer.drain(), timeout=15.0)
                sent += len(chunk)
        log.info("VAULT_GET sent %d bytes from %s for token=%s... (%s)", sent, target.name, token[:8], peer_label)
    except Exception as exc:
        log.warning("VAULT_GET error for token=%s... (%s): %s", token[:8], target.name, exc)
    finally:
        await close_writer(writer)


async def handle_vault_del(writer: asyncio.StreamWriter, token: str, raw_name: str, peer_label: str) -> None:
    target = resolve_vault_file(token, raw_name, create_dir=False)
    if target is None:
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return
    if not target.is_file():
        await send_line_and_close(writer, b"ERR_NOT_FOUND\n")
        return

    try:
        target.unlink()
        log.info("VAULT_DEL removed %s for token=%s... (%s)", target.name, token[:8], peer_label)
        await send_line_and_close(writer, b"OK\n")
    except OSError as exc:
        log.warning("VAULT_DEL failed for %s: %s", target.name, exc)
        await send_line_and_close(writer, b"ERR_IO\n")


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

    parts = line.split(":", 2)
    command = parts[0]
    raw_token = parts[1] if len(parts) >= 2 else ""

    if not HEX_TOKEN_PATTERN.match(raw_token):
        log.warning("Malformed registration token from %s (cmd=%s)", peer_label, command)
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return

    token = raw_token.lower()
    token_prefix = token[:8]

    if command == "VAULT_PUSH" and len(parts) == 3:
        await handle_vault_push(reader, writer, token, parts[2], peer_label)
        return
    if command == "VAULT_LIST" and len(parts) == 2:
        await handle_vault_list(writer, token, peer_label)
        return
    if command == "VAULT_GET" and len(parts) == 3:
        await handle_vault_get(writer, token, parts[2], peer_label)
        return
    if command == "VAULT_DEL" and len(parts) == 3:
        await handle_vault_del(writer, token, parts[2], peer_label)
        return

    if command not in ("AGENT", "CTRL") or len(parts) != 2:
        log.warning("Malformed command from %s: %s", peer_label, command)
        await send_line_and_close(writer, b"ERR_INVALID\n")
        return

    if command == "AGENT":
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


async def periodic_vault_purge(stop_event: asyncio.Event) -> None:
    while not stop_event.is_set():
        with contextlib.suppress(asyncio.TimeoutError):
            await asyncio.wait_for(stop_event.wait(), timeout=3600.0)
        if not stop_event.is_set():
            purge_expired_vault_files()


async def run_server() -> None:
    get_vault_root()
    purge_expired_vault_files()

    server = await asyncio.start_server(handle_client, RELAY_HOST, RELAY_PORT)
    addrs = ", ".join(str(sock.getsockname()) for sock in (server.sockets or []))
    log.info("PrivateRemoteControl TCP Relay listening on %s (vault=%s)", addrs, RC_VAULT_DIR)

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        with contextlib.suppress(NotImplementedError):
            loop.add_signal_handler(sig, stop_event.set)

    purge_task = asyncio.create_task(periodic_vault_purge(stop_event))
    try:
        await stop_event.wait()
    finally:
        log.info("Shutting down relay server...")
        purge_task.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await purge_task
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
