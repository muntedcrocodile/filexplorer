#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Check that an APK has none of the parts that the build removes from Bouncy Castle.

    verify_bouncy_castle.py APK_OR_DIRECTORY

The parts are the sections of buildSrc/src/main/resources/bouncy-castle-removed.txt. A list of class
names alone would miss a class that a library update or R8 renamed. So this searches every DEX file for:

- names: any class, member or text that names a part, in any package, except the few that stay. The
  algorithm names are texts in the code, so they remain when a class gets another name.
- tables: the constants that the algorithms calculate with. D8 and R8 store them as plain bytes. This
  finds the code of a part whatever everything in it is called, also in another library.

GIFT-COFB shares its tables with Romulus, a cipher that stays, and BIKE has none, so only names can find them. To show that
both searches work on this APK, they must find Romulus.

Empty classes of FileXplorer have the names of the engines of Kalyna and BIKE, because Bouncy Castle needs
those names. They have a marker field, and nothing else may be in them.
"""
import re
import sys
import zipfile
from pathlib import Path
from typing import NamedTuple

from verify_sora_numbers import Dex

REMOVED = Path(__file__).resolve().parents[2] / 'buildSrc/src/main/resources/bouncy-castle-removed.txt'


class Part(NamedTuple):
    names: str        # What names the part, in any spelling.
    stays: str = ''   # The full names and texts that other classes of Bouncy Castle still contain.
    tables: tuple = ()  # (bytes in a number, the first numbers of a table)


# Kalyna and Kupyna, by the same authors, calculate with the same tables. If one of them is put back, only
# names can find the other.
KALYNA_TABLES = ((1, 'a8435f066b756c5971df879517f0d809'), (1, 'cebbeb92eacb13c1e93ad6b2d29017f8'))
PARTS = {
    'PhotonBeetle': Part(
        r'photon.?beetle',
        tables=((1, '0103070e0d0b060c0902050a'), (1, '0e0c080102040903060d0a05'))),
    'Elephant': Part(
        r'elephant',
        tables=((1, 'eeedebe0e2e1e4efe7eae8e5e9ece3e6'), (1, '01828a008b0181098a88090a8b8b8903'))),
    'GIFT-COFB': Part(r'gift.?cofb'),
    # The provider's list of digests and the object identifiers.
    'Kupyna': Part(r'dstu.?7564|kupyna', r'DSTU7564|dstu7564(digest|mac)_\d+', KALYNA_TABLES),
    # R8 could give something the short name "zuc", so more has to follow.
    'ZUC': Part(
        r'zuc[ _-]?(\d|iv|mac|engine)',
        tables=((1, '3e725b47cae0003304d1549809b96dcb'), (1, '55c263713bc847869f3cda5b29aafd77'),
                (2, 'd744bc266b625e138957e2353571af09784d132fc46bf11a265e4d3c9a78ac47'))),
    # The provider still registers these algorithms, but by the name of a class that is not there.
    # BcDefaultDigestProvider would create the two digests; nothing in the app uses it.
    'Streebog': Part(
        r'streebog|stribog|3411.?2012|(digest|hashmac|keygenerator)2012|ecgost2012signaturespi|ecvko(256|512)',
        r'(Alg\.Alias\.)?(MessageDigest\.)?GOST-?3411-2012-(256|512)(WITH(EC)?GOST3410-2012-(256|512))?'
        r'|gostr3411-2012-(256|512)|GOST3411_2012_(256|512)'
        r'|\$?(Digest|HashMac|KeyGenerator)2012_(256|512)|ECVKO(256|512)'
        r'|org\.bouncycastle\.jcajce\.provider\.asymmetric\.ecgost12\.'
        r'(ECGOST2012SignatureSpi(256|512)(\$noneGost2012_(256|512))?|KeyAgreementSpi\$ECVKO(256|512))'
        r'|Lorg/bouncycastle/crypto/digests/GOST3411_2012_(256|512)Digest;'
        r'|Lorg/bouncycastle/jcajce/provider/digest/GOST3411\$(Digest|HashMac|KeyGenerator)2012_(256|512);'
        r'|Lorg/bouncycastle/jcajce/provider/asymmetric/ecgost12/KeyAgreementSpi\$ECVKO(256|512);',
        ((1, 'b1085bda1ecadae9ebcb2f81c0657c1f'),
         (8, 'd01f715b5c7ef8e616fa240980778325a8a42e857ee049c8'),
         (8, 'de553f8c05a811c81906b59631b4f565436e70d6b1964ff7'))),
    # The provider's list of ciphers, the object identifiers, and the general modes that name the standard.
    'Kalyna': Part(
        r'dstu.?7624|kalyna',
        r'DSTU7624|dstu7624[a-z]+_\d+|dstu7624Engine|Nb = 4 is recommended by DSTU7624 but .*'
        r'|DSTU7624Engine\.java|Lorg/bouncycastle/crypto/engines/DSTU7624Engine;',
        KALYNA_TABLES),
    # Bouncy Castle's own classes for the sizes and keys stay, because the provider creates them when it starts.
    # Google's icons have bikes too, so this names the removed classes and the registered algorithms.
    'BIKE': Part(
        r'bike.?(engine|ring|utils|kemgen|kemext|keypairgen|keygen|cipherspi)|[./]bike(;|\$|$)',
        r'bikeEngine|BIKEEngine\.java|Lorg/bouncycastle/pqc/legacy/bike/BIKEEngine;'),
}
# Hashes that D8 and R8 write into names and notes, where any letters can meet by chance.
GENERATED = re.compile(r'\$r8\$lambda\$[\w-]{27}$|~~~\{')
# Classes on the list whose name FileXplorer uses again, with every member of the new class.
REPLACED = {'org/bouncycastle/crypto/engines/DSTU7624Engine': ['<init>()V', 'FILEXPLORER_REPLACEMENT:Z'],
            'org/bouncycastle/pqc/legacy/bike/BIKEEngine': ['<init>(IIIIII)V', 'FILEXPLORER_REPLACEMENT:Z']}
ROMULUS = 'Lorg/bouncycastle/crypto/engines/RomulusEngine;'
ROMULUS_TABLE = (1, '654c6a424b63436b55755a7a')


def removed_parts(text):
    """{part: [class names with slashes]}"""
    parts = {}
    for line in text.splitlines():
        if line.startswith('['):
            classes = parts.setdefault(line.strip('[]'), [])
        elif line and not line.startswith('#'):
            classes.append(line)
    return parts


def spellings(table):
    """The bytes of a table for each size of number that can hold it: a byte array may become an int array."""
    size, numbers = table[0], bytes.fromhex(table[1])
    for wider in (1, 2, 4, 8):
        if wider >= size:
            yield b''.join(numbers[i:i + size].ljust(wider, b'\0') for i in range(0, len(numbers), size))


def contains(files, table):
    return any(spelling in data for spelling in spellings(table) for data in files)


def read(files):
    """All strings, which include every class and member name, and the names of the classes in the files."""
    strings, classes = set(), set()
    for data in files:
        dex = Dex(data)
        table = []
        for index in range(dex.uint(56)):
            _, start = dex.uleb(dex.uint(dex.strings + 4 * index))
            # DEX has its own form of UTF-8, which is not always valid. It does not matter for the names.
            table.append(data[start:data.index(b'\0', start)].decode('utf-8', 'replace'))
        strings.update(table)
        for offset in range(dex.classes, dex.classes + 32 * dex.class_count, 32):
            classes.add(table[dex.uint(dex.types + 4 * dex.uint(offset))])
    return strings, classes


def verify(apk, removed=None):
    if removed is None:
        removed = removed_parts(REMOVED.read_text())
    with zipfile.ZipFile(apk) as archive:
        files = [archive.read(name) for name in archive.namelist() if re.fullmatch(r'classes\d*\.dex', name)]
    strings, classes = read(files)
    if ROMULUS not in classes or not contains(files, ROMULUS_TABLE):
        raise ValueError('Cannot find Romulus, which this check uses to show that its searches work')
    # Most strings name no part. One search for all of them is much faster than one for each part.
    anything = re.compile('|'.join(part.names for part in PARTS.values()), re.IGNORECASE)
    strings = sorted(text for text in strings if anything.search(text) and not GENERATED.match(text))
    # The tables of a part that is not on the list may be there, also when a removed part shares them.
    present = {table for name, part in PARTS.items() if name not in removed for table in part.tables}
    problems = []
    for name, listed in removed.items():
        part = PARTS[name]
        for text in strings:
            if re.search(part.names, text, re.IGNORECASE) and not re.fullmatch(part.stays, text):
                problems.append(f'{name}: {text[:200]!r}')
        # Another class may refer to a removed one, but the class itself must not be there.
        problems += [f'{name}: class {c}' for c in listed if f'L{c};' in classes and c not in REPLACED]
        for c in REPLACED.keys() & set(listed):
            found = [members for data in files for members in Dex(data).definitions(f'L{c};')]
            if found != [REPLACED[c]]:
                problems.append(f'{name}: class {c} is not FileXplorer\'s empty replacement')
        problems += [f'{name}: table {table[1]}' for table in part.tables
                     if table not in present and contains(files, table)]
    if problems:
        raise ValueError('The APK contains removed parts of Bouncy Castle. See docs/development.md.\n'
                         + '\n'.join(problems))
    print(f'Verified that {", ".join(removed)} are not in {len(files)} DEX files')


def main(path):
    path = Path(path)
    apks = sorted(path.glob('*.apk')) if path.is_dir() else [path]
    if not apks:
        raise ValueError(f'No APK in {path}')
    for apk in apks:
        verify(apk)


if __name__ == '__main__':
    main(sys.argv[1])
