# SPDX-License-Identifier: AGPL-3.0-or-later
"""Keep the signing key out of reach of everything but the sign job.

The runner does not promise PyYAML, so this reads the workflow as text and only accepts
the plain layout it is written in. A layout it cannot follow is a failure, not a pass.
It catches mistakes. It cannot stop someone who can merge to main, because they can
change this file too.
"""
import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / '.github/workflows'
MAIN = WORKFLOWS / 'main-apk.yml'
SETUP = ROOT / 'tools/ci/setup/action.yml'
SIGNING = ROOT / 'distribution-signing.json'

SECRETS = ['FILEXPLORER_KEYSTORE_BASE64', 'FILEXPLORER_KEYSTORE_PASSWORD']
JOBS = ['changes', 'build', 'integration', 'smoke', 'version', 'release_build', 'sign', 'publish', 'cleanup']
TOKENS = {'sign': '{}', 'publish': 'contents: write', 'cleanup': 'actions: write'}
SIGN_ACTIONS = ['actions/download-artifact', 'actions/upload-artifact']
TRIGGERS = '''on:
  push:
    branches: [main]
  pull_request:
  workflow_dispatch:
    inputs:
      release:
        description: Build, sign and draft a release of the version committed on main
        type: boolean
        default: false
'''


def without_comments(text):
    return re.sub(r'(?m)(^|\s)#.*$', r'\1', text)


def indent(line):
    return len(line) - len(line.lstrip(' '))


def top_level(text):
    """The text of each unindented key."""
    parts = re.split(r'(?m)^(?=\S)', text)
    return {part.split(':')[0]: part for part in parts if part.strip()}


def jobs(text):
    """The text of each job, by name."""
    body = top_level(text).get('jobs', '').split('\n', 1)[-1]
    found, name = {}, None
    for line in body.splitlines(keepends=True):
        if line.strip() and indent(line) <= 2:
            match = re.fullmatch(r'  ([a-z_]+):\s*', line)
            if match is None or match[1] in found:
                raise ValueError(f'unexpected job line {line!r}')
            name = match[1]
            found[name] = ''
        elif name:
            found[name] += line
    return found


def steps(job):
    """The text of each step of a job."""
    _, _, body = job.partition('    steps:\n')
    return re.split(r'(?m)^(?=      - )', body)[1:]


def scripts(text):
    """The text of each run: value."""
    lines = text.splitlines()
    for number, line in enumerate(lines):
        match = re.match(r' *(?:- )?run:(.*)$', line)
        if match is None:
            continue
        script = [match[1]]
        for following in lines[number + 1:]:
            if following.strip() and indent(following) <= line.index('run:'):
                break
            script.append(following)
        yield '\n'.join(script)


def unpinned(text):
    """uses: values that are neither pinned by full SHA nor our own setup action."""
    lines = [line for line in text.splitlines() if re.search(r'\buses\b', line)]
    return [line.strip() for line in lines
            if not re.fullmatch(r' *(?:- )?uses: (?:\./tools/ci/setup|[\w.-]+/[\w./-]+@[0-9a-f]{40})\s*', line)]


def common_problems(raw):
    """Rules for every workflow and action file."""
    text = without_comments(raw)
    if '\t' in text or re.search(r'(?m)(?::|-) *[&*][\w-]', text) or '<<:' in text:
        yield 'tabs, anchors and aliases are not supported by this test'
    for word in ('pull_request_target', 'workflow_run', 'self-hosted'):
        if word in text:
            yield f'{word} is not allowed'
    for line in unpinned(text):
        yield f'not pinned by a full SHA: {line}'
    for script in scripts(text):
        # github.workspace-like values are safe, but env: is just as easy and always right.
        if '${{' in script:
            yield f'expression inside a script: {script.strip().splitlines()[0]}'


def main_problems(raw):
    """Rules for main-apk.yml."""
    yield from common_problems(raw)
    text = without_comments(raw)
    top, job = top_level(text), jobs(text)
    if list(top) != ['name', 'on', 'permissions', 'env', 'concurrency', 'jobs']:
        yield f'unexpected top-level keys {list(top)}'
    if list(job) != JOBS:
        yield f'unexpected jobs {list(job)}; decide what the new job may do, then list it here'
        return
    if top['on'].strip() != TRIGGERS.strip():
        yield 'the triggers changed; a tag or another event must never start a release'
    if top['permissions'].split() != ['permissions:', 'contents:', 'read']:
        yield 'the default token must be read-only'

    for name, body in job.items():
        if re.search(r'\bsecrets\b', body) and name != 'sign':
            yield f'secret in job {name}'
        if re.search(r'(?m)^ *["\']?environment\b', body) and name != 'sign':
            yield f'environment in job {name}'
        if re.findall(r'(?m)^    runs-on: (.*?)\s*$', body) != ['ubuntu-24.04']:
            yield f'job {name} must run on ubuntu-24.04'
        granted = re.search(r'(?m)^    permissions:(.*\n(?:      .*\n)*)', body)
        if (' '.join(granted[1].split()) if granted else None) != TOKENS.get(name) or body.count('permissions') > 1:
            yield f'unexpected token permissions in job {name}'
    if re.search(r'\bsecrets\b', text[:text.index('\njobs:')]):
        yield 'secret outside a job'

    yield from sign_problems(job['sign'])
    for name in ('sign', 'publish'):
        condition = re.search(r'(?m)^    if: >-\n((?:      .*\n)+)', job[name])
        words = ' '.join(condition[1].split()) if condition else ''
        start = "github.event_name == 'workflow_dispatch' && inputs.release && github.ref == 'refs/heads/main' && "
        if not words.startswith(start) or '||' in words or '()' in words:
            yield f'job {name} must run only for a release on main'
    for name in ('version', 'publish'):
        if re.search(r'gradle|tools/ci/setup|cache', job[name], re.IGNORECASE):
            yield f'job {name} must not run Gradle or use a cache'
    if "          cache: 'false'\n" not in job['release_build'] or 'actions/cache' in job['release_build']:
        yield 'the release build must not use a cache'
    if 'uses:' in job['cleanup'] or 'git ' in job['cleanup']:
        yield 'the cleanup job must not use an action or the repository'
    if '    if: always() && ' not in job['cleanup'] or '    needs: [release_build, sign, publish]\n' not in job['cleanup']:
        yield 'the cleanup job must run last, even after a failure'
    for name in ('release_build', 'sign'):
        if job[name].count('uses: actions/upload-artifact@') != 1 or '          retention-days: 1\n' not in job[name]:
            yield f'job {name} must hand over one artifact that is kept for one day'
    if 'continue-on-error' in job['release_build'] + job['sign'] + job['publish']:
        yield 'a release step may not fail quietly'


def sign_problems(body):
    if not re.search(r'(?m)^    environment: release\s*$', body):
        yield 'the sign job must use the release environment'
    for word in ('checkout', 'cache', 'gradle', 'python', 'tools/ci', './', 'container:', 'services:'):
        # ./aapt2 runs as an unprivileged user from a directory that the job has just made.
        if word in body.replace('sudo -u nobody timeout 60 ./aapt2', '').lower():
            yield f'the sign job must not contain {word!r}'
    for action in re.findall(r'uses: ([^@\s]+)', body):
        if action not in SIGN_ACTIONS:
            yield f'the sign job must not use {action}'
    needs = re.search(r'(?m)^    needs: \[(.*)\]\s*$', body)
    for name in ('build', 'integration', 'smoke', 'version', 'release_build'):
        if needs is None or name not in needs[1].split(', ') or f"needs.{name}.result == 'success'" not in body:
            yield f'the sign job must need a successful {name}'
    holders = [step for step in steps(body) if re.search(r'\bsecrets\b', step)]
    names = re.findall(r'\bsecrets\b(.*)', body)
    if len(holders) != 1 or not holders[0].startswith('      - name: Sign the APK\n'):
        yield 'only the signing step may hold the secrets'
    elif names != [f'.{name} }}}}' for name in SECRETS] or any(
            f'          {name}: ${{{{ secrets.{name} }}}}\n' not in holders[0] for name in SECRETS):
        yield 'the signing step must take exactly the two known secrets, through env'
    if re.search(r'\bset -\w*x|xtrace|\becho\b[^\n]*KEYSTORE', body):
        yield 'the sign job must not print what it handles'
    order = [body.find(f'name: {name}\n') for name in
             ('Check the unsigned APK', 'Sign the APK', 'Remove the signing key', 'Check the certificate', 'Hand over the signed APK')]
    if -1 in order or order != sorted(order):
        yield 'the checks before and after signing are missing or out of order'
    if '      - name: Remove the signing key\n        if: always()\n' not in body:
        yield 'the key must be removed even after a failure'


class WorkflowTest(unittest.TestCase):
    def setUp(self):
        self.text = MAIN.read_text()

    def test_every_workflow_and_action_file(self):
        files = [p for p in WORKFLOWS.rglob('*') if p.is_file()]
        files += [p for p in ROOT.glob('tools/**/action.y*ml')]
        self.assertIn(MAIN, files)
        self.assertIn(SETUP, files)
        for path in files:
            with self.subTest(path=path.name):
                text = path.read_text()
                self.assertEqual([], list((main_problems if path == MAIN else common_problems)(text)))
                if path != MAIN:
                    self.assertNotRegex(without_comments(text), r'\bsecrets\b|(?m:^ *environment:)|: *write')

    def test_public_facts_agree(self):
        signing = json.loads(SIGNING.read_text())
        self.assertIn(f"\n  CERTIFICATE_SHA256: {signing['certificateSha256']}\n", self.text)
        self.assertIn(f"\n  APPLICATION_ID: {signing['applicationId']}\n", self.text)
        self.assertIn(f"--ks-key-alias {signing['keyAlias']} ", self.text)

    def test_unsafe_edits_are_caught(self):
        checkout = '      - uses: actions/checkout@11d5960a326750d5838078e36cf38b85af677262\n'
        in_sign = '      - name: Fetch the unsigned APK\n'
        gradle_step = '      - name: Build unsigned release APK\n'
        main_only = " && github.ref == 'refs/heads/main' &&\n      needs.build.result"
        edits = {
            'secret in the build': (gradle_step, gradle_step + '        env:\n          A: ${{ secrets.A }}\n'),
            'every secret at once': (gradle_step, gradle_step + '        env:\n          A: ${{ toJSON(secrets) }}\n'),
            'secret for the whole workflow': ('\nenv:\n', '\nenv:\n  A: ${{ secrets.A }}\n'),
            'secret for the whole sign job': ('    environment: release\n',
                                              '    environment: release\n    env:\n      A: ${{ secrets.A }}\n'),
            'secret in a script': ('          umask 077\n', '          umask 077\n          a="${{ secrets.A }}"\n'),
            'environment elsewhere': ('  publish:\n', '  publish:\n    environment: release\n'),
            'no environment': ('    environment: release\n', ''),
            'checkout in sign': (in_sign, checkout + in_sign),
            'local action in sign': (in_sign, '      - uses: ./tools/ci/setup\n' + in_sign),
            'cache in sign': (in_sign, '      - uses: actions/cache@5a3ec84eff668545956fd18022155c47e93e2684\n' + in_sign),
            'cache in the release build': ("          cache: 'false'\n", ''),
            'other action in sign': (in_sign, '      - uses: a/b@' + '0' * 40 + '\n' + in_sign),
            'write token in the build': ('  release_build:\n',
                                         '  release_build:\n    permissions:\n      contents: write\n'),
            'write token in sign': ('    permissions: {}\n', '    permissions: write-all\n'),
            'write token by default': ('permissions:\n  contents: read\n', 'permissions:\n  contents: write\n'),
            'write token for the wrong thing': ('      actions: write\n', '      contents: write\n'),
            'checkout in cleanup': ('      - name: Delete the APK artifacts of this run\n',
                                    checkout + '      - name: Delete the APK artifacts of this run\n'),
            'no cleanup after a failure': ('if: always() && github', 'if: github'),
            'APK artifact kept longer': ('          retention-days: 1\n\n', '          retention-days: 5\n\n'),
            'action pinned by tag': (gradle_step, '      - uses: actions/checkout@v4\n' + gradle_step),
            'quoted action': (gradle_step, '      - "uses": actions/checkout@v4\n' + gradle_step),
            'tag trigger': ('    branches: [main]\n', "    branches: [main]\n    tags: ['v*']\n"),
            'pull_request_target': ('  pull_request:\n', '  pull_request_target:\n'),
            'sign on any branch': (main_only, ' &&\n      needs.build.result'),
            'sign without the tests': ('needs.smoke.result', 'needs.changes.result'),
            'new job': ('  publish:\n', '  extra:\n    runs-on: ubuntu-24.04\n  publish:\n'),
            'job hidden by quotes': ('  publish:\n', '  "extra":\n    runs-on: ubuntu-24.04\n  publish:\n'),
            'self-hosted runner': ('    runs-on: ubuntu-24.04\n    timeout-minutes: 15\n    environment',
                                   '    runs-on: self-hosted\n    timeout-minutes: 15\n    environment'),
            'expression in a script': ('          apk="$RUNNER_TEMP/unsigned/',
                                       '          a=${{ needs.version.outputs.tag }}\n          apk="$RUNNER_TEMP/unsigned/'),
            'key left behind': ('        if: always()\n        shell: bash\n', '        shell: bash\n'),
            'tracing': ('          umask 077\n', '          umask 077\n          set -x\n'),
        }
        for name, (old, new) in edits.items():
            with self.subTest(name):
                self.assertIn(old, self.text)
                edited = self.text.replace(old, new, 1)
                try:
                    found = list(main_problems(edited))
                except ValueError as error:
                    found = [str(error)]
                self.assertNotEqual([], found)


if __name__ == '__main__':
    unittest.main()
