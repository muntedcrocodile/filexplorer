# FileXplorer completion requirements

Instructions for coding agents working for the maintainer, who is "the user" below.
If you want to contribute, start with [CONTRIBUTING.md](CONTRIBUTING.md).

The user explicitly requires all three steps below. Keep this checklist until every
step is actually complete; resume unfinished work across turns and compactions.

- [ ] **1. Complete the implementation.** Deliver the full agreed scope in
  [the v1 specification](docs/specifications/filexplorer-v1.md), including accepted ADRs and later user
  corrections. Resolve remaining production integration, lifetime, recovery,
  managed-input and private-descriptor safety gates. Passing bounded tests or
  retaining a promised feature as unsupported does not establish full completion.
  Apply these gates to the [ADR-0012 rebuild](docs/adr/0012-rebuild-the-application-layer.md),
  including the direct storage backends, job journal, staged inputs and session
  resources. Retiring the old proof machinery does not clear any safety gate.
- [ ] **2. Test the completed application on an Android phone.**
  Follow the [device testing rules](#device-testing) below. Test controlled
  fixtures, preserve the user's data and record the actual device/OS, APK
  identity, executed scenarios and results. Release the device after testing.
  Compile-only instrumentation is not device acceptance or GrapheneOS proof.
  Isolated Android native tests passed on an earlier test setup. They cover only
  those parts. Completed-application acceptance is still required.
- [x] **3. Install repository CI that builds main automatically and provide the
  Obtainium update link.** Build and publish a genuinely installable signed ARM64
  APK with a stable application/signing identity and increasing version code;
  verify the main-triggered workflow and downloadable update artifact. Keep
  signing secrets outside Git. Give the user the exact usable URL.
  Evidence: tag `v1.0.0` on ee8ebec8. Pushes to `main` are built automatically. The release run
  52255845242 built the APK and signed it with the key of `v0.2.1`. It was installed over 0.2.1 on
  a phone, and the version code went from 201000 to 1000000. The link for Obtainium is
  `https://github.com/muntedcrocodile/filexplorer`. The update went over adb, not through Obtainium.

Do not mark a step complete without its corresponding evidence. Keep concrete
remaining work and validation in repository review documents. Continue independent
work while a question is pending; record any routine assumption. Never infer new
security consent, weaken original evidence or fabricate successful acceptance to
clear a blocker.

## Device testing

These rules apply to every test on a real phone. How to reach the test phone is
not part of this repository.

1. Use an APK built by CI or on a development machine. Record its version code and
   SHA-256.
2. Take exclusive use of the phone before the first command, including read-only
   checks. If someone else is using it, wait. Never force access.
3. Record the OS and its version, from the phone itself. A result on one OS says
   nothing about another.
4. Use fixtures made for the test. Leave the user's files, app data and settings
   alone.
5. Record what was run and what happened, including failures and anything skipped.
6. Release the phone when done, after an error, and before waiting for an answer.

## Working in this repository

- Read [CONTRIBUTING.md](CONTRIBUTING.md) for building, testing, code style and pull
  requests, and the [glossary](GLOSSARY.md) for the words to use.
- Read the [decision records](docs/adr/) for the area you change.
- A new visual design needs the maintainer's approval first. Using the existing
  controls in the existing look does not.
- Never commit secrets, signing data, personal data, host names, network addresses or
  paths from your own machine. This includes test reports, logs and screenshots.
- Never publish a release, change repository settings or rewrite history unless the
  maintainer asks for it.
