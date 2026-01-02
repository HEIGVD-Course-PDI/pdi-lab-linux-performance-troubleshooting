#!/usr/bin/env python3
"""
File descriptor exhaustion test using Python 3.12 asyncio.
Runs both server and client in a single process.
"""

import asyncio
import os
from dataclasses import dataclass, field
from contextlib import suppress

SERVER_PORT = 9999
BYTES_TO_READ = 10_000


@dataclass
class Stats:
    active: int = 0
    total: int = 0
    success: int = 0
    fd_errors: int = 0
    other_errors: int = 0


def is_fd_exhaustion(e: Exception) -> bool:
    msg = str(e).lower()
    return any(s in msg for s in [
        "too many open files",
        "emfile",
        "enfile",
        "resource temporarily unavailable",
        "cannot allocate memory",
    ])


# ==================== SERVER ====================

async def handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, stats: Stats):
    stats.active += 1
    stats.total += 1
    dev_zero = None
    
    try:
        # Open /dev/zero
        try:
            dev_zero = os.open("/dev/zero", os.O_RDONLY)
        except OSError as e:
            if is_fd_exhaustion(e):
                stats.fd_errors += 1
            return

        # Read 10'000 bytes one by one from /dev/zero
        buffer = bytearray(BYTES_TO_READ)
        for i in range(BYTES_TO_READ):
            b = os.read(dev_zero, 1)
            if not b:
                break
            buffer[i] = b[0]

        # Send the data to the client
        writer.write(bytes(buffer))
        await writer.drain()

        # Keep connection open to accumulate file descriptors
        await asyncio.sleep(3)

    except OSError as e:
        if is_fd_exhaustion(e):
            stats.fd_errors += 1
    except Exception:
        pass  # Connection reset, broken pipe - normal during stress test
    finally:
        if dev_zero is not None:
            with suppress(OSError):
                os.close(dev_zero)
        with suppress(Exception):
            writer.close()
            await writer.wait_closed()
        stats.active -= 1


async def run_server(stats: Stats, ready_event: asyncio.Event):
    print(f"Starting server on port {SERVER_PORT}")

    try:
        server = await asyncio.start_server(
            lambda r, w: handle_client(r, w, stats),
            "localhost",
            SERVER_PORT,
            reuse_address=True,
        )
    except OSError as e:
        if is_fd_exhaustion(e):
            print(f"[Server] FD exhaustion creating server socket: {e}")
        else:
            print(f"[Server] Failed to start: {e}")
        return

    print(f"Server listening on port {SERVER_PORT}")
    ready_event.set()

    async with server:
        await server.serve_forever()


async def server_status_reporter(stats: Stats):
    while True:
        await asyncio.sleep(2)
        print(f"[Server Status] Active: {stats.active}, Total: {stats.total}, FD Errors: {stats.fd_errors}")


# ==================== CLIENT ====================

async def connect_and_receive(host: str, stats: Stats):
    stats.active += 1
    stats.total += 1

    try:
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(host, SERVER_PORT),
            timeout=10.0,
        )

        try:
            # Read the response
            data = await asyncio.wait_for(
                reader.read(BYTES_TO_READ),
                timeout=30.0,
            )

            if len(data) == BYTES_TO_READ:
                stats.success += 1

            # Keep connection open to accumulate file descriptors
            await asyncio.sleep(3)

        finally:
            with suppress(Exception):
                writer.close()
                await writer.wait_closed()

    except OSError as e:
        if is_fd_exhaustion(e):
            stats.fd_errors += 1
        else:
            stats.other_errors += 1
    except asyncio.TimeoutError:
        stats.other_errors += 1
    except Exception:
        stats.other_errors += 1
    finally:
        stats.active -= 1


async def run_client(host: str, stats: Stats):
    print(f"Starting client connecting to {host}:{SERVER_PORT}")

    batch_size = 10
    delay_s = 0.5

    while True:
        # Launch a batch of connections
        for _ in range(batch_size):
            asyncio.create_task(connect_and_receive(host, stats))

        await asyncio.sleep(delay_s)

        # Ramp up pressure slowly
        if batch_size < 50:
            batch_size += 2
        if delay_s > 0.2:
            delay_s -= 0.02


async def client_status_reporter(stats: Stats):
    while True:
        await asyncio.sleep(2)
        print(f"[Client Status] Active: {stats.active}, Total: {stats.total}, "
              f"Success: {stats.success}, FD Errors: {stats.fd_errors}, Other Errors: {stats.other_errors}")


# ==================== MAIN ====================

def exception_handler(loop, context):
    """Suppress asyncio's verbose error messages for FD exhaustion."""
    exc = context.get("exception")
    if exc and is_fd_exhaustion(exc):
        return  # Silently ignore - we track these in our stats
    
    msg = context.get("message", "")
    if "out of system resource" in msg.lower():
        return  # Silently ignore accept() failures
    
    # For other exceptions, use default handling
    loop.default_exception_handler(context)


async def main():
    print("Starting FD exhaustion test (server + client in single process)")

    # Install custom exception handler
    asyncio.get_event_loop().set_exception_handler(exception_handler)

    server_stats = Stats()
    client_stats = Stats()
    server_ready = asyncio.Event()

    # Start server and its status reporter
    server_task = asyncio.create_task(run_server(server_stats, server_ready))
    asyncio.create_task(server_status_reporter(server_stats))

    # Wait for server to be ready
    await server_ready.wait()
    await asyncio.sleep(0.5)

    # Start client and its status reporter
    asyncio.create_task(client_status_reporter(client_stats))
    await run_client("localhost", client_stats)


if __name__ == "__main__":
    with suppress(KeyboardInterrupt):
        asyncio.run(main())

