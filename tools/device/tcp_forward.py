# SPDX-License-Identifier: AGPL-3.0-or-later
"""Forward 127.0.0.1:PORT to FX_FIXTURE_HOST:PORT for each port given.

Started and stopped by the remote-route scripts. One process holds every listener and
connection, so stopping its recorded PID ends them all. It never logs the target host.
With FX_ROUTE_MB, each direction of a connection moves at most about that many MB in a second.
"""
import asyncio
import os
import sys

HOST = os.environ["FX_FIXTURE_HOST"]
RATE = float(os.environ.get("FX_ROUTE_MB") or 0) * 1_000_000


async def pump(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
            if RATE > 0:
                await asyncio.sleep(len(data) / RATE)
        if writer.can_write_eof():
            writer.write_eof()  # keep the other direction open, as TCP does
    except OSError:
        writer.close()


async def forward(port, reader, writer):
    upstream = None
    try:
        remote, upstream = await asyncio.wait_for(asyncio.open_connection(HOST, port), 5)
        await asyncio.gather(pump(reader, upstream), pump(remote, writer))
    except (OSError, asyncio.TimeoutError) as error:
        print(f"port {port}: {type(error).__name__}", flush=True)
    finally:
        for side in (writer, upstream):
            if side is not None:
                side.close()


async def main(ports):
    servers = [
        await asyncio.start_server(lambda r, w, p=port: forward(p, r, w), "127.0.0.1", port)
        for port in ports
    ]
    print("listening on " + ", ".join(map(str, ports)), flush=True)
    await asyncio.gather(*(server.serve_forever() for server in servers))


asyncio.run(main([int(port) for port in sys.argv[1:]]))
