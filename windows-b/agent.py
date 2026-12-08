"""Windows B reverse TCP agent; compatible with the AGENT2 relay protocol."""
import asyncio
import contextlib
import re
import ssl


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

    async def relay(self):
        return await asyncio.wait_for(asyncio.open_connection(
            self.host, self.port, ssl=self.context, server_hostname=self.host, limit=4096), 10)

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

    async def pipe(self, token, host, port):
        remote = pipe = None
        transfers = []
        try:
            destination, remote = await asyncio.wait_for(asyncio.open_connection(host, port), 10)
            reader, pipe = await self.relay()
            await self.send(pipe, f'PIPE {token} {self.key}')
            if await self.line(reader) != 'READY':
                raise OSError('Relay rejected pipe')
            async def copy(source, target):
                while data := await source.read(65536):
                    target.write(data)
                    await target.drain()
            transfers = [asyncio.create_task(copy(destination, pipe)),
                         asyncio.create_task(copy(reader, remote))]
            done, _ = await asyncio.wait(transfers, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                task.result()
        except (OSError, ValueError, UnicodeError, asyncio.TimeoutError) as exc:
            self.report(f'Stream ended: {type(exc).__name__}')
        finally:
            for task in transfers:
                task.cancel()
            await asyncio.gather(*transfers, return_exceptions=True)
            await asyncio.gather(self.close(pipe), self.close(remote))

    async def session(self):
        writer = None
        try:
            reader, writer = await self.relay()
            await self.send(writer, f'AGENT2 {self.device} {self.key}')
            response = await self.line(reader)
            if response != 'READY':
                raise OSError('Registration rejected: ' + response)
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
                    raise ValueError('Invalid control command')
        finally:
            tasks = list(self.streams)
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            await self.close(writer)

    async def run(self):
        while True:
            try:
                self.report('Connecting…')
                await self.session()
            except (OSError, ValueError, UnicodeError, asyncio.TimeoutError) as exc:
                self.report(f'Offline ({exc}); retrying in 3 seconds')
            await asyncio.sleep(3)
