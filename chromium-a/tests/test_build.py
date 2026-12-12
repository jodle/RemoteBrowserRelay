import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('chromium_build', Path(__file__).parents[1] / 'build.py')
build = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build)


class BuildTests(unittest.TestCase):
    def test_cpu_cannot_inject_gn(self):
        with self.assertRaises(ValueError):
            build.gn_args('arm64"\nevil=true')

    def test_release_build_retains_unbranded_identity(self):
        args = build.gn_args('arm64')
        self.assertIn('target_os = "android"', args)
        self.assertIn('target_cpu = "arm64"', args)
        self.assertIn('is_official_build = false', args)
        self.assertIn('use_remoteexec = false', args)

    def test_network_failure_is_actionable(self):
        with patch.object(build.socket, 'getaddrinfo', side_effect=OSError('DNS unavailable')):
            errors = build.preflight(Path('/tmp/chromium-build-test'))
        self.assertTrue(any('DNS' in error for error in errors))

    def test_spaces_rejected(self):
        errors = build.preflight(Path('/tmp/chromium build test'), network=False)
        self.assertTrue(any('spaces' in error for error in errors))

    def test_exact_revision_validation(self):
        self.assertTrue(build.valid_revision('a' * 40))
        self.assertFalse(build.valid_revision('FULL_40_CHARACTER_COMMIT_HASH'))
        self.assertFalse(build.valid_revision('a' * 39))

    def test_revision_resume_does_not_contact_network(self):
        import tempfile
        import json
        with tempfile.TemporaryDirectory() as directory:
            record = Path(directory) / 'revision.json'
            record.write_text(json.dumps({'chromium_commit': 'b' * 40}))
            with patch.object(build.subprocess, 'check_output') as remote:
                self.assertEqual(build.select_revision(None, record, Path(directory)), 'b' * 40)
                remote.assert_not_called()

    def test_timeout_stops_child_process(self):
        import sys
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            with self.assertRaisesRegex(RuntimeError, 'exceeded'):
                build.run([sys.executable, '-c', 'import time; time.sleep(30)'], directory, timeout=0.1)
