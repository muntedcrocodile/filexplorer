# SPDX-License-Identifier: AGPL-3.0-or-later
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

import authored_terminfo as authored
import build_fish
import build_image
import build_linux
import build_terminfo
import collect_sources
import common


class EnvironmentTest(unittest.TestCase):
    def test_settings_of_the_machine_do_not_reach_a_compiler(self):
        settings = {'CARGO_PROFILE_RELEASE_LTO': 'off', 'CARGO_BUILD_RUSTC_WRAPPER': '/bin/false', 'RUSTFLAGS': '-g', 'CC': 'cc'}
        with patch.dict('os.environ', settings), patch('fetch_rust.install', return_value=Path('/rust')):
            env, _ = build_fish.environment(Path('/work'), build_fish.ANDROID)
        self.assertFalse(settings.keys() & env.keys())


class SourceArchiveTest(unittest.TestCase):
    def test_only_files_of_the_commit_are_packed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)

            def git(*args):
                subprocess.run(['git', '-C', temp, '-c', 'user.name=x', '-c', 'user.email=x@example.org', *args], check=True, capture_output=True)
            git('init')
            (root / '.gitignore').write_text('secret\n')
            (root / 'own').mkdir()
            (root / 'own/a').write_text('a')
            (root / 'other').write_text('other')
            git('add', '-A')
            git('commit', '-m', 'one')
            (root / 'own/secret').write_text('ignored by git')
            self.assertEqual({'own/a': (b'a', False)}, collect_sources.committed(root, 'own'))
            (root / 'own/new').write_text('not committed')
            with self.assertRaises(SystemExit):
                collect_sources.committed(root, 'own')
            (root / 'own/new').unlink()
            (root / 'own/link').symlink_to('/etc/passwd')
            git('add', '-A')
            git('commit', '-m', 'two')
            with self.assertRaisesRegex(SystemExit, 'own/link'):
                collect_sources.committed(root, 'own')


class FinishedFolderTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.out = self.root / 'out'
        stage = self.root / 'stage'
        for member in ('jniLibs/arm64-v8a/program.so', 'assets/x/text'):
            (stage / member).parent.mkdir(parents=True)
            (stage / member).write_text(member)
        self.out.mkdir()
        (self.out / 'old').touch()
        common.finish(stage, self.out, 'v1')

    def test_only_the_same_recipe_and_files_are_current(self):
        self.assertTrue(common.current(self.out, 'v1'))
        self.assertFalse(common.current(self.out, 'v2'))
        (self.out / 'assets/extra').touch()
        self.assertFalse(common.current(self.out, 'v1'))

    def test_each_file_must_exist_and_match(self):
        for path in [p for p in self.out.rglob('*') if p.is_file()]:
            with self.subTest(name=path.name):
                data = path.read_bytes()
                path.unlink()
                self.assertFalse(common.current(self.out, 'v1'))
                path.write_bytes(data + b'corruption')
                self.assertFalse(common.current(self.out, 'v1'))
                path.write_bytes(data)
        self.assertTrue(common.current(self.out, 'v1'))

    def test_a_link_to_the_same_bytes_is_refused(self):
        original, target = self.out / 'assets/x/text', self.root / 'copy'
        original.rename(target)
        original.symlink_to(target)
        self.assertFalse(common.current(self.out, 'v1'))


class SourcesTest(unittest.TestCase):
    def test_mirrors_must_match_pin(self):
        urls = ('https://example.invalid/old', 'https://example.invalid/pub')
        archives = {'archive': (urls, hashlib.sha256(b'approved').hexdigest())}
        with tempfile.TemporaryDirectory() as temp, patch.object(common, 'CACHE', Path(temp)), \
                patch('time.sleep'), contextlib.redirect_stderr(io.StringIO()) as told, \
                patch('urllib.request.urlopen', side_effect=[io.BytesIO(b'wrong'), OSError('too slow'), io.BytesIO(b'approved'),
                                                            *(each for _ in range(3) for each in (OSError(), io.BytesIO(b'wrong')))]):
            self.assertEqual(b'approved', common.fetch('archive', archives).read_bytes())
            (Path(temp) / 'archive').unlink()
            with self.assertRaises(SystemExit):
                common.fetch('archive', archives)
            self.assertFalse((Path(temp) / 'archive').exists())
            self.assertIn('https://example.invalid/pub: OSError(\'too slow\')', told.getvalue())

    def test_a_recipe_comes_from_the_mirror_too(self):
        def packed(folder):
            data = io.BytesIO()
            with tarfile.open(fileobj=data, mode='w:gz') as archive:
                for file in (f'{folder}/main/musl/APKBUILD', f'{folder}/main/other/APKBUILD'):
                    member = tarfile.TarInfo(file)
                    member.size = 4
                    archive.addfile(member, io.BytesIO(b'text'))
            return io.BytesIO(data.getvalue())
        files = {'APKBUILD': b'text'}
        pin = hashlib.sha256(json.dumps({'APKBUILD': hashlib.sha256(b'text').hexdigest()}).encode()).hexdigest()
        with tempfile.TemporaryDirectory() as temp, patch.object(common, 'CACHE', Path(temp)), patch('time.sleep'), \
                patch.dict(build_image.RECIPES, musl=pin), contextlib.redirect_stderr(io.StringIO()), \
                patch('urllib.request.urlopen', side_effect=[OSError(), packed('aports')]) as opened:
            self.assertEqual(files, build_image.recipe_files('musl'))
            self.assertIn('github.com', opened.call_args.args[0])

    def test_the_terminal_description_is_the_reviewed_one(self):
        self.assertEqual(authored.SOURCE_SHA, common.sha(authored.verify_source()))
        with patch.object(authored, 'SOURCE_SHA', 'other'), self.assertRaises(ValueError):
            authored.verify_source()

    def test_a_recipe_changes_with_its_scripts(self):
        ndk = tempfile.TemporaryDirectory()
        self.addCleanup(ndk.cleanup)
        (Path(ndk.name) / 'source.properties').write_text('one')
        recipes = (build_terminfo.recipe, lambda: build_fish.recipe('fish'), lambda: build_fish.recipe('atuin'), build_linux.recipe)
        with patch.object(common, 'NDK', Path(ndk.name)):
            before = [recipe() for recipe in recipes]
            self.assertEqual(before, [recipe() for recipe in recipes])
            with patch.object(common, '__file__', build_fish.__file__):
                self.assertTrue(all(a != b for a, b in zip(before, [recipe() for recipe in recipes])))
            with patch.object(build_image, 'recipe', return_value='another image'):
                self.assertNotEqual(before[3], build_linux.recipe())


if __name__ == '__main__':
    unittest.main()
