# Archive test fixtures

`header-encrypted.7z` (200 bytes) is a 7z archive whose header is AES-encrypted
(`kEncodedHeader`), so even listing it needs the password. Commons Compress cannot
write one. It holds one member, `note.txt`, containing `hidden`. The password is
`fixture-pw`.

Generated with py7zr 1.1.4 in a throwaway virtual environment outside the repository:

```sh
python3 -m venv /tmp/venv && /tmp/venv/bin/pip install py7zr==1.1.4
/tmp/venv/bin/python -c 'import py7zr; z = py7zr.SevenZipFile("header-encrypted.7z", "w", password="fixture-pw", header_encryption=True); z.writestr("hidden", "note.txt"); z.close()'
```
