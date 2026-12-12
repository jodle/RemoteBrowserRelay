"""Windows B reverse TCP agent; compatible with the AGENT2 relay protocol."""
import asyncio
import contextlib
import re
import ssl
import socket
import time

# Stream buffer size. asyncio pauses reading when 2x this is buffered; 4 KiB stalls fast links.
BUFFER = 1 << 18


class RejectedError(OSError):
    """The relay answered, but refused the request (do not retry)."""


class RelayPool:
    """Keeps a few TLS connections to the relay open and ready, so a new browser stream does
    not wait for a TCP + TLS handshake. Spares are kept only while streams are being opened
    (warm period) and are replaced before the relay's 30-second idle limit."""

    def __init__(self, connect, spares=4, max_age=20.0, warm=90.0):
        self.connect, self.spares, self.max_age, self.warm = connect, spares, max_age, warm
        self.idle = []          # (created, reader, writer)
        self.last_use = 0.0
        self.wake = asyncio.Event()

    async def take(self):
        """Returns (reader, writer, pooled)."""
        self.last_use = time.monotonic()
        self.wake.set()
        while self.idle:
            created, reader, writer = self.idle.pop()
            closing = getattr(writer, 'is_closing', lambda: False)()
            if time.monotonic() - created < self.max_age and not closing and not reader.at_eof():
                return reader, writer, True
            await Agent.close(writer)
        reader, writer = await self.connect()
        return reader, writer, False

    async def run(self):
        while True:
            now = time.monotonic()
            for item in [i for i in self.idle if now - i[0] >= self.max_age]:
                self.idle.remove(item)
                await Agent.close(item[2])
            if now - self.last_use < self.warm:
                missing = self.spares - len(self.idle)
                if missing > 0:
                    results = await asyncio.gather(*[self.connect() for _ in range(missing)], return_exceptions=True)
                    for result in results:
                        if isinstance(result, tuple):
                            self.idle.append((time.monotonic(), *result))
                    if any(not isinstance(r, tuple) for r in results):
                        await asyncio.sleep(2)
                    continue
            else:
                while self.idle:
                    await Agent.close(self.idle.pop()[2])
            self.wake.clear()
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(self.wake.wait(), 1)

    async def close(self):
        while self.idle:
            await Agent.close(self.idle.pop()[2])


class Agent:
    def __init__(self, host, device, key, report=lambda message: None, port=8446):
        if not host or any(c.isspace() for c in host):
            raise ValueError('Enter a relay hostname without a URL scheme or spaces.')
        if not re.fullmatch(r'[a-f0-9]{32}', device):
            raise ValueError('Device ID must contain 32 lowercase hexadecimal characters.')
        if not re.fullmatch(r'[a-f0-9]{64}', key):
            raise ValueError('Pairing key must contain 64 lowercase hexadecimal characters.')
        self.host, self.device, self.key = host, device, key
        self.report, self.port = report, port
        self.context = ssl.create_default_context()
        self.context.minimum_version = ssl.TLSVersion.TLSv1_2
        self.streams = set()
        self.pool = None
        # Read by the desktop app for its statistics line.
        self.stats = {'active': 0, 'total': 0, 'upload': 0, 'download': 0, 'online_since': None}

    async def relay(self):
        return await asyncio.wait_for(asyncio.open_connection(
            self.host, self.port, ssl=self.context, server_hostname=self.host, limit=BUFFER), 10)

    @staticmethod
    async def line(reader):
        data = await asyncio.wait_for(reader.readline(), 45)
        if not data or len(data) > 4096 or not data.endswith(b'\n'):
            raise OSError('Control connection closed or invalid command')
        return data.decode('ascii').strip()

    @staticmethod
    async def send(writer, command):
        writer.write((command + '\n').encode('ascii'))
        await asyncio.wait_for(writer.drain(), 10)

    @staticmethod
    async def close(writer):
        if writer is not None:
            writer.close()
            with contextlib.suppress(Exception):
                await asyncio.wait_for(writer.wait_closed(), 2)

    async def _relay_connection(self):
        if self.pool is not None:
            return await self.pool.take()
        reader, writer = await self.relay()
        return reader, writer, False

    async def _attach(self, token, pipe_task):
        """Sends PIPE on a ready relay connection; retries once on a fresh one if a pooled spare
        turned out to be dead. Returns (reader, writer)."""
        reader, writer, pooled = await pipe_task
        try:
            await self.send(writer, f'PIPE {token} {self.key}')
            response = await self.line(reader)
        except (OSError, asyncio.TimeoutError):
            await self.close(writer)
            if not pooled:
                raise
            reader, writer = await self.relay()
            try:
                await self.send(writer, f'PIPE {token} {self.key}')
                response = await self.line(reader)
            except BaseException:
                await self.close(writer)
                raise
        if response != 'READY':
            await self.close(writer)
            raise RejectedError('Relay rejected pipe')
        return reader, writer

    async def pipe(self, token, host, port):
        remote = pipe = None
        transfers = []
        started = time.monotonic()
        stage = 'destination connection'
        counts = {'upload': 0, 'download': 0}
        self.report(f'Opening {host}:{port}')
        # Get the relay connection while connecting to the website, instead of afterwards.
        pipe_task = asyncio.create_task(self._relay_connection())
        self.stats['active'] += 1
        self.stats['total'] += 1
        cancelled = False
        try:
            destination, remote = await asyncio.wait_for(asyncio.open_connection(host, port, limit=BUFFER), 10)
            stage = 'relay TLS connection'
            reader, pipe = await self._attach(token, pipe_task)
            stage = 'data transfer'
            self.report(f'Connected {host}:{port}')
            async def copy(source, target, direction):
                while data := await source.read(BUFFER):
                    target.write(data)
                    await target.drain()
                    counts[direction] += len(data)
                    self.stats[direction] += len(data)
            transfers = [asyncio.create_task(copy(destination, pipe, 'download')),
                         asyncio.create_task(copy(reader, remote, 'upload'))]
            done, _ = await asyncio.wait(transfers, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                task.result()
        except socket.gaierror as exc:
            failed_host = host if stage == 'destination connection' else self.host
            self.report(f'DNS failed for {failed_host} during {stage}: {exc}. '
                        'Check this hostname and DNS on B.')
        except (OSError, ValueError, UnicodeError, asyncio.TimeoutError) as exc:
            self.report(f'Stream failed {host}:{port} during {stage}: {type(exc).__name__}: {exc}')
        except asyncio.CancelledError:
            cancelled = True
            raise
        finally:
            self.stats['active'] -= 1
            if pipe is None and stage == 'destination connection' and not cancelled:
                # The website is unreachable. Attach and close at once so the relay ends A's tunnel
                # now; otherwise A's browser waits for the relay's 20-second timeout.
                with contextlib.suppress(Exception):
                    _, early = await asyncio.wait_for(self._attach(token, pipe_task), 10)
                    await self.close(early)
            if pipe is None:
                # Discard the relay connection we prepared, if still pending.
                pipe_task.cancel()
                with contextlib.suppress(BaseException):
                    result = await pipe_task
                    await self.close(result[1])
            for task in transfers:
                task.cancel()
            await asyncio.gather(*transfers, return_exceptions=True)
            await asyncio.gather(self.close(pipe), self.close(remote))
            self.report(f'Closed {host}:{port} after {time.monotonic() - started:.1f}s; '
                        f'upload={counts["upload"]} bytes, download={counts["download"]} bytes')

    async def session(self):
        writer = None
        self.pool = RelayPool(self.relay)
        pool_task = asyncio.create_task(self.pool.run())
        try:
            reader, writer = await self.relay()
            await self.send(writer, f'AGENT2 {self.device} {self.key}')
            response = await self.line(reader)
            if response != 'READY':
                raise OSError('Registration rejected: ' + response)
            self.stats['online_since'] = time.monotonic()
            self.report('Online — browsing ready')
            while True:
                parts = (await self.line(reader)).split()
                if len(parts) == 2 and parts[0] == 'PING':
                    await self.send(writer, 'PONG ' + parts[1])
                elif len(parts) == 4 and parts[0] == 'OPEN':
                    _, token, host, port = parts
                    if not re.fullmatch(r'[a-f0-9]{64}', token) or not 1 <= int(port) <= 65535:
                        raise ValueError('Invalid OPEN command')
                    if len(self.streams) < 64:
                        task = asyncio.create_task(self.pipe(token, host, int(port)))
                        self.streams.add(task)
                        task.add_done_callback(self.streams.discard)
                    else:
                        self.report(f'Busy: 64 streams open; refused {host}:{port}')
                else:
                    raise ValueError('Invalid control command')
        finally:
            self.stats['online_since'] = None
            pool_task.cancel()
            tasks = list(self.streams)
            for task in tasks:
                task.cancel()
            await asyncio.gather(pool_task, *tasks, return_exceptions=True)
            await self.pool.close()
            self.pool = None
            await self.close(writer)

    async def run(self):
        while True:
            try:
                self.report('Connecting…')
                await self.session()
            except (OSError, ValueError, UnicodeError, asyncio.TimeoutError) as exc:
                self.report(f'Offline ({exc}); retrying in 3 seconds')
            await asyncio.sleep(3)
