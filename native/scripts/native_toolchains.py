#!/usr/bin/env python3

# Copyright (c) 2026 bosonnetwork.io
#
# Permission is hereby granted, free of charge, to any person obtaining a copy
# of this software and associated documentation files (the "Software"), to deal
# in the Software without restriction, including without limitation the rights
# to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
# copies of the Software, and to permit persons to whom the Software is
# furnished to do so, subject to the following conditions:
#
# The above copyright notice and this permission notice shall be included in all
# copies or substantial portions of the Software.
#
# THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
# IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
# FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
# AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
# LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
# OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
# SOFTWARE.

"""Toolchain discovery and Windows xwin provisioning helpers."""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess

import buildlog
import native_config as config
from native_config import FEATURES, TARGETS, output


def revision_parts(text):
    return tuple(int(item) for item in re.findall(r'\d+', text))


def ndk_revision(directory):
    properties = Path(directory) / 'source.properties'
    if not properties.is_file():
        return None
    value = re.search(r'Pkg.Revision\s*=\s*(\S+)', properties.read_text(), re.M)
    return value[1] if value else None


def ndk_candidates(pins):
    """Yield NDK installs in preference order; the build never installs one."""
    for name in ('ANDROID_NDK_HOME', 'ANDROID_NDK_ROOT'):
        value = os.environ.get(name)
        if value:
            yield Path(value).expanduser(), name
    pinned = pins['android']['minimum_revision']
    roots = [os.environ.get('ANDROID_HOME'), os.environ.get('ANDROID_SDK_ROOT'),
             Path.home() / 'Library/Android/sdk', Path.home() / 'Android/Sdk']
    for root in roots:
        if not root:
            continue
        directory = Path(root).expanduser() / 'ndk'
        if not directory.is_dir():
            continue
        installs = sorted((entry for entry in directory.iterdir() if entry.is_dir()),
                          key=lambda entry: revision_parts(ndk_revision(entry) or '0'),
                          reverse=True)
        installs.sort(key=lambda entry: ndk_revision(entry) != pinned)
        for entry in installs:
            yield entry, 'sdk-manager'


def find_ndk(pins):
    """Return the NDK to build with, or the explicit one even if older than minimum."""
    minimum = pins['android']['minimum_revision']
    for path, source in ndk_candidates(pins):
        revision = ndk_revision(path)
        if revision is None:
            continue
        entry = {'path': path, 'source': source, 'revision': revision,
                 'minimum': minimum, 'ok': revision_parts(revision) >= revision_parts(minimum)}
        if entry['ok'] or source.startswith('ANDROID_NDK_'):
            return entry
    return None


def ndk_path(pins):
    """Return the selected Android NDK path."""
    entry = find_ndk(pins)
    if entry is None:
        raise ValueError(
            'No Android NDK found; set ANDROID_NDK_HOME or run '
            'scripts/check_toolchain.py --mode cross-build')
    return entry['path']


def rust_version_supported(compiler, minimum):
    """Accept the installed compiler when it meets the upstream minimum."""
    version = re.match(r'^rustc (\d+)\.(\d+)\.(\d+)(?:[-+]\S+)?(?:\s|$)', compiler)
    return version is not None and tuple(map(int, version.groups())) >= tuple(map(int, minimum.split('.')))


def prepare_windows_sdk(sdk, pins, env, work):
    """Let cargo-xwin populate its MSVC SDK cache."""
    env.update(XWIN_CACHE_DIR=str(sdk), XWIN_SDK_VERSION=pins['windows_sdk'],
               XWIN_CRT_VERSION=pins['windows_crt_component'])
    log_path = work / 'windows-sdk.log'
    buildlog.step('preparing the Windows SDK (' + pins['windows_sdk'] + ')')
    with log_path.open('w') as log:
        result = subprocess.run(['cargo', 'xwin', 'cache', 'xwin'], env=env,
                                stdout=log, stderr=subprocess.STDOUT)
    if result.returncode:
        buildlog.tail(log_path, 45)
        raise RuntimeError('Windows SDK setup failed; inspect ' + str(log_path))


def bootstrap_windows_toolchain(target, work, env, toolchain):
    """Materialize cargo-xwin's clang-cl CMake toolchain file without building quiche."""
    if toolchain.is_file():
        return
    bootstrap = work / 'xwin-bootstrap'
    bootstrap.mkdir(parents=True, exist_ok=True)
    config.write_if_changed(
        bootstrap / 'Cargo.toml',
        '[package]\nname = "boson-xwin-bootstrap"\nversion = "0.1.0"\nedition = "2021"\n'
        '[workspace]\n[lib]\npath = "lib.rs"\n',
    )
    config.write_if_changed(bootstrap / 'lib.rs', '')
    build_env = dict(env, CARGO_TARGET_DIR=str(bootstrap / 'target'))
    buildlog.step('generating the cargo-xwin CMake toolchain file')
    subprocess.run(
        ['cargo', 'xwin', 'check', '--offline', '--target', TARGETS[target].rust,
         '--manifest-path', str(bootstrap / 'Cargo.toml')],
        env=build_env, check=True,
    )


def prepare_windows_toolchain(target, pins, cache, work, env):
    """Provision the MSVC SDK and CMake toolchain file through cargo-xwin."""
    sdk = cache / ('xwin-llvm20-sdk' + pins['windows_sdk'])
    sdk.mkdir(parents=True, exist_ok=True)
    link = sdk / 'clang-cl'
    try:
        link.symlink_to(shutil.which('clang'))
    except FileExistsError:
        if not link.exists():
            raise RuntimeError('Stale compiler symlink in ' + str(sdk))
    env.update(LIBCLANG_PATH='/usr/lib/llvm-20/lib',
               RUSTFLAGS='-C target-feature=+crt-static -C link-arg=/DEBUG:NONE',
               PATH=str(sdk) + os.pathsep + env['PATH'])
    prepare_windows_sdk(sdk, pins, env, work)
    triple = TARGETS[target].rust
    toolchain = sdk / 'cmake/clang-cl' / (triple + '-toolchain.cmake')
    bootstrap_windows_toolchain(target, work, env, toolchain)
    if not toolchain.is_file():
        raise RuntimeError('cargo xwin did not provide ' + str(toolchain))
    return toolchain


def prepare_driver(source, work, lock):
    """Materialize a temporary driver crate for --update-lock and --update-notices."""
    driver = work / 'driver'
    (driver / 'src').mkdir(parents=True, exist_ok=True)
    manifest = ('[package]\nname = "boson-quiche-build"\nversion = "0.1.0"\nedition = "2021"\n'
                '[workspace]\n[lib]\ncrate-type = ["staticlib"]\n[dependencies]\n'
                'quiche = { path = ' + json.dumps(str(source / 'quiche')) +
                ', features = ' + json.dumps(FEATURES) + ' }\n[profile.release]\ndebug = false\n')
    config.write_if_changed(driver / 'Cargo.toml', manifest)
    config.write_if_changed(driver / 'src/lib.rs', 'pub use quiche::*;\n')
    config.write_if_changed(driver / 'Cargo.lock', lock.read_text())
    return driver


def collect_licenses(driver, source, work, cargo_home, triple, env, offline=True):
    """Collect notices from the resolved normal/build dependency graph."""
    command = ['cargo', 'tree', '--locked']
    if offline:
        command.append('--offline')
    command += ['--manifest-path', str(driver / 'Cargo.toml'), '--target', triple,
                '--edges', 'normal,build', '--prefix', 'none', '--format', '{p}']
    tree = output(*command, env=env)
    packages = sorted(set(re.findall(r'^([\w-]+) v([\d.]+[^\s]*)', tree, re.M)))
    destination = work / 'licenses'
    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir()
    records = []
    for name, version in packages:
        if name == 'boson-quiche-build':
            continue
        directories = list(cargo_home.glob(f'registry/src/*/{name}-{version}'))
        if name in ('quiche', 'octets', 'qlog'):
            directories.append(source / name)
        notices = []
        for directory in directories:
            for path in sorted(directory.iterdir()):
                if path.is_file() and path.name.upper().startswith(('LICENSE', 'COPYING', 'NOTICE')):
                    target = destination / f'{name}-{version}' / path.name
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(path, target)
                    notices.append(target.relative_to(destination).as_posix())
            if name == 'boring-sys':
                target = destination / 'BoringSSL/LICENSE'
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(directory / 'deps/boringssl/LICENSE', target)
                notices.append('BoringSSL/LICENSE')
        if not notices:
            raise RuntimeError('No license notice found for resolved dependency ' + name + '-' + version)
        records.append({'package': name, 'version': version, 'notices': sorted(set(notices))})
    return records
