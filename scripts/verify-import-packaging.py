#!/usr/bin/env python3
"""Check reflected ZIP handlers, usable Python contents and the bundled extractor."""
import argparse
import hashlib
import io
import re
import ssl
import zipfile
from pathlib import Path

EXTRA_FIELDS = (
    'AsiExtraField', 'X5455_ExtendedTimestamp', 'X7875_NewUnix', 'JarMarker',
    'UnicodePathExtraField', 'UnicodeCommentExtraField', 'Zip64ExtendedInformationExtraField',
    'X000A_NTFS', 'X0014_X509Certificates', 'X0015_CertificateIdForFile',
    'X0016_CertificateIdForCentralDirectory', 'X0017_StrongEncryptionHeader',
    'X0019_EncryptionRecipientCertificateList',
)
ELF_MACHINES = {'arm64-v8a': 183, 'x86_64': 62}
PLAYBACK_EXTRACTOR_SHA256 = 'e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256'
PYTHON_SUPPORT = 'usr/lib/libandroid-support.so'
PYTHON_LIBRARY = 'usr/lib/libpython3.12.so.1.0'
PYTHON_OS = 'usr/lib/python3.12/os.py'
PYTHON_CERTIFICATES = 'usr/etc/tls/cert.pem'
NATIVE_SUPPORT = 'libandroid-support.so'


def verify_mapping(text):
    sections = {}
    current = None
    for line in text.splitlines():
        match = re.fullmatch(r'(\S+) -> (\S+):', line)
        if match:
            current = match.group(1)
            sections[current] = [match.group(2), []]
        elif current and line.startswith('    '):
            sections[current][1].append(line.strip())
    for name in EXTRA_FIELDS:
        original = 'org.apache.commons.compress.archivers.zip.' + name
        assert original in sections, f'Missing reflected ZIP handler: {original}'
        renamed, members = sections[original]
        assert not renamed.startswith('R8$$REMOVED$$'), f'ZIP handler was removed: {original}'
        assert any(re.search(r'\bvoid <init>\(\)', entry) for entry in members), \
            f'Reflected no-arg constructor was removed: {original}'


def verify_elf(data, abi, label):
    assert len(data) >= 64 and data[:4] == b'\x7fELF', f'Invalid ELF binary: {label}'
    assert data[4:7] == b'\x02\x01\x01', f'Expected 64-bit little-endian ELF: {label}'
    machine = int.from_bytes(data[18:20], 'little')
    assert machine == ELF_MACHINES[abi], f'Wrong ELF ABI for {label}: expected {abi}, machine {machine}'


def verify_python_bundle(data, abi):
    """The outer libpython.zip.so name does not prove its extracted runtime is usable."""
    try:
        with zipfile.ZipFile(io.BytesIO(data)) as bundle:
            names = set(bundle.namelist())
            for name in (PYTHON_SUPPORT, PYTHON_LIBRARY, PYTHON_OS, PYTHON_CERTIFICATES):
                assert name in names, f'Missing Python runtime content: {name}'
            for name in (PYTHON_SUPPORT, PYTHON_LIBRARY):
                verify_elf(bundle.read(name), abi, name)
            source = bundle.read(PYTHON_OS)
            assert source.strip(), f'Empty Python standard library: {PYTHON_OS}'
            try:
                compile(source.decode('utf-8'), PYTHON_OS, 'exec')
            except (UnicodeDecodeError, SyntaxError, ValueError) as error:
                raise AssertionError(f'Invalid Python standard library: {PYTHON_OS}') from error
            try:
                certificate_file = bundle.read(PYTHON_CERTIFICATES).decode('utf-8')
                certificate_blocks = re.findall(
                    r'-----BEGIN CERTIFICATE-----\s+([A-Za-z0-9+/=\s]+?)\s+-----END CERTIFICATE-----',
                    certificate_file,
                )
                assert certificate_blocks, 'No PEM certificates found'
                certificates = '\n'.join(
                    '-----BEGIN CERTIFICATE-----\n' + block + '\n-----END CERTIFICATE-----'
                    for block in certificate_blocks
                )
                ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT).load_verify_locations(cadata=certificates)
            except (UnicodeDecodeError, ssl.SSLError, ValueError, AssertionError) as error:
                raise AssertionError(f'Invalid Python CA certificates: {PYTHON_CERTIFICATES}') from error
    except zipfile.BadZipFile as error:
        raise AssertionError(f'Invalid Python runtime ZIP: {error}') from error


def verify_apk(path, abi='arm64-v8a'):
    assert abi in ELF_MACHINES, f'Unsupported expected ABI: {abi}'
    # Python/FFmpeg are substantial; reject accidentally restoring several ABI copies.
    assert path.stat().st_size < 90 * 1024 * 1024, 'Phone APK exceeds 90 MiB; check bundled runtime ABIs'
    with zipfile.ZipFile(path) as apk:
        names = set(apk.namelist())
        abis = {name.split('/')[1] for name in names if name.startswith('lib/') and len(name.split('/')) >= 3}
        assert abis == {abi}, f'Unexpected release ABIs: {abis}; expected only {abi}'
        prefix = f'lib/{abi}/'
        for name in ('libpython.so', 'libpython.zip.so', 'libandroid-support.so',
                     'libqjs.so', 'libffmpeg.so', 'libffmpeg.zip.so'):
            assert prefix + name in names, f'Missing download engine: {name}'
        for name in ('libpython.so', NATIVE_SUPPORT):
            verify_elf(apk.read(prefix + name), abi, prefix + name)
        verify_python_bundle(apk.read(prefix + 'libpython.zip.so'), abi)
        # Release resource shrinking obfuscates compiled resource filenames (for example,
        # res/wV), while the resources table preserves the playback_extractor resource ID.
        # Verify by content so this check works against the actual optimized APK.
        extractor_entries = [name for name in names if name.startswith('res/')]
        assert any(hashlib.sha256(apk.read(name)).hexdigest() == PLAYBACK_EXTRACTOR_SHA256
                   for name in extractor_entries), \
            'Missing bundled playback extractor with the expected checksum'


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('apk', type=Path)
    parser.add_argument('--abi', choices=tuple(ELF_MACHINES), default='arm64-v8a')
    parser.add_argument('--mapping', type=Path, default=Path('app/build/outputs/mapping/release/mapping.txt'))
    args = parser.parse_args()
    verify_mapping(args.mapping.read_text())
    verify_apk(args.apk, args.abi)
    print(f'Import engine: ZIP constructors retained; {args.abi} Python contents and extractor verified; size limit passed')
