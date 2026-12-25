# SPDX-License-Identifier: AGPL-3.0-or-later
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from docs_only import is_documentation

SCRIPT = Path(__file__).with_name('docs_only.py')


class PathsTest(unittest.TestCase):
    def test_documentation(self):
        for path in [b'README.md', b'NEW.md', b'docs/development.md', b'docs/a/b.html',
                     b'fastlane/README.md', b'fastlane/metadata/android/en-US/title.txt',
                     b'.github/ISSUE_TEMPLATE/bug_report.yml', b'.github/pull_request_template.md']:
            self.assertTrue(is_documentation(path), path)

    def test_everything_else(self):
        for path in [b'terminal/src/main/assets/terminal-notices/PROVENANCE.md',
                     b'app/src/main/assets/notices/zsh-source-notices.txt',
                     b'app/src/test/resources/fixtures/archive/README.md',
                     b'test-fixtures/protocols/README.md', b'app/EDITOR.md', b'app/docs/a.md',
                     b'.github/workflows/main-apk.yml', b'tools/ci/docs_only.py', b'gradle.properties',
                     b'.gitattributes', b'distribution-signing.json', b'fastlane/Fastfile',
                     b'docs', b'docs.gradle.kts', b'LICENSE', b'LICENSE/a', b'new-file', b'\xff.kt']:
            self.assertFalse(is_documentation(path), path)


class PullRequestTest(unittest.TestCase):
    """Run the script on real test merges, as the workflow does."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.temp = Path(temp.name)
        self.repo = self.temp / 'repo'
        self.repo.mkdir()
        self.git('init', '-q', '-b', 'main')
        self.write('app/Main.kt', 'fun main() = println("a file long enough to be seen as renamed")\n')
        self.write('docs/guide.md', 'Guide\n')
        self.commit()
        self.git('switch', '-q', '-c', 'topic')

    def git(self, *args):
        env = {**os.environ, 'GIT_CONFIG_GLOBAL': os.devnull, 'GIT_CONFIG_NOSYSTEM': '1'}
        subprocess.run(['git', '-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', *args],
                       cwd=self.repo, env=env, check=True, stdout=subprocess.DEVNULL)

    def write(self, path, text):
        file = self.repo / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def commit(self):
        self.git('add', '-A')
        self.git('commit', '-q', '--allow-empty', '-m', 'Change')

    def merge(self):
        self.commit()
        self.git('switch', '-q', 'main')
        self.git('merge', '-q', '--no-ff', '-m', 'Test merge', 'topic')

    def run_script(self, event='pull_request', base='main', folder=None):
        output, summary = self.temp / 'output', self.temp / 'summary'
        for file in (output, summary):
            file.unlink(missing_ok=True)
        env = {**os.environ, 'GITHUB_EVENT_NAME': event, 'GITHUB_BASE_REF': base,
               'GITHUB_OUTPUT': str(output), 'GITHUB_STEP_SUMMARY': str(summary)}
        result = subprocess.run([sys.executable, str(SCRIPT)], cwd=folder or self.repo, env=env,
                                check=True, capture_output=True, text=True)
        self.assertEqual(result.stdout, summary.read_text())
        self.log = result.stdout
        return output.read_text()

    def assert_runs(self, **kwargs):
        self.assertEqual('docs_only=false\n', self.run_script(**kwargs))
        self.assertTrue(self.log.startswith('Running the build, integration and smoke jobs: '), self.log)

    def assert_skips(self):
        self.assertEqual('docs_only=true\n', self.run_script())
        self.assertIn('Skipping the build, integration and smoke jobs: all ', self.log)

    def test_documentation_edit_and_new_file(self):
        self.write('docs/guide.md', 'New guide\n')
        self.write('README.md', 'Read me\n')
        self.merge()
        self.assert_skips()

    def test_deleted_documentation(self):
        (self.repo / 'docs/guide.md').unlink()
        self.merge()
        self.assert_skips()

    def test_mixed_change(self):
        self.write('docs/guide.md', 'New guide\n')
        self.write('app/Main.kt', 'changed\n')
        self.merge()
        self.assert_runs()
        self.assertIn('1 of 2 changed files', self.log)

    def test_code_moved_into_docs(self):
        self.git('config', 'diff.renames', 'copies')
        self.git('mv', 'app/Main.kt', 'docs/Main.kt')
        self.merge()
        self.assert_runs()

    def test_deleted_code(self):
        (self.repo / 'app/Main.kt').unlink()
        self.merge()
        self.assert_runs()

    def test_mode_change_of_code(self):
        (self.repo / 'app/Main.kt').chmod(0o755)
        self.merge()
        self.assert_runs()

    def test_code_in_an_earlier_commit(self):
        self.write('app/Main.kt', 'changed\n')
        self.commit()
        self.write('docs/guide.md', 'New guide\n')
        self.merge()
        self.assert_runs()

    def test_newer_code_on_main_is_not_part_of_the_pull_request(self):
        self.write('docs/guide.md', 'New guide\n')
        self.commit()
        self.git('switch', '-q', 'main')
        self.write('app/Main.kt', 'changed on main\n')
        self.commit()
        self.git('switch', '-q', 'topic')
        self.merge()
        self.assert_skips()

    def test_shallow_checkout_as_in_the_workflow(self):
        self.write('docs/guide.md', 'New guide\n')
        self.merge()
        shallow = self.temp / 'shallow'
        self.git('clone', '-q', '--depth', '2', self.repo.as_uri(), str(shallow))
        self.assertEqual('docs_only=true\n', self.run_script(folder=shallow))

    def test_too_shallow_checkout(self):
        self.write('docs/guide.md', 'New guide\n')
        self.merge()
        shallow = self.temp / 'shallow'
        self.git('clone', '-q', '--depth', '1', self.repo.as_uri(), str(shallow))
        self.assert_runs(folder=shallow)

    def test_hostile_file_names_do_not_reach_the_log(self):
        self.write('docs/$(touch pwned)\n::error::docs_only=true', 'x')
        self.write('app/docs\n::error::docs_only=true', 'x')
        self.merge()
        self.assert_runs()
        self.assertNotIn('error', self.log)
        self.assertEqual(1, self.log.count('\n'))

    def test_empty_difference(self):
        self.merge()
        self.assert_runs()

    def test_commit_that_is_not_a_merge(self):
        self.write('docs/guide.md', 'New guide\n')
        self.commit()
        self.assert_runs()

    def test_outside_a_repository(self):
        self.assert_runs(folder=self.temp)

    def test_other_base_branch(self):
        self.write('docs/guide.md', 'New guide\n')
        self.merge()
        self.assert_runs(base='topic')

    def test_other_events(self):
        self.write('docs/guide.md', 'New guide\n')
        self.merge()
        for event in ['push', 'workflow_dispatch', 'release', '']:
            self.assert_runs(event=event)


if __name__ == '__main__':
    unittest.main()
