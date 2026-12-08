"""Protocol integration tests using paired in-memory streams (no sockets needed)."""
import asyncio
import importlib.util
import pathlib
import unittest

spec = importlib.util.spec_from_file_location('relay', pathlib.Path(__file__).parents[1] / 'relay.py')
relay = importlib.util.module_from_spec(spec)
import sys
sys.modules['relay'] = relay
spec.loader.exec_module(relay)
DEVICE = 'a' * 32
KEY = 'b' * 64


class MemoryWriter:
    def __init__(self, peer):
        self.peer = peer
        self.closed = False

    def write(self, data):
        if self.closed:
            raise OSError('Closed')
        self.peer.feed_data(data)

    async def drain(self):
        await asyncio.sleep(0)

    def close(self):
        if not self.closed:
            self.closed = True
            self.peer.feed_eof()

    async def wait_closed(self):
        await asyncio.sleep(0)


class RelayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        relay.agents.clear()
        relay.pending.clear()
        self.tasks = set()
        self.writers = []
        self.agent_tasks = []

    async def connect(self, command):
        r = asyncio.StreamReader()
        peer = asyncio.StreamReader()
        w = MemoryWriter(peer)
        server_writer = MemoryWriter(r)
        task = asyncio.create_task(relay.handle(peer, server_writer))
        self.tasks.add(task)
        task.add_done_callback(self.tasks.discard)
        self.writers.append(w)
        await relay.send(w, command)
        return r, w

    async def start_agent(self):
        r, w = await self.connect(f'AGENT2 {DEVICE} {KEY}')
        self.assertEqual(await relay.read(r), 'READY')
        async def serve_pipe(token):
            pr, pw = await self.connect(f'PIPE {token} {KEY}')
            self.assertEqual(await relay.read(pr), 'READY')
            try:
                while data := await pr.read(65536):
                    pw.write(data)
                    await pw.drain()
            except OSError:
                pass
            finally:
                pw.close()
        async def control():
            try:
                while True:
                    cmd = (await relay.read(r)).split()
                    if cmd[0] == 'PING':
                        await relay.send(w, 'PONG ' + cmd[1])
                    elif cmd[0] == 'OPEN':
                        self.agent_tasks.append(asyncio.create_task(serve_pipe(cmd[1])))
            except (ValueError, OSError):
                pass
        self.agent_tasks.append(asyncio.create_task(control()))
        return w

    async def asyncTearDown(self):
        for task in self.agent_tasks:
            task.cancel()
        await asyncio.gather(*self.agent_tasks, return_exceptions=True)
        for writer in self.writers:
            writer.close()
        for task in list(self.tasks):
            task.cancel()
        await asyncio.gather(*list(self.tasks), return_exceptions=True)

    async def test_missing_agent(self):
        r, _ = await self.connect(f'TUNNEL {DEVICE} {KEY} example.com 443')
        self.assertEqual(await relay.read(r), 'UNAVAILABLE')

    async def test_wrong_pairing_key(self):
        await self.start_agent()
        r, _ = await self.connect(f'TUNNEL {DEVICE} {"c" * 64} example.com 443')
        self.assertEqual(await relay.read(r), 'UNAVAILABLE')

    async def test_invalid_port_and_hostname(self):
        await self.start_agent()
        for host, port in [('example.com', '0'), ('example.com', '65536'), ('bad/host', '443')]:
            r, _ = await self.connect(f'TUNNEL {DEVICE} {KEY} {host} {port}')
            self.assertEqual(await relay.read(r), 'INVALID')

    async def test_duplicate_agent(self):
        await self.start_agent()
        r, _ = await self.connect(f'AGENT2 {DEVICE} {KEY}')
        self.assertEqual(await relay.read(r), 'BUSY')

    async def test_large_binary_streams_concurrently(self):
        await self.start_agent()
        async def transfer(index):
            r, w = await self.connect(f'TUNNEL {DEVICE} {KEY} example.com 443')
            self.assertEqual(await relay.read(r), 'READY')
            payload = bytes(range(256)) * 4096 + bytes([index])
            w.write(payload)
            await w.drain()
            self.assertEqual(await asyncio.wait_for(r.readexactly(len(payload)), 10), payload)
            w.close()
        await asyncio.gather(*(transfer(i) for i in range(8)))

    async def test_uninvited_pipe(self):
        r, _ = await self.connect(f'PIPE {"d" * 64} {KEY}')
        self.assertEqual(await relay.read(r), 'UNAVAILABLE')

    async def test_disconnect_closes_tunnels(self):
        agent = await self.start_agent()
        r, _ = await self.connect(f'TUNNEL {DEVICE} {KEY} example.com 443')
        self.assertEqual(await relay.read(r), 'READY')
        agent.close()
        self.assertEqual(await asyncio.wait_for(r.read(), 3), b'')


if __name__ == '__main__':
    unittest.main()
