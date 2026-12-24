#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Decide whether a pull request changes only documentation.

Writes docs_only=true or docs_only=false to $GITHUB_OUTPUT and the reason to
$GITHUB_STEP_SUMMARY. The heavy jobs are skipped only for true. Every other
event, and any doubt about what changed, gives false.

GitHub checks out a pull request as a test merge: its first parent is the base
branch and its tree is what the other jobs would build. The difference between
the two is what the pull request changes since the merge base.
"""
import os
import subprocess

# Nothing in Gradle, the tests, the CI scripts or the packaged app may read these.
# Before adding a path, or code that reads one of them, check that this stays true.
# Markdown elsewhere is not listed: some of it is packaged or checked by tests.
DOC_FILES = {
    b'LICENSE',
    b'fastlane/README.md',
    b'.github/pull_request_template.md',
}
DOC_FOLDERS = (
    b'docs/',
    b'fastlane/metadata/',
    b'.github/ISSUE_TEMPLATE/',
)


def is_documentation(path):
    root_markdown = b'/' not in path and path.endswith(b'.md')
    return root_markdown or path in DOC_FILES or path.startswith(DOC_FOLDERS)


def git(*args):
    return subprocess.run(['git', *args], check=True, stdout=subprocess.PIPE).stdout


def changed_paths():
    """List both sides of a rename, so moving a file into docs/ counts as a change outside it."""
    parents = git('rev-list', '--parents', '-n', '1', 'HEAD').split()[1:]
    if len(parents) != 2:
        raise ValueError('the checked-out commit is not a test merge')
    names = git('diff-tree', '-r', '-z', '--name-only', '--no-renames',
                '--ignore-submodules=none', 'HEAD^1', 'HEAD')
    return [name for name in names.split(b'\0') if name]


def decide(event, base):
    """Return (docs_only, reason). Reasons never contain file names, which contributors choose."""
    if event != 'pull_request':
        return False, 'only pull requests can skip them'
    # A pull request can be moved to main later without a new run.
    if base != 'main':
        return False, 'the pull request does not target main'
    try:
        paths = changed_paths()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        return False, f'the changed files could not be listed ({type(error).__name__})'
    if not paths:
        return False, 'no changed files were found'
    others = sum(not is_documentation(path) for path in paths)
    if others:
        return False, f'{others} of {len(paths)} changed files are not on the documentation list'
    return True, f'all {len(paths)} changed files are documentation that no build or test reads'


def main():
    docs_only, reason = decide(os.environ.get('GITHUB_EVENT_NAME'), os.environ.get('GITHUB_BASE_REF'))
    action = 'Skipping' if docs_only else 'Running'
    message = f'{action} the build, integration and smoke jobs: {reason}.'
    print(message)
    with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as summary:
        summary.write(message + '\n')
    with open(os.environ['GITHUB_OUTPUT'], 'a') as output:
        output.write(f'docs_only={str(docs_only).lower()}\n')


if __name__ == '__main__':
    main()
