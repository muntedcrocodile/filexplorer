# SPDX-License-Identifier: AGPL-3.0-or-later
import io
import struct
import unittest
import zipfile

from verify_signing_block import DEPENDENCIES, MAGIC, block_ids, verify

V2, V3, PADDING = 0x7109871a, 0xf05368c0, 0x42726577


def signed(*ids, comment=b''):
    """A ZIP with a signing block spliced in before its central directory."""
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, 'w') as archive:
        archive.writestr('classes.dex', b'content')
        archive.comment = comment
    data = buffer.getvalue()
    end = data.rfind(b'PK\x05\x06')
    directory = struct.unpack_from('<I', data, end + 16)[0]
    pairs = b''.join(struct.pack('<QI', 4 + 5 + i, identifier) + b'v' * (5 + i) for i, identifier in enumerate(ids))
    size = struct.pack('<Q', len(pairs) + 24)
    block = size + pairs + size + MAGIC
    tail = bytearray(data[directory:])
    struct.pack_into('<I', tail, end - directory + 16, directory + len(block))
    return data[:directory] + block + bytes(tail)


class SigningBlockTest(unittest.TestCase):
    def test_lists_every_entry(self):
        self.assertEqual([V2, V3, PADDING], block_ids(signed(V2, V3, PADDING)))
        self.assertEqual([V2], block_ids(signed(V2, comment=b'note')))
        verify(signed(V2, V3, PADDING))

    def test_rejects_dependency_list_in_any_position(self):
        for ids in ((DEPENDENCIES, V2), (V2, DEPENDENCIES, PADDING), (V2, V3, DEPENDENCIES)):
            with self.subTest(ids=ids), self.assertRaisesRegex(ValueError, '0x504b4453'):
                verify(signed(*ids))

    def test_rejects_unsigned_zip(self):
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, 'w') as archive:
            archive.writestr('classes.dex', b'content')
        with self.assertRaisesRegex(ValueError, 'No APK signing block'):
            verify(buffer.getvalue())

    def test_rejects_malformed_input(self):
        good = signed(V2)
        first = good.index(struct.pack('<QI', 9, V2))
        overlong = good[:first] + struct.pack('<Q', 1 << 40) + good[first + 8:]
        size = good[:first - 8] + struct.pack('<Q', 1) + good[first:]
        for data, message in ((b'', 'No ZIP end'), (good[:-1], 'No ZIP end'),
                              (overlong, 'entry'), (size, 'Malformed APK signing block')):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                verify(data)


if __name__ == '__main__':
    unittest.main()
