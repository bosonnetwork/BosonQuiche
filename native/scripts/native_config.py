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

"""Shared target definitions, pinned upstream source and binary baseline checks."""

from contextlib import contextmanager
from dataclasses import dataclass
import fcntl
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import struct
import subprocess
import sys
import tarfile
from typing import Optional
import urllib.request
import xml.etree.ElementTree as ET

if sys.version_info < (3, 9):
    raise SystemExit('Python 3.9 or later is required')

ROOT = Path(__file__).resolve().parents[2]
UPSTREAM = json.loads((ROOT / 'native/quiche.json').read_text())
TAG = UPSTREAM['tag']
ARCHIVE_SHA256 = UPSTREAM['archive_sha256']
ARCHIVE_URL = f'https://github.com/cloudflare/quiche/archive/refs/tags/{TAG}.tar.gz'
FEATURES = UPSTREAM['features']

POM_NS = {'m': 'http://maven.apache.org/POM/4.0.0'}


@dataclass(frozen=True)
class Target:
    platform: str
    rust: str
    classifier: str
    binary: str
    machine: str
    jni: str
    baseline: str
    android_abi: Optional[str] = None


def load_platforms():
    """Read the single platform matrix shared with CMake and Maven."""
    document = json.loads((ROOT / 'native/platforms.json').read_text())
    if document.get('schema') != 1 or not isinstance(document.get('targets'), list):
        raise ValueError('Unsupported native/platforms.json schema')
    targets = {}
    for spec in document['targets']:
        target = Target(spec['id'], spec['rust'], spec['classifier'], spec['library'],
                        spec['machine'], spec['jni'], spec['baseline'], spec.get('android_abi'))
        if target.platform in targets:
            raise ValueError('Duplicate platform in native/platforms.json: ' + target.platform)
        if (target.jni == 'android') != (target.android_abi is not None):
            raise ValueError('android_abi must be set exactly for Android targets')
        targets[target.platform] = target
    if not targets:
        raise ValueError('native/platforms.json defines no targets')
    return targets


TARGETS = load_platforms()


def target_id(value):
    system, arch = value.lower().replace('/', '-').split('-', 1)
    system = {'darwin': 'macos'}.get(system, system)
    arch = {'x86_64': 'amd64', 'aarch64': 'arm64'}.get(arch, arch)
    result = system + '-' + arch
    if result not in TARGETS:
        raise ValueError('Unsupported native target: ' + value)
    return result


def host_arch():
    arch = platform.machine().lower()
    arch = {'x86_64': 'amd64', 'aarch64': 'arm64'}.get(arch, arch)
    if arch not in ('amd64', 'arm64'):
        raise ValueError('Unsupported host architecture: ' + platform.machine())
    return arch


def host_target():
    return target_id(platform.system() + '-' + platform.machine())


def windows_image(pins):
    return pins['windows_image_prefix'] + host_arch()


def docker_cache_volume(target, image_arch):
    """Share downloads within a builder family, never across Linux architectures."""
    family = target.split('-')[0]
    if target not in TARGETS or family not in ('linux', 'windows') or image_arch not in ('arm64', 'amd64'):
        raise ValueError('Unsupported Docker cache target or architecture')
    return f'boson-quiche-{family}-cache-{image_arch}'


def output(*command, env=None):
    return subprocess.check_output(command, text=True, env=env, stderr=subprocess.STDOUT)


def digest(path):
    value = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(block)
    return value.hexdigest()


def write_if_changed(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    if not path.exists() or path.read_text() != text:
        path.write_text(text, encoding='ascii')


@contextmanager
def build_lock(path):
    """Serialize a target's cache and staging operations across build processes."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('a') as stream:
        fcntl.flock(stream, fcntl.LOCK_EX)
        try:
            yield
        finally:
            fcntl.flock(stream, fcntl.LOCK_UN)


def clean_environment():
    # SDK and compiler settings are selected by the target, not inherited from
    # the shell that launched a cross-build.
    prefixes = ('CMAKE_', 'CARGO_TARGET_', 'CC_', 'CXX_', 'AR_', 'BINDGEN_')
    exact = {'SDKROOT', 'MACOSX_DEPLOYMENT_TARGET', 'IPHONEOS_DEPLOYMENT_TARGET',
             'CC', 'CXX', 'AR', 'CFLAGS', 'CXXFLAGS', 'CPPFLAGS', 'LDFLAGS',
             'RUSTFLAGS', 'CARGO_ENCODED_RUSTFLAGS', 'LIBCLANG_PATH',
             'CARGO_BUILD_TARGET', 'CPATH', 'LIBRARY_PATH', 'C_INCLUDE_PATH',
             'CPLUS_INCLUDE_PATH'}
    return {key: value for key, value in os.environ.items()
            if key not in exact and not key.startswith(prefixes)}


def pom_metadata():
    """Return (binding_version, binding_abi) from root pom.xml."""
    pom = ET.parse(ROOT / 'pom.xml').getroot()
    if pom.findtext('m:properties/m:quiche.version', namespaces=POM_NS) != TAG:
        raise ValueError('Maven quiche.version differs from native/quiche.json')
    version = pom.findtext('m:version', namespaces=POM_NS)
    abi = pom.findtext('m:properties/m:quiche.binding.abi', namespaces=POM_NS)
    if not version or not abi or not abi.isdigit() or int(abi) < 1:
        raise ValueError('Invalid version or quiche.binding.abi in pom.xml')
    return version, int(abi)


def download_verified(url, destination, expected):
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        if digest(destination) != expected:
            raise ValueError('Cached download checksum mismatch: ' + str(destination))
        return
    temporary = destination.with_suffix(destination.suffix + '.part')
    try:
        with urllib.request.urlopen(url, timeout=60) as response, temporary.open('wb') as stream:
            shutil.copyfileobj(response, stream)
        if digest(temporary) != expected:
            raise ValueError('Downloaded file checksum mismatch: ' + url)
        temporary.replace(destination)
    finally:
        temporary.unlink(missing_ok=True)


def extract_source(archive, destination):
    """Extract regular files and materialize safe in-tree links only."""
    destination = destination.resolve()
    with tarfile.open(archive) as package:
        regular, links = [], []
        for member in package.getmembers():
            if not (destination / member.name).resolve().is_relative_to(destination):
                raise ValueError('Unsafe upstream archive member: ' + member.name)
            if member.isfile() or member.isdir():
                regular.append(member)
            elif member.issym() or member.islnk():
                links.append(member)
            else:
                raise ValueError('Unsupported upstream archive member: ' + member.name)
        package.extractall(destination, members=regular)
        for member in links:
            path = destination / member.name
            linked = ((path.parent if member.issym() else destination) / member.linkname).resolve()
            if not linked.is_relative_to(destination):
                raise ValueError('Unsafe upstream archive link: ' + member.name)
            if linked.is_file():
                path.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(linked, path)


def prepare_source(supplied=''):
    if supplied:
        source = Path(supplied).resolve()
    else:
        archive = ROOT / f'.build/downloads/quiche-{TAG}.tar.gz'
        download_verified(ARCHIVE_URL, archive, ARCHIVE_SHA256)
        source = ROOT / f'.build/sources/quiche-{TAG}'
        if not source.exists():
            temporary = ROOT / '.build/sources/extracting'
            if temporary.exists():
                shutil.rmtree(temporary)
            extract_source(archive, temporary)
            source.parent.mkdir(parents=True, exist_ok=True)
            (temporary / f'quiche-{TAG}').replace(source)
            shutil.rmtree(temporary)
    if not (source / 'quiche/include/quiche.h').is_file():
        raise ValueError('--source must point to a quiche source checkout')
    if digest(source / 'quiche/include/quiche.h') != UPSTREAM['header_sha256']:
        raise ValueError('Source header differs from native/quiche.json')
    return source


def check_windows_imports(imports, target):
    """Ensure Windows DLLs link the CRT statically and do not pull dynamic runtime DLLs."""
    normalized = sorted({name.lower() for name in imports})
    if 'kernel32.dll' not in normalized:
        raise ValueError('Windows DLL import table is missing kernel32.dll: ' + target)
    forbidden = (
        'vcruntime', 'msvcp', 'msvcr', 'ucrtbase', 'concrt', 'mfc', 'vcomp',
        'api-ms-win-crt-', 'libssl', 'libcrypto', 'quiche',
    )
    bad = [name for name in normalized if name.startswith(forbidden)]
    if bad:
        raise ValueError('Windows DLL imports forbidden dynamic runtime libraries ('
                         + ', '.join(bad) + '): ' + target)
    return normalized


def check_binary_baseline(binary, target):
    """Verify binary architecture and platform baseline (glibc 2.28, macOS 11, Android 16K, Windows 10)."""
    data = Path(binary).read_bytes()
    if target.startswith(('linux-', 'android-')):
        if len(data) < 64 or data[:4] != b'\x7fELF' or data[4] != 2 or data[5] != 1:
            raise ValueError('Invalid ELF64 binary: ' + target)
        machine = struct.unpack_from('<H', data, 18)[0]
        expected_machine = 62 if target == 'linux-amd64' else 183
        if machine != expected_machine:
            raise ValueError('Unexpected ELF machine: ' + target)
        phoff = struct.unpack_from('<Q', data, 32)[0]
        phentsize, phnum = struct.unpack_from('<HH', data, 54)
        shoff = struct.unpack_from('<Q', data, 40)[0]
        shentsize, shnum = struct.unpack_from('<HH', data, 58)
        loads = []
        for i in range(phnum):
            p_type, _, _, _, _, _, _, p_align = struct.unpack_from('<IIQQQQQQ', data, phoff + i * phentsize)
            if p_type == 1:
                loads.append(p_align)
        if not loads:
            raise ValueError('ELF binary has no PT_LOAD segments: ' + target)
        if target == 'android-arm64':
            if min(loads) < 16384:
                raise ValueError('Android library is not 16 KB page aligned')
            return
        # Linux: check DT_NEEDED (no dynamic libstdc++/libgcc_s) and max GLIBC version <= 2.28.
        sections = [struct.unpack_from('<IIQQQQIIQQ', data, shoff + i * shentsize) for i in range(shnum)]
        for s_type, _, _, _, s_off, s_size, s_link, _, _, s_entsize in sections:
            if s_type == 6:  # SHT_DYNAMIC
                str_off, str_size = sections[s_link][4], sections[s_link][5]
                strtab = data[str_off:str_off + str_size]
                for pos in range(s_off, s_off + s_size, s_entsize or 16):
                    tag, val = struct.unpack_from('<qQ', data, pos)
                    if tag == 0:
                        break
                    if tag == 1:  # DT_NEEDED
                        end = strtab.find(b'\0', val)
                        needed = strtab[val:end].decode('ascii', errors='replace')
                        if needed.startswith(('libstdc++.so', 'libgcc_s.so')):
                            raise ValueError('Linux library dynamically links ' + needed + ': ' + target)
            elif s_type == 0x6FFFFFFE:  # SHT_GNU_VERNEED
                str_off, str_size = sections[s_link][4], sections[s_link][5]
                strtab = data[str_off:str_off + str_size]
                cursor = s_off
                while cursor + 16 <= s_off + s_size:
                    _, cnt, _, aux, nxt = struct.unpack_from('<HHIII', data, cursor)
                    aux_pos = cursor + aux
                    for _ in range(cnt):
                        _, _, _, vna_name, vna_next = struct.unpack_from('<IHHII', data, aux_pos)
                        end = strtab.find(b'\0', vna_name)
                        name = strtab[vna_name:end].decode('ascii', errors='replace')
                        match = re.fullmatch(r'GLIBC_(\d+)\.(\d+)(?:\.(\d+))?', name)
                        if match:
                            ver = tuple(int(p) for p in match.groups() if p is not None)
                            if ver > (2, 28):
                                raise ValueError('Linux library exceeds glibc 2.28 (' + name + '): ' + target)
                        if vna_next == 0:
                            break
                        aux_pos += vna_next
                    if nxt == 0:
                        break
                    cursor += nxt
    elif target == 'macos-arm64':
        if len(data) < 32 or data[:4] != b'\xcf\xfa\xed\xfe':
            raise ValueError('Invalid Mach-O 64-bit binary')
        if struct.unpack_from('<I', data, 4)[0] != 0x0100000C:
            raise ValueError('Unexpected Mach-O architecture')
        ncmds = struct.unpack_from('<I', data, 16)[0]
        offset = 32
        minimums = []
        for _ in range(ncmds):
            cmd, size = struct.unpack_from('<II', data, offset)
            if cmd == 0x32:  # LC_BUILD_VERSION
                minimums.append(struct.unpack_from('<I', data, offset + 12)[0])
            elif cmd == 0x24:  # LC_VERSION_MIN_MACOSX
                minimums.append(struct.unpack_from('<I', data, offset + 8)[0])
            offset += size
        if not minimums or max(minimums) > 0x000B0000:
            raise ValueError('Native library exceeds the macOS 11.0 baseline')
    elif target.startswith('windows-'):
        if len(data) < 64 or data[:2] != b'MZ':
            raise ValueError('Invalid PE binary: ' + target)
        pe = struct.unpack_from('<I', data, 60)[0]
        if pe + 24 > len(data) or data[pe:pe + 4] != b'PE\0\0':
            raise ValueError('Invalid PE header: ' + target)
        machine, section_count = struct.unpack_from('<HH', data, pe + 4)
        expected_machine = 0x8664 if target == 'windows-amd64' else 0xAA64
        if machine != expected_machine:
            raise ValueError('Unexpected PE machine: ' + target)
        opt_size = struct.unpack_from('<H', data, pe + 20)[0]
        opt = pe + 24
        if opt_size < 128 or opt + opt_size > len(data) or struct.unpack_from('<H', data, opt)[0] != 0x020B:
            raise ValueError('Expected PE32+ binary: ' + target)
        os_ver = struct.unpack_from('<HH', data, opt + 40)
        sub_ver = struct.unpack_from('<HH', data, opt + 48)
        if os_ver > (10, 0) or sub_ver > (10, 0):
            raise ValueError('Windows binary exceeds the Windows 10 baseline: ' + target)
        rva_count = struct.unpack_from('<I', data, opt + 108)[0]
        import_rva, import_size = struct.unpack_from('<II', data, opt + 120)
        if rva_count < 2 or import_rva == 0 or import_size < 20:
            raise ValueError('PE binary is missing import directory: ' + target)
        sec_base = opt + opt_size
        sections = [struct.unpack_from('<IIII', data, sec_base + i * 40 + 8) for i in range(section_count)]

        def rva_to_offset(rva):
            for vsize, vaddr, raw_size, raw_ptr in sections:
                if vaddr <= rva < vaddr + max(vsize, raw_size) and (rva - vaddr) < raw_size:
                    return raw_ptr + (rva - vaddr)
            return None

        cursor = rva_to_offset(import_rva)
        if cursor is None:
            raise ValueError('Unmapped PE import directory: ' + target)
        imports = []
        while cursor + 20 <= len(data):
            ilt, ts, fwd, name_rva, iat = struct.unpack_from('<IIIII', data, cursor)
            if ilt == 0 and ts == 0 and fwd == 0 and name_rva == 0 and iat == 0:
                break
            name_off = rva_to_offset(name_rva)
            if name_off is None:
                raise ValueError('Unmapped PE import DLL name: ' + target)
            end = data.find(b'\0', name_off)
            imports.append(data[name_off:end].decode('ascii'))
            cursor += 20
        check_windows_imports(imports, target)
