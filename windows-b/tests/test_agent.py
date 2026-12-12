import asyncio
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'windows-b'))
from agent import Agent
spec = importlib.util.spec_from_file_location('relay_tests', ROOT / 'windows-relay/tests/test_relay.py')
helpers = importlib.util.module_from_spec(spec)
spec.loader.exec_module(helpers)


class AgentTests(helpers.RelayTests):
    async def asyncTearDown(self):
        for writer in self.writers:
            writer.close()
        await asyncio.sleep(0.01)
        await super().asyncTearDown()

    async def start_agent(self):
        agent = Agent('relay.example', helpers.DEVICE, helpers.KEY)
        async def connect_relay():
            reader = asyncio.StreamReader()
            peer = asyncio.StreamReader()
            writer = helpers.MemoryWriter(peer)
            server_writer = helpers.MemoryWriter(reader)
            task = asyncio.create_task(helpers.relay.handle(peer, server_writer))
            self.tasks.add(task)
            task.add_done_callback(self.tasks.discard)
            self.writers.append(writer)
            return reader, writer
        async def destination(host, port, **options):
            reader = asyncio.StreamReader()
            # Loop written bytes back to the agent's destination reader.
            writer = helpers.MemoryWriter(reader)
            self.writers.append(writer)
            return reader, writer
        agent.relay = connect_relay
        self.destination_patch = patch('agent.asyncio.open_connection', destination)
        self.destination_patch.start()
        self.addCleanup(self.destination_patch.stop)
        task = asyncio.create_task(agent.session())
        self.agent_tasks.append(task)
        for _ in range(100):
            if helpers.DEVICE in helpers.relay.agents:
                break
            await asyncio.sleep(0)
        self.assertIn(helpers.DEVICE, helpers.relay.agents)
        class Control:
            def close(self):
                task.cancel()
        return Control()

    async def test_rejects_invalid_credentials(self):
        for device, key in [('invalid', helpers.KEY), (helpers.DEVICE, 'bad')]:
            with self.assertRaises(ValueError):
                Agent('relay.example', device, key)

    async def test_cancellation_cleans_streams(self):
        control = await self.start_agent()
        reader, _ = await self.connect(f'TUNNEL {helpers.DEVICE} {helpers.KEY} example.com 443')
        self.assertEqual(await helpers.relay.read(reader), 'READY')
        control.close()
        self.assertEqual(await asyncio.wait_for(reader.read(), 3), b'')


class DiagnosticsTests(unittest.IsolatedAsyncioTestCase):
    async def test_destination_dns_failure_names_host_without_key(self):
        import socket
        messages = []
        agent = Agent('relay.example', helpers.DEVICE, helpers.KEY, messages.append)
        with patch('agent.asyncio.open_connection', side_effect=socket.gaierror(-2, 'Name not known')):
            await agent.pipe('c' * 64, 'missing.example', 443)
        log = '\n'.join(messages)
        self.assertIn('DNS failed for missing.example during destination connection', log)
        self.assertNotIn(helpers.KEY, log)

    async def test_relay_dns_failure_names_relay(self):
        import socket
        messages = []
        agent = Agent('relay.example', helpers.DEVICE, helpers.KEY, messages.append)
        writer = helpers.MemoryWriter(asyncio.StreamReader())
        async def fail_relay():
            raise socket.gaierror(-2, 'Name not known')
        agent.relay = fail_relay
        with patch('agent.asyncio.open_connection', return_value=(asyncio.StreamReader(), writer)):
            await agent.pipe('c' * 64, 'destination.example', 443)
        self.assertIn('DNS failed for relay.example during relay TLS connection', '\n'.join(messages))
        self.assertTrue(writer.closed)
