#!/usr/bin/env python3
"""Reproducible upstream Chromium Android build driver, not a finished relay fork."""
import argparse
import json
import os
from pathlib import Path
import platform
import shutil
import shlex
import time
import socket
import signal
import subprocess
import sys

HERE = Path(__file__).resolve().parent
DEPOT_URL = 'https://chromium.googlesource.com/chromium/tools/depot_tools.git'


def run(args, cwd, env=None, timeout=None):
    print('Running: ' + shlex.join(str(arg) for arg in args), flush=True)
    print('Working directory: ' + str(cwd), flush=True)
    started = time.monotonic()
    with subprocess.Popen(args, cwd=cwd, env=env, start_new_session=True) as process:
        try:
            while True:
                elapsed = time.monotonic() - started
                remaining = None if timeout is None else timeout - elapsed
                if remaining is not None and remaining <= 0:
                    raise RuntimeError(f'{Path(args[0]).name} exceeded {timeout}s. '
                                       'Tool setup did not finish; check connectivity to Google download services.')
                try:
                    code = process.wait(timeout=min(20, remaining) if remaining is not None else 20)
                    break
                except subprocess.TimeoutExpired:
                    print(f'Still waiting for {Path(args[0]).name} '
                          f'({int(time.monotonic() - started)}s). '
                          'This is a process heartbeat, not download progress.', flush=True)
            if code:
                raise subprocess.CalledProcessError(code, args)
        finally:
            # Stop the entire tool subtree on interruption/timeout, not only its wrapper.
            if process.poll() is None:
                try:
                    os.killpg(process.pid, signal.SIGTERM)
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()
                except ProcessLookupError:
                    process.wait()


def valid_revision(value):
    return len(value) == 40 and all(c in '0123456789abcdef' for c in value)


def select_revision(requested, record, cwd):
    if requested:
        revision = requested
    elif record.exists():
        revision = json.loads(record.read_text())['chromium_commit']
        print('Resuming recorded revision: ' + revision, flush=True)
    else:
        print('Resolving Chromium main revision (60s timeout)…', flush=True)
        output = subprocess.check_output(
            ['git', 'ls-remote', 'https://chromium.googlesource.com/chromium/src.git', 'refs/heads/main'],
            cwd=cwd, timeout=60, text=True)
        revision = output.split()[0] if output.split() else ''
    if not valid_revision(revision):
        raise ValueError('Revision must be an exact 40-character lowercase Chromium commit hash.')
    record.write_text(json.dumps({'chromium_commit': revision}, indent=2) + '\n')
    print('Selected Chromium revision: ' + revision, flush=True)
    return revision


def preflight(work, network=True):
    errors = []
    if platform.system() != 'Linux' or platform.machine() not in ('x86_64', 'AMD64'):
        errors.append('Use an x86-64 Linux machine for the Chromium Android build.')
    if ' ' in str(work):
        errors.append('The Chromium checkout path must not contain spaces.')
    for executable in ('git', 'python3'):
        if not shutil.which(executable):
            errors.append(f'Missing executable: {executable}')
    ancestor = work
    while not ancestor.exists():
        ancestor = ancestor.parent
    free_gb = shutil.disk_usage(ancestor).free / 1024**3
    if free_gb < 100:
        errors.append(f'At least 100 GiB free is required; available: {free_gb:.1f} GiB.')
    if network:
        try:
            socket.getaddrinfo('chromium.googlesource.com', 443)
        except OSError as exc:
            errors.append(f'Chromium source DNS is unavailable: {exc}')
    return errors


def gn_args(cpu):
    if cpu not in ('arm64', 'arm', 'x64', 'x86'):
        raise ValueError('Unsupported Android CPU')
    return '\n'.join([
        'target_os = "android"', f'target_cpu = "{cpu}"',
        'is_debug = false', 'is_official_build = false',
        'is_component_build = false', 'symbol_level = 0',
        'use_remoteexec = false', '',
    ])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['doctor', 'tools', 'fetch', 'hooks', 'build', 'install'])
    parser.add_argument('--work', type=Path, required=True, help='Dedicated checkout directory; outside this project')
    parser.add_argument('--cpu', default='arm64', choices=['arm64', 'arm', 'x64', 'x86'])
    parser.add_argument('--revision', help='Exact Chromium commit; otherwise resume saved revision or resolve main once')
    options = parser.parse_args()
    work = options.work.resolve()
    errors = preflight(work, network=options.action in ('doctor', 'fetch', 'hooks'))
    if errors:
        for error in errors:
            print('ERROR:', error, file=sys.stderr)
        return 1
    if options.action == 'doctor':
        print('Build host checks passed. System packages and Chromium hooks are checked later.')
        return 0
    # Never put the enormous upstream checkout in this application repository.
    project = HERE.parent
    if work == project or project in work.parents:
        parser.error('--work must be outside the NetworkRelay repository')
    depot = work / 'depot_tools'
    checkout = work / 'chromium'
    src = checkout / 'src'
    lock = work / 'chromium-revision.json'
    env = os.environ.copy()
    env['PATH'] = str(depot) + os.pathsep + env.get('PATH', '')
    if options.action in ('tools', 'fetch'):
        if options.revision and not valid_revision(options.revision):
            parser.error('--revision must be an exact 40-character lowercase Chromium commit hash')
        work.mkdir(parents=True, exist_ok=True)
        if not depot.exists():
            run(['git', 'clone', DEPOT_URL, str(depot)], work)
        print('Setting up depot_tools (180s timeout)…', flush=True)
        run([str(depot / 'update_depot_tools')], depot, env, timeout=180)
        if options.action == 'tools':
            print('depot_tools setup completed. Next run the fetch action.', flush=True)
            return 0
        env['DEPOT_TOOLS_UPDATE'] = '0'
        checkout.mkdir(exist_ok=True)
        options.revision = select_revision(options.revision, work / 'requested-revision.json', work)
        if not src.exists() and (checkout / '.gclient').exists():
            run(['gclient', 'sync', '--nohooks', '--revision', 'src@' + options.revision], checkout, env)
        elif not src.exists():
            print('Preparing depot_tools and fetching Chromium; first-run tool downloads may be quiet.', flush=True)
            run(['fetch', '--nohooks', '--no-history', 'android'], checkout, env)
        status = subprocess.check_output(['git', 'status', '--porcelain'], cwd=src, text=True)
        if status.strip():
            raise RuntimeError('Chromium has local changes; preserve them before changing revisions.')
        run(['git', 'fetch', 'origin', options.revision], src, env)
        run(['git', 'checkout', '--detach', options.revision], src, env)
        run(['gclient', 'sync', '--nohooks', '--revision', 'src@' + options.revision], checkout, env)
        lock.write_text(json.dumps({'chromium_commit': options.revision, 'cpu': options.cpu}, indent=2) + '\n')
        print('Source ready. Install Linux build dependencies before running hooks; see README.md.')
        return 0
    if not lock.exists() or not src.exists():
        raise RuntimeError('Run fetch with an exact Chromium revision first.')
    recorded = json.loads(lock.read_text())
    actual = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=src, text=True).strip()
    if actual != recorded['chromium_commit']:
        raise RuntimeError('Checkout revision differs from recorded revision; refusing to build.')
    if options.action == 'hooks':
        run(['gclient', 'runhooks'], src, env)
    elif options.action == 'build':
        output = src / 'out' / ('NetworkRelay-' + options.cpu)
        output.mkdir(parents=True, exist_ok=True)
        args = output / 'args.gn'
        desired = gn_args(options.cpu)
        if args.exists() and args.read_text() != desired:
            raise RuntimeError('Existing args.gn differs; use a separate output directory or reconcile it manually.')
        args.write_text(desired)
        run(['gn', 'gen', str(output)], src, env)
        run(['autoninja', '-C', str(output), 'chrome_public_apk'], src, env)
        print('Built UPSTREAM Chromium only. Relay integration is not yet installed.')
    else:
        launcher = src / 'out' / ('NetworkRelay-' + options.cpu) / 'bin' / 'chrome_public_apk'
        if not launcher.exists():
            raise RuntimeError('Build the selected CPU target first.')
        run([str(launcher), 'install'], src, env)
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print('Interrupted. Do not start a second fetch until child download processes have exited.', file=sys.stderr)
        sys.exit(130)
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError, subprocess.TimeoutExpired, KeyError) as exc:
        print('ERROR:', exc, file=sys.stderr)
        sys.exit(1)
