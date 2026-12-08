"""Authenticated reverse TCP relay for NetworkRelay's in-app browser."""
import asyncio
import contextlib
import hmac
import logging
import os
import re
import secrets
import ssl
from dataclasses import dataclass, field

ID = re.compile(r'[a-f0-9]{32}')
KEY = re.compile(r'[a-f0-9]{64}')
HOST = re.compile(r'[A-Za-z0-9.:%_-]{1,253}')
MAX_STREAMS = 64
agents = {}
pending = {}


async def read(reader, timeout=30):
    line = await asyncio.wait_for(reader.readline(), timeout)
    if not line or len(line) > 4096:
        raise ValueError('Missing or oversized command')
    return line.decode('ascii').strip()


async def send(writer, message):
    writer.write((message + '\n').encode('ascii'))
    await asyncio.wait_for(writer.drain(), 10)


@dataclass(eq=False)
class Agent:
    key: str
    writer: object
    lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    streams: set = field(default_factory=set)

    async def command(self, message):
        async with self.lock:
            await send(self.writer, message)


async def copy(reader, writer):
    while data := await reader.read(65536):
        writer.write(data)
        await writer.drain()
    # TLS transports cannot reliably half-close. Close both directions on EOF.


async def bridge(ar, aw, br, bw):
    tasks = [asyncio.create_task(copy(ar, bw)), asyncio.create_task(copy(br, aw))]
    try:
        done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        for task in done:
            task.result()
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def handle(reader, writer):
    agent = None
    device = None
    token = None
    pipe_writer = None
    pipe_done = None
    try:
        parts = (await read(reader)).split()
        if not parts:
            return
        role = parts[0]
        if role == 'AGENT2' and len(parts) == 3:
            _, device, key = parts
            if not ID.fullmatch(device) or not KEY.fullmatch(key):
                return
            if device in agents:
                await send(writer, 'BUSY')
                return
            agent = Agent(key, writer)
            agents[device] = agent
            await send(writer, 'READY')
            while True:
                nonce = secrets.token_hex(16)
                await agent.command('PING ' + nonce)
                if await read(reader, 35) != 'PONG ' + nonce:
                    raise ValueError('Invalid heartbeat')
                try:
                    # Monitor EOF while idle so B disconnects close browser streams promptly.
                    await asyncio.wait_for(reader.read(1), 10)
                    raise ValueError('Control connection closed or unexpected data')
                except asyncio.TimeoutError:
                    pass
        elif role == 'TUNNEL' and len(parts) == 5:
            _, device, key, host, port_text = parts
            target = agents.get(device)
            if not target or not hmac.compare_digest(key, target.key):
                await send(writer, 'UNAVAILABLE')
                return
            port = int(port_text)
            if not HOST.fullmatch(host) or not 1 <= port <= 65535:
                await send(writer, 'INVALID')
                return
            if len(target.streams) >= MAX_STREAMS:
                await send(writer, 'BUSY')
                return
            token = secrets.token_hex(32)
            future = asyncio.get_running_loop().create_future()
            pipe_done = asyncio.get_running_loop().create_future()
            pending[token] = (target, future, pipe_done)
            target.streams.add(writer)
            try:
                await target.command(f'OPEN {token} {host} {port}')
                pr, pipe_writer = await asyncio.wait_for(future, 20)
                await send(writer, 'READY')
                await bridge(reader, writer, pr, pipe_writer)
            finally:
                target.streams.discard(writer)
        elif role == 'PIPE' and len(parts) == 3:
            _, token_input, key = parts
            item = pending.get(token_input)
            if not item or not hmac.compare_digest(key, item[0].key) or item[1].done():
                await send(writer, 'UNAVAILABLE')
                return
            await send(writer, 'READY')
            item[1].set_result((reader, writer))
            await item[2]
        else:
            await send(writer, 'UPGRADE_REQUIRED')
    except (OSError, ValueError, UnicodeError, asyncio.TimeoutError, asyncio.IncompleteReadError) as exc:
        logging.debug('Session ended: %s', type(exc).__name__)
    finally:
        if agent is not None and agents.get(device) is agent:
            del agents[device]
            for stream in list(agent.streams):
                stream.close()
            for owner, future, _ in list(pending.values()):
                if owner is agent and not future.done():
                    future.set_exception(OSError('Server disconnected'))
        if token is not None:
            pending.pop(token, None)
        if pipe_done is not None and not pipe_done.done():
            pipe_done.set_result(None)
        if pipe_writer is not None:
            pipe_writer.close()
        writer.close()
        with contextlib.suppress(Exception):
            await writer.wait_closed()


async def main():
    logging.basicConfig(level=logging.INFO)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(os.environ['CERT'], os.environ['KEY'])
    server = await asyncio.start_server(handle, '0.0.0.0', int(os.getenv('PORT', '8446')),
                                        ssl=ctx, limit=4096, ssl_handshake_timeout=10)
    print('NetworkRelay browser relay listening', flush=True)
    async with server:
        await server.serve_forever()


if __name__ == '__main__':
    asyncio.run(main())
