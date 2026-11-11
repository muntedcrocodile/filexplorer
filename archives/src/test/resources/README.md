# Owned real7z fixtures

Generated with scoped Debian7zip25.01+dfsg-1~deb13u2 (not packaged in the app).
Public disposable test password: FixtureOnly. Plain input hello.txt contains
`archive fixture: café 雪` followed by newline, with fixed2025-01-01 modification time.

Commands used:7z a -t7z -m0=lzma2:d=1m with:
- plain-aes.7z: -mhc=off -mhe=off -pFixtureOnly, hello.txt.
- hidden-aes.7z: -mhc=on -mhe=on -pFixtureOnly, hello.txt.
- encoded.7z: -mhc=on,20 similarly named owned text inputs to force header compression.

Encryption salt/randomness means regeneration is not asserted byte-reproducible;
these exact committed bytes are identified by SHA256:

f9ba82b7864d74f046ecd3847b344b017d1e75c5669868695d274e21865dd1d2 encoded.7z
f11922eba09048320b4733740c6da3a7a0e03e0f680e53667560afbcb59b4cc8 hidden-aes.7z
bd342c5e88ae85bccb7b64cda302c2f3fde8aff97e1edcfbaf747a802725ea39 plain-aes.7z

Hostile AES-power/dictionary variants are created in tests with correct recomputed
header CRCs and exercised only in killable JVM children. No real user secret,
protocol fixture credential, private key or third-party implementation source here.
