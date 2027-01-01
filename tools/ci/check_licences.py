#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that the licences of everything in the APK go together. The Gradle task verifyRuntimeLicences runs this.

    check_licences.py [--fish CRATES.txt] [--atuin CRATES.txt] [--linux SYSTEM.tar]

- The app: every entry of app/src/main/assets/notices/index.json. An entry with "separate": true is a program
  of its own, which may also be under GPL 2.0 only. "separate": "packages" is the Linux system.
- fish and atuin: every Rust crate, from the lists that the build writes.
- The Linux system: every package with the libraries that it loads, from the package database. One choice of
  licences has to fit a program and all of its libraries.

tools/ci/licences.json has the licences that go together, and the combinations that we accept although
they don't. This reads what a package says about its licence. Whether that is true, a person has to check.
"""
import argparse
import json
import re
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INDEX = ROOT / 'app/src/main/assets/notices/index.json'
RULES = Path(__file__).with_name('licences.json')
GPL3, GPL2, INSIDE, ACCEPTED = ('part of the app, or of a program under GPL 3.0', 'part of a program under GPL 2.0 only',
                                'also inside a package of the Linux system',
                        'accepted in the Linux system')
# Only the entry of the Linux system may list many programs, because check_linux checks each of them.
LINUX = 'filexplorer-linux/notices/system-licences.txt'
HELP = '''Read the licence in the source of the package first, not only what its metadata says. Then:
- Is it compatible after all? Correct the entry, or add the licence to the right list in tools/ci/licences.json.
- Is it not? Use another package, or leave the part out.
See docs/development.md, "Licences of packages".'''


def fits(expression, allowed):
    """Whether an SPDX expression can be met with the allowed licences alone. "OR" leaves the choice to us."""
    # Old crates write "MIT/Apache-2.0" for a choice.
    tokens = re.findall(r'[()]|[^\s()]+', expression.replace('/', ' OR '))

    def one():
        token = tokens.pop(0) if tokens else ''
        if token == '(':
            result = choice()
            if not tokens or tokens.pop(0) != ')':
                raise ValueError(f'Cannot read the licence {expression!r}')
            return result
        if token in ('', ')', 'AND', 'OR', 'WITH'):
            raise ValueError(f'Cannot read the licence {expression!r}')
        if tokens[:1] == ['WITH']:
            tokens.pop(0)
            if not tokens:
                raise ValueError(f'Cannot read the licence {expression!r}')
            token += ' WITH ' + tokens.pop(0)
        return token in allowed

    def every():
        result = one()
        while tokens[:1] == ['AND']:
            tokens.pop(0)
            result = one() and result
        return result

    def choice():
        result = every()
        while tokens[:1] == ['OR']:
            tokens.pop(0)
            result = every() or result
        return result

    result = choice()
    if tokens:
        raise ValueError(f'Cannot read the licence {expression!r}')
    return result


def check(name, licence, allowed, where):
    """A list with the problem, or an empty one."""
    if not licence:
        return [f'{where}: {name} has no licence']
    try:
        return [] if fits(licence, allowed) else [f'{where}: {name} is under {licence}, which does not fit']
    except ValueError as error:
        return [f'{where}: {name}: {error}']


def choices(rules):
    """The licences that go together: either everything fits GPL 3.0, or everything fits GPL 2.0 only."""
    return [set(rules[GPL3]), set(rules[GPL2])]


def accepted_licences(rules):
    """{(package, licence)} of the licences that we accept in one package, although they don't fit."""
    return {(name, licence) for rule in rules[ACCEPTED] for name in rule['packages'] for licence in rule.get('licences', ())}


def check_app(index, rules):
    problems = []
    for entry in index:
        name, licence, separate = entry['name'], entry.get('licence'), entry.get('separate')
        if separate and entry['modules']:
            problems.append(f'App: {name} is a library of the app, so it cannot be separate')
        if separate == 'packages' and LINUX not in entry['files']:
            problems.append(f'App: {name} has "packages", which is only for the Linux system')
        if separate == 'packages':
            # Its licences need not go together, and check_linux looks where the accepted ones are.
            allowed = [set().union(*choices(rules), {licence for _, licence in accepted_licences(rules)})]
        else:
            allowed = choices(rules) if separate else [set(rules[GPL3])]
        found = [check(name, licence, licences, 'App') for licences in allowed]
        problems += min(found, key=len)
    return problems


def check_crates(program, text, allowed):
    lines = text.split('\n\n')[1].splitlines()
    if len(lines) < 2 or not lines[-1].startswith('Rust standard library '):
        raise SystemExit(f'The list of crates in {program} has another form. Update check_licences.py.')
    # Its last part is a sentence. The packages in it come with the pinned Rust and are not checked here.
    lines[-1] = lines[-1].split(', and ')[0]
    return [problem for line in lines for problem in check(*line.split(': ', 1), allowed, f'Rust crates in {program}')]


def packages(database):
    """{name: (licence, {names of the packages whose libraries it loads})}"""
    fields = [{line[0]: line[2:] for line in block.splitlines() if line[1:2] == ':'} for block in database.strip().split('\n\n')]
    owner = {word.split('=')[0]: p['P'] for p in fields for word in p.get('p', '').split() if word.startswith('so:')}
    return {p['P']: (p.get('L', ''), {owner.get(word.split('=')[0], word) for word in p.get('D', '').split()
                                      if word.startswith('so:')}) for p in fields}


def check_linux(database, rules):
    found, problems, used = packages(database), [], set()
    # What the package database leaves out: work by others inside a package.
    for name, licence in rules[INSIDE].items():
        if name in found:
            found[name] = (f'({found[name][0]}) AND {licence}' if found[name][0] else '', found[name][1])
        else:
            problems.append(f'Linux system: {name} is not there. Remove it from "{INSIDE}" in tools/ci/licences.json')
    accepted = {(name, library) for rule in rules[ACCEPTED] for name in rule['packages'] for library in rule.get('with', ())}
    inside = accepted_licences(rules)
    fitting = {}  # {name: the choices that the package fits by itself}
    for name, (licence, _) in found.items():
        extra = {part for package, part in inside if package == name}
        for part in extra:
            # Needed only if the package does not fit without it.
            if not all(check(name, licence, allowed | extra - {part}, '') for allowed in choices(rules)):
                problems.append(f'Linux system: {name} no longer needs an exception for {part}. Remove it from tools/ci/licences.json')
        wrong = [check(name, licence, allowed | extra, 'Linux system') for allowed in choices(rules)]
        fitting[name] = {number for number, problem in enumerate(wrong) if not problem}
        problems += min(wrong, key=len)
    for name in found:
        # A program with everything that is loaded into it. One choice has to fit all of it.
        loaded, todo = set(), [name]
        while todo:
            for library in found.get(todo.pop(), ('', set()))[1] - loaded:
                loaded.add(library)
                todo.append(library)
        problems += [f'Linux system: {name} loads {library}, and no package has it' for library in sorted(loaded - set(found))]
        # Packages that fit no choice are reported above.
        together = {part for part in {name, *loaded} if fitting.get(part)}

        def fit(parts):
            return set.intersection(*(fitting[part] for part in parts)) if parts else {0}
        if fit(together):
            continue
        exceptions = {library for library in together if (name, library) in accepted}
        if fit(together - exceptions):
            used |= {(name, library) for library in exceptions if not fit(together - exceptions | {library})}
            continue
        parts = ', '.join(f'{part} ({found[part][0]})' for part in sorted(together, key=lambda part: (part != name, part))
                          if len(fitting[part]) == 1)
        problems.append(f'Linux system: {name} and what it loads do not go together: {parts}')
    problems += [f'Linux system: {name} is not there. Remove its exception from tools/ci/licences.json'
                 for name in sorted({name for name, _ in inside} - set(found))]
    problems += [f'Linux system: {name} no longer needs an exception for {library}. Remove it from tools/ci/licences.json'
                 for name, library in sorted(accepted - used)]
    return problems


def main(args=None):
    parser = argparse.ArgumentParser()
    for name in ('fish', 'atuin', 'linux'):
        parser.add_argument(f'--{name}', type=Path)
    args = parser.parse_args(args)
    rules, checked = json.loads(RULES.read_text()), ['the app']
    problems = check_app(json.loads(INDEX.read_text()), rules)
    # fish itself is under GPL 2.0 only, atuin under MIT.
    for name, path, allowed in (('fish', args.fish, GPL2), ('atuin', args.atuin, GPL3)):
        if path:
            problems += check_crates(name, path.read_text(), set(rules[allowed]))
            checked.append(name)
    if args.linux:
        with tarfile.open(args.linux) as system:
            problems += check_linux(system.extractfile('lib/apk/db/installed').read().decode(), rules)
        checked.append('the Linux system')
    if problems:
        raise SystemExit('These licences do not go together:\n' + '\n'.join(problems) + '\n\n' + HELP)
    print(f'Licences go together: {", ".join(checked)}')


if __name__ == '__main__':
    main()
