#!/usr/bin/env python3
"""Exercise the release packaging guard with tiny synthetic APK/runtime ZIPs."""
import hashlib
import importlib.util
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

spec = importlib.util.spec_from_file_location('guard', Path(__file__).with_name('verify-import-packaging.py'))
guard = importlib.util.module_from_spec(spec)
spec.loader.exec_module(guard)

# Public self-signed test CA. No private key is retained or needed by these fixtures.
CERTIFICATE = b'''-----BEGIN CERTIFICATE-----
MIIBpDCCAUmgAwIBAgIUZzLlcDFqz1J7H4NR5dls0gns3D8wCgYIKoZIzj0EAwIw
JzElMCMGA1UEAwwcUGFja2FnaW5nIHJlZ3Jlc3Npb24gZml4dHVyZTAeFw0yNjEx
MzAyMDQwNTRaFw0zNjExMjcyMDQwNTRaMCcxJTAjBgNVBAMMHFBhY2thZ2luZyBy
ZWdyZXNzaW9uIGZpeHR1cmUwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQCm3aS
ffw2GC8vkjOPD/ZjUvey4w+hoXHmVuD5sq+SV047UqIZ3xkKsIgYWcb1ThC2hvmN
j84A9UH7zq3ktMvWo1MwUTAdBgNVHQ4EFgQUpblSqNmTE6dITHNswMOqN4W+yT4w
HwYDVR0jBBgwFoAUpblSqNmTE6dITHNswMOqN4W+yT4wDwYDVR0TAQH/BAUwAwEB
/zAKBggqhkjOPQQDAgNJADBGAiEA+IIC40YHTlns8y9eRLhz/giFmC9VbsQVbwx1
7IVivTUCIQD0VnMZ0v1InV0XtMKeAIEqOM+V0Qg+/RuZS2Wr6pMDCg==
-----END CERTIFICATE-----
'''
EXTRACTOR = b'tiny test extractor; the production checksum is never overridden by the CLI'


def elf(abi):
    header = bytearray(64)
    header[:7] = b'\x7fELF\x02\x01\x01'
    header[16:18] = (3).to_bytes(2, 'little')
    header[18:20] = guard.ELF_MACHINES[abi].to_bytes(2, 'little')
    header[20:24] = (1).to_bytes(4, 'little')
    header[52:54] = (64).to_bytes(2, 'little')
    return bytes(header)


def zipped(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return output.getvalue()


def runtime_entries(abi='arm64-v8a'):
    return {
        guard.PYTHON_SUPPORT: elf(abi),
        guard.PYTHON_LIBRARY: elf(abi),
        guard.PYTHON_OS: b'import sys\nname = "posix"\n',
        guard.PYTHON_CERTIFICATES: CERTIFICATE,
    }


class ImportPackagingTest(unittest.TestCase):
    def mapping(self, omit_constructor=None):
        return '\n'.join(
            'org.apache.commons.compress.archivers.zip.' + name + ' -> a' + str(index) + ':\n' +
            ('    void <init>() -> <init>' if name != omit_constructor else '    int getHeaderId() -> a')
            for index, name in enumerate(guard.EXTRA_FIELDS)
        )

    def apk_entries(self, abi='arm64-v8a'):
        entries = {f'lib/{abi}/{name}': elf(abi) for name in
                   ('libpython.so', 'libandroid-support.so', 'libqjs.so', 'libffmpeg.so')}
        entries[f'lib/{abi}/libpython.zip.so'] = zipped(runtime_entries(abi))
        entries[f'lib/{abi}/libffmpeg.zip.so'] = zipped({'ffmpeg': b'fixture'})
        entries['res/raw/playback_extractor'] = EXTRACTOR
        return entries

    def verify_apk(self, entries, abi='arm64-v8a'):
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder) / 'app.apk'
            apk.write_bytes(zipped(entries))
            with mock.patch.object(guard, 'PLAYBACK_EXTRACTOR_SHA256', hashlib.sha256(EXTRACTOR).hexdigest()):
                guard.verify_apk(apk, abi)

    def test_preserved_constructors_pass(self):
        guard.verify_mapping(self.mapping())

    def test_missing_reflective_constructor_fails(self):
        with self.assertRaisesRegex(AssertionError, 'no-arg constructor'):
            guard.verify_mapping(self.mapping('AsiExtraField'))

    def test_missing_handler_fails(self):
        with self.assertRaisesRegex(AssertionError, 'Missing reflected ZIP handler'):
            guard.verify_mapping('')

    def test_default_arm64_and_explicit_x86_64_packages_pass(self):
        for abi in guard.ELF_MACHINES:
            with self.subTest(abi=abi):
                self.verify_apk(self.apk_entries(abi), abi)

    def test_multi_abi_package_is_rejected(self):
        entries = self.apk_entries()
        entries['lib/x86_64/libpython.so'] = elf('x86_64')
        with self.assertRaisesRegex(AssertionError, 'Unexpected release ABIs'):
            self.verify_apk(entries)

    def test_single_unexpected_abi_is_rejected(self):
        with self.assertRaisesRegex(AssertionError, 'Unexpected release ABIs'):
            self.verify_apk(self.apk_entries('x86_64'))

    def test_outer_engine_file_is_required(self):
        entries = self.apk_entries()
        del entries['lib/arm64-v8a/libpython.zip.so']
        with self.assertRaisesRegex(AssertionError, 'Missing download engine'):
            self.verify_apk(entries)

    def test_outer_python_executable_must_match_abi(self):
        entries = self.apk_entries()
        entries['lib/arm64-v8a/libpython.so'] = elf('x86_64')
        with self.assertRaisesRegex(AssertionError, 'Wrong ELF ABI'):
            self.verify_apk(entries)

    def test_outer_android_support_library_is_required(self):
        entries = self.apk_entries()
        del entries['lib/arm64-v8a/libandroid-support.so']
        with self.assertRaisesRegex(AssertionError, 'Missing download engine: libandroid-support.so'):
            self.verify_apk(entries)

    def test_outer_android_support_library_must_be_valid_matching_elf(self):
        for data, error in ((b'placeholder', 'Invalid ELF binary'), (elf('x86_64'), 'Wrong ELF ABI')):
            with self.subTest(error=error):
                entries = self.apk_entries()
                entries['lib/arm64-v8a/libandroid-support.so'] = data
                with self.assertRaisesRegex(AssertionError, error):
                    self.verify_apk(entries)

    def test_nested_required_runtime_contents_cannot_be_missing(self):
        for name in runtime_entries():
            with self.subTest(name=name):
                nested = runtime_entries()
                del nested[name]
                entries = self.apk_entries()
                entries['lib/arm64-v8a/libpython.zip.so'] = zipped(nested)
                with self.assertRaisesRegex(AssertionError, 'Missing Python runtime content'):
                    self.verify_apk(entries)

    def test_corrupt_python_archive_is_rejected(self):
        entries = self.apk_entries()
        entries['lib/arm64-v8a/libpython.zip.so'] = b'not a ZIP'
        with self.assertRaisesRegex(AssertionError, 'Invalid Python runtime ZIP'):
            self.verify_apk(entries)

    def test_nested_support_and_versioned_python_are_real_matching_elf(self):
        for name in (guard.PYTHON_SUPPORT, guard.PYTHON_LIBRARY):
            for data, error in ((b'placeholder', 'Invalid ELF binary'), (elf('x86_64'), 'Wrong ELF ABI')):
                with self.subTest(name=name, error=error):
                    nested = runtime_entries()
                    nested[name] = data
                    with self.assertRaisesRegex(AssertionError, error):
                        guard.verify_python_bundle(zipped(nested), 'arm64-v8a')

    def test_invalid_stdlib_and_certificates_are_rejected(self):
        for name, data, error in ((guard.PYTHON_OS, b'', 'Empty Python standard library'),
                                  (guard.PYTHON_OS, b'not valid python !', 'Invalid Python standard library'),
                                  (guard.PYTHON_CERTIFICATES, b'not a certificate', 'Invalid Python CA certificates')):
            with self.subTest(name=name, data=data):
                nested = runtime_entries()
                nested[name] = data
                with self.assertRaisesRegex(AssertionError, error):
                    guard.verify_python_bundle(zipped(nested), 'arm64-v8a')

    def test_extractor_missing_or_wrong_checksum_is_rejected(self):
        for data in (None, b'corrupt extractor'):
            with self.subTest(data=data):
                entries = self.apk_entries()
                if data is None:
                    del entries['res/raw/playback_extractor']
                else:
                    entries['res/raw/playback_extractor'] = data
                with self.assertRaisesRegex(AssertionError, 'Missing bundled playback extractor'):
                    self.verify_apk(entries)

    def test_shrunk_resource_filename_is_accepted(self):
        entries = self.apk_entries()
        entries['res/wV'] = entries.pop('res/raw/playback_extractor')
        self.verify_apk(entries)

    def test_release_size_limit_is_retained(self):
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder) / 'too-large.apk'
            with apk.open('wb') as output:
                output.truncate(90 * 1024 * 1024)
            with self.assertRaisesRegex(AssertionError, 'exceeds 90 MiB'):
                guard.verify_apk(apk)


if __name__ == '__main__':
    unittest.main()
