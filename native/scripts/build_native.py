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

"""Cross-build JNI libraries via CMake (locally or in Docker) into .build/staged/."""

import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys

import buildlog
import native_config as config
import native_toolchains as toolchains
from native_config import ROOT, TARGETS, digest, output


def execute(*command, env=None, cwd=None):
    buildlog.command(command)
    subprocess.run(list(map(str, command)), env=env, cwd=cwd, check=True)


def preset_for(target):
    return 'host-' + target if target.startswith(('macos-', 'linux-')) else target


def docker_target_image(target, pins, linux_docker):
    """Return (image_name, image_arch) when this target runs in Docker, else None."""
    if target.startswith('windows-'):
        arch = config.host_arch()
        return pins['windows_image_prefix'] + arch, arch
    if target.startswith('linux-') and (linux_docker or platform.system() != 'Linux'):
        arch = 'amd64' if target == 'linux-amd64' else 'arm64'
        return pins['linux_image_prefix'] + arch, arch
    return None


def jni_headers(target, pins):
    if TARGETS[target].jni == 'android':
        host_tag = 'darwin-x86_64' if platform.system() == 'Darwin' else 'linux-x86_64'
        return toolchains.ndk_path(pins) / 'toolchains/llvm/prebuilt' / host_tag / 'sysroot/usr/include'
    home = os.environ.get('JAVA_HOME')
    if not home and platform.system() == 'Darwin':
        home = output('/usr/libexec/java_home').strip()
    if not home:
        javac = shutil.which('javac')
        if javac:
            home = str(Path(javac).resolve().parents[1])
    if not home:
        raise ValueError('A JDK is required for JNI compilation; set JAVA_HOME')
    return Path(home).resolve() / 'include'


def llvm_tools():
    host = re.search(r'^host: (.+)$', output('rustc', '-vV'), re.M)[1]
    return Path(output('rustc', '--print', 'sysroot').strip()) / 'lib/rustlib' / host / 'bin'


def expected_jni_exports():
    declarations = (ROOT / 'api/src/main/java/io/bosonnetwork/quiche/Native.java').read_text()
    return {'JNI_OnLoad', 'JNI_OnUnload'} | {
        'Java_io_bosonnetwork_quiche_Native_' + name
        for name in re.findall(r'static native \S+ (\w+)\(', declarations)
    }


def verify_binary(binary, target, version):
    """Check exported JNI symbols, embedded binding version, and platform baseline."""
    expected = expected_jni_exports()
    if target == 'macos-arm64':
        exports = output('nm', '-gU', str(binary))
        actual = set(re.findall(r'\b_([A-Za-z0-9_]+)\s*$', exports, re.M))
    elif target.startswith('windows-'):
        exports = output(str(llvm_tools() / 'llvm-readobj'), '--coff-exports', str(binary))
        actual = set(re.findall(r'^\s*Name:\s*([A-Za-z0-9_]+)\s*$', exports, re.M))
    else:
        exports = output(str(llvm_tools() / 'llvm-nm'), '--dynamic', '--defined-only', '--extern-only', str(binary))
        actual = set(re.findall(r'\b([A-Za-z0-9_]+)(?:@@[^\s]+)?\s*$', exports, re.M))
    if actual != expected:
        missing = sorted(expected - actual)
        extra = sorted(actual - expected)
        raise ValueError(f'JNI export mismatch for {target}: missing={missing}, extra={extra}')
    if (version + '\0').encode('ascii') not in Path(binary).read_bytes():
        raise ValueError('Native binary is missing binding version ' + version + ': ' + target)
    config.check_binary_baseline(binary, target)


def build_environment(target, pins, cache, container):
    if container:
        cargo = cache / 'cargo-home'
        cargo.mkdir(parents=True, exist_ok=True)
        return dict(os.environ, CARGO_HOME=str(cargo))
    env = config.clean_environment()
    cargo = cache / ('cargo-home-macos' if platform.system() == 'Darwin' else 'cargo-home')
    cargo.mkdir(parents=True, exist_ok=True)
    env['CARGO_HOME'] = str(cargo)
    if target.startswith('linux-'):
        env.update(CC='gcc', CXX='g++', LIBCLANG_PATH='/usr/lib64')
    elif target == 'android-arm64':
        ndk = toolchains.ndk_path(pins)
        host_tag = 'darwin-x86_64' if platform.system() == 'Darwin' else 'linux-x86_64'
        tools = ndk / 'toolchains/llvm/prebuilt' / host_tag / 'bin'
        api = str(pins['android']['api'])
        clang = tools / ('aarch64-linux-android' + api + '-clang')
        env.update(
            ANDROID_NDK_HOME=str(ndk),
            CC_aarch64_linux_android=str(clang),
            CXX_aarch64_linux_android=str(clang) + '++',
            AR_aarch64_linux_android=str(tools / 'llvm-ar'),
            CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=str(clang),
            BINDGEN_EXTRA_CLANG_ARGS='--target=aarch64-linux-android' + api,
            LIBCLANG_PATH=str(tools.parent / 'lib'),
        )
    return env


def run_cmake(target, source, work, version, abi, pins, cache, env, test_natives):
    spec = TARGETS[target]
    build = work / 'cmake'
    install = work / 'install'
    command = ['cmake', '--preset', preset_for(target), '-B', str(build),
               '-DCMAKE_INSTALL_PREFIX=' + str(install),
               '-DQUICHE_SOURCE=' + str(source),
               '-DJNI_INCLUDE=' + str(jni_headers(target, pins)),
               '-DBOSON_BINDING_ABI=' + str(abi),
               '-DBOSON_BINDING_VERSION=' + version,
               '-DBOSON_TEST_NATIVES=' + ('ON' if test_natives else 'OFF')]
    if target.startswith('windows-'):
        toolchain = toolchains.prepare_windows_toolchain(target, pins, cache, work, env)
        env['BOSON_WINDOWS_TOOLCHAIN'] = str(toolchain)
        command += ['-DBOSON_CARGO_SUBCOMMAND=xwin']
    execute(*command, env=env, cwd=ROOT / 'native')
    execute('cmake', '--build', str(build), '--parallel', '4', env=env, cwd=ROOT / 'native')
    shutil.rmtree(install, ignore_errors=True)
    execute('cmake', '--install', str(build), env=env)
    binary = install / 'native' / spec.classifier / spec.binary
    if not binary.is_file():
        raise ValueError('CMake did not install ' + spec.binary + ' for ' + target)
    verify_binary(binary, target, version)
    return install


def build_in_container(target, version, abi, pins, test_natives,
                       destination=Path('/output'), source=Path('/source'), cache=Path('/cache')):
    work = cache / 'build' / target
    with config.build_lock(cache / 'locks' / (target + '.lock')):
        work.mkdir(parents=True, exist_ok=True)
        env = build_environment(target, pins, cache, container=True)
        install = run_cmake(target, source, work, version, abi, pins, cache, env, test_natives)
        out_install = destination / 'install'
        shutil.rmtree(out_install, ignore_errors=True)
        shutil.copytree(install, out_install)


def run_container(target, source, work, image, image_arch, version, abi, test_natives):
    volume = config.docker_cache_volume(target, image_arch)
    mounts = [(source, '/source', True), (work, '/output', False),
              (ROOT / 'native', '/project/native', True),
              (ROOT / 'LICENSE', '/project/LICENSE', True),
              (ROOT / 'api/src/main/java/io/bosonnetwork/quiche/Native.java',
               '/project/api/src/main/java/io/bosonnetwork/quiche/Native.java', True)]
    command = ['docker', 'run', '--rm', '--platform', 'linux/' + image_arch,
               '--mount', f'type=volume,source={volume},target=/cache']
    for path, destination, readonly in mounts:
        command += ['--mount', f'type=bind,source={path},target={destination}' + (',readonly' if readonly else '')]
    command += [image, 'python3', '/project/native/scripts/build_native.py',
                '--inside', '--target', target,
                '--version', version, '--abi', str(abi)]
    if test_natives:
        command.append('--test-natives')
    execute(*command)
    return work / 'install'


def stage_install(target, install, test_natives):
    """Stage built library (and optional host test fixtures) into .build/staged/."""
    spec = TARGETS[target]
    staged = ROOT / '.build/staged'
    src_dir = install / 'native' / spec.classifier
    if spec.jni == 'android':
        dest = staged / 'android' / spec.android_abi
        dest.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src_dir / spec.binary, dest / spec.binary)
        if (src_dir / 'build-info.json').is_file():
            shutil.copyfile(src_dir / 'build-info.json', staged / 'android/build-info.json')
        staged_binary = dest / spec.binary
    else:
        dest = staged / 'native' / spec.classifier
        dest.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src_dir / spec.binary, dest / spec.binary)
        if (src_dir / 'build-info.json').is_file():
            shutil.copyfile(src_dir / 'build-info.json', dest / 'build-info.json')
        staged_binary = dest / spec.binary
    if test_natives and (install / 'test-libraries').is_dir():
        fixtures = staged / 'test-libraries'
        shutil.rmtree(fixtures, ignore_errors=True)
        shutil.copytree(install / 'test-libraries', fixtures)
    return staged_binary


def update_lock(source):
    work = ROOT / '.build/lock-refresh'
    driver = toolchains.prepare_driver(source, work, ROOT / 'native/Cargo.lock')
    env = config.clean_environment()
    env['CARGO_HOME'] = str(ROOT / '.build/cache' /
                            ('cargo-home-macos' if platform.system() == 'Darwin' else 'cargo-home'))
    execute('cargo', 'generate-lockfile', '--manifest-path', str(driver / 'Cargo.toml'), env=env)
    shutil.copyfile(driver / 'Cargo.lock', ROOT / 'native/Cargo.lock')
    buildlog.done('updated native/Cargo.lock')


def update_notices():
    work = ROOT / '.build/notices'
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    source = config.prepare_source('')
    driver = toolchains.prepare_driver(source, work, ROOT / 'native/Cargo.lock')
    env = config.clean_environment()
    env['CARGO_HOME'] = str(ROOT / '.build/cache' /
                            ('cargo-home-macos' if platform.system() == 'Darwin' else 'cargo-home'))
    cargo_home = Path(env['CARGO_HOME'])
    merged = {}
    for target, spec in sorted(TARGETS.items()):
        directory = work / target
        directory.mkdir(parents=True, exist_ok=True)
        records = toolchains.collect_licenses(driver, source, directory, cargo_home,
                                              spec.rust, env, offline=False)
        for record in records:
            files = merged.setdefault((record['package'], record['version']), {})
            for relative in record['notices']:
                files.setdefault(relative, work / target / 'licenses' / relative)
    destination = ROOT / 'native/notices'
    if destination.exists():
        shutil.rmtree(destination)
    destination.mkdir(parents=True)
    packages = []
    for (name, version), files in sorted(merged.items()):
        for relative, origin in sorted(files.items()):
            target = destination / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(origin, target)
        packages.append({'package': name, 'version': version, 'notices': sorted(files)})
    document = {'schema': 1, 'cargo_lock_sha256': digest(ROOT / 'native/Cargo.lock'),
                'targets': sorted(TARGETS), 'packages': packages}
    (destination / 'notices.json').write_text(json.dumps(document, indent=2, sort_keys=True) + '\n')
    buildlog.done('wrote ' + str(len(packages)) + ' package notices to ' + buildlog.rel(destination))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', default='', help='Optional local quiche source directory.')
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument('--target', type=config.target_id, choices=TARGETS)
    selection.add_argument('--all', action='store_true', help='Build all six targets.')
    parser.add_argument('--linux-docker', action='store_true',
                        help='Use the glibc 2.28 Docker builders for Linux targets, even on Linux.')
    parser.add_argument('--test-natives', action='store_true',
                        help='Also build and stage the isolated loader test fixtures.')
    parser.add_argument('--update-lock', action='store_true',
                        help='Regenerate native/Cargo.lock from the pinned quiche source.')
    parser.add_argument('--update-notices', action='store_true',
                        help='Regenerate committed third-party notices under native/notices/.')
    parser.add_argument('--inside', action='store_true', help=argparse.SUPPRESS)
    parser.add_argument('--version', default='', help=argparse.SUPPRESS)
    parser.add_argument('--abi', type=int, default=0, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    pins = json.loads((ROOT / 'native/toolchains.json').read_text())

    if args.update_notices:
        update_notices()
        return 0
    if args.inside:
        build_in_container(args.target, args.version, args.abi, pins, args.test_natives)
        return 0

    source = config.prepare_source(args.source)
    if args.update_lock:
        update_lock(source)
        return 0

    version, abi = config.pom_metadata()
    if not args.target and not args.all:
        args.target = config.host_target()
    targets = list(TARGETS) if args.all else [args.target]
    use_linux_docker = args.linux_docker or args.all
    try:
        current_host = config.host_target()
    except ValueError:
        current_host = None

    for target in targets:
        buildlog.step(target)
        # Stage loader test fixtures for the host target under --all so
        # `mvn -Pdistribution verify/install/deploy` runs the full JNI suite.
        with_fixtures = args.test_natives or (args.all and target == current_host)
        with config.build_lock(ROOT / '.build/locks' / (target + '.lock')):
            work = ROOT / '.build/native' / target
            work.mkdir(parents=True, exist_ok=True)
            docker = docker_target_image(target, pins, use_linux_docker)
            if docker:
                image, image_arch = docker
                install = run_container(target, source, work, image, image_arch,
                                        version, abi, with_fixtures)
            else:
                env = build_environment(target, pins, ROOT / '.build/cache', container=False)
                install = run_cmake(target, source, work, version, abi, pins,
                                    ROOT / '.build/cache', env, with_fixtures)
            staged = stage_install(target, install, with_fixtures)
            buildlog.done(target + ' -> ' + buildlog.rel(staged))
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as error:
        buildlog.fail('native build failed: ' + str(error))
        sys.exit(1)
