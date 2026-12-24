# SPDX-License-Identifier: AGPL-3.0-or-later
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import build_zsh as build
import authored_terminfo as authored


class BundleTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.bundle = self.root / 'bundle'
        for member in build.FILES:
            path = self.bundle / member
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(member)
        (self.bundle / 'fallback.c').write_text(
            '/* fallback entries for: xterm-256color */\n'
            'static char xterm_256color_alias_data[] = "xterm-256color|FileXplorer supported VT subset with 256 indexed colors";\n'
            'static const TERMTYPE2 fallbacks[1] = {};')
        entry = self.bundle / build.ENTRY
        self.lock = self.root / 'selection.json'
        metadata = json.loads(authored.LOCK.read_text())
        metadata.update(compiled_sha256=build.sha(entry), compiled_bytes=entry.stat().st_size,
                        generation=f'{authored.SOURCE_SHA}-{build.sha(entry)}-ti32v1',
                        manifest_sha256=build.sha(self.bundle / 'manifest.txt'))
        self.lock.write_text(json.dumps(metadata))
        lock = patch.object(authored, 'LOCK', self.lock)
        lock.start()
        self.addCleanup(lock.stop)
        self.marker = self.bundle / 'complete.json'
        self.marker.touch()
        self.marker.write_text(json.dumps(dict(recipe='v1', files=build.inventory(self.bundle))))

    def test_exact_bundle_only(self):
        self.assertTrue(build.current(self.bundle, 'v1'))
        self.assertFalse(build.current(self.bundle, 'v2'))
        (self.bundle / 'assets/extra').touch()
        self.assertFalse(build.current(self.bundle, 'v1'))

    def test_each_member_must_exist_and_match(self):
        for name in build.FILES | {'complete.json'}:
            with self.subTest(name=name):
                path = self.bundle / name
                data = path.read_bytes()
                path.unlink()
                self.assertFalse(build.current(self.bundle, 'v1'))
                path.write_bytes(data + b'corruption')
                self.assertFalse(build.current(self.bundle, 'v1'))
                path.write_bytes(data)

    def test_changed_selection_fails_even_with_intact_digests(self):
        self.lock.write_text('{}')
        self.assertFalse(build.current(self.bundle, 'v1'))

    def test_fallback_is_checked_before_publication(self):
        (self.bundle / 'fallback.c').write_text('static const TERMTYPE2 fallbacks[2];')
        with self.assertRaisesRegex(ValueError, 'fallback'):
            build.inventory(self.bundle)

    def test_rejects_symlink_even_to_matching_bytes(self):
        original = self.bundle / build.ENTRY
        target = self.root / 'copy'
        original.rename(target)
        original.symlink_to(target)
        self.assertFalse(build.current(self.bundle, 'v1'))

    def test_mirrors_must_match_pin(self):
        urls = ('https://example.invalid/old', 'https://example.invalid/pub')
        archives = {'archive': (urls, hashlib.sha256(b'approved').hexdigest())}
        with patch.object(build, 'CACHE', self.root), patch.object(build, 'ARCHIVES', archives), \
                patch('urllib.request.urlopen', side_effect=[io.BytesIO(b'wrong'), io.BytesIO(b'approved'),
                                                            OSError(), io.BytesIO(b'wrong')]):
            self.assertEqual(b'approved', build.fetch('archive').read_bytes())
            (self.root / 'archive').unlink()
            with self.assertRaises(SystemExit):
                build.fetch('archive')
            self.assertFalse((self.root / 'archive').exists())
