# Contributing

FileXplorer is maintained by one person. Bug reports, fixes and ideas are welcome,
but replies can be slow, and some good ideas will be turned down to keep the app
small enough to look after.

Report security problems privately. See [SECURITY.md](SECURITY.md).

## Report a bug

Open a [bug report](https://github.com/muntedcrocodile/filexplorer/issues/new/choose).
The most useful reports have:

- the app version, from **Settings → About → About & licences** (**View → About & licences** in
  0.2.1);
- the Android version, the ROM and the device;
- where the files were: shared storage, a document folder, an archive, or a server
  and its protocol;
- the shortest list of steps that shows the problem, starting from a fresh tab;
- what you expected, and what happened instead, with the exact message shown.

Reproduce it with files you made for the purpose if you can. Before you post a
screenshot or a log, remove host names, user names, private paths and credentials.

## Suggest a change

Open an issue before you write a large change, so that you don't spend time on
something that won't be merged. Small fixes can go straight to a pull request.

The app has some fixed limits. It:

- runs on Android 15 or later, on ARM64, without root;
- needs no Google services and has no telemetry;
- connects only to servers the user has set up;
- shows what Android really allows. It does not invent paths, permissions or
  ownership that a location cannot report;
- never overwrites or deletes silently, and keeps the source of a move until the
  copy has been checked;
- gives the user a real shell, not a form that runs commands.

The [specification](docs/specifications/filexplorer-v1.md) lists what the app is
meant to do, and what is [out of scope](docs/specifications/filexplorer-v1.md#out-of-scope).

## Build and test

[docs/development.md](docs/development.md) lists the requirements (a Linux x86_64
machine, JDK 17, and set versions of the Android SDK, NDK and CMake), the modules and
the packaged shell. Then:

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :terminal:testDebugUnitTest
```

The first build also builds fish, atuin and a small Linux system, so it takes much longer and
needs a network connection. See [the packaged shell](docs/development.md#the-packaged-shell).
A debug build has the same package name as a release but a different signature. Android
will not install one over the other, and uninstalling deletes the app's settings.

Some tests are skipped unless their tools are present:

- The shell tests need our fish, built for this machine. See [the terminal's README](terminal/README.md#local-directory-synchronisation).
- The SFTP, SMB and WebDAV tests need the Docker servers in
  [test-fixtures/protocols](test-fixtures/protocols/README.md), and an environment
  variable. Once the servers are up, run this from the top of the repository:

  ```bash
  FILEXPLORER_REMOTE_FIXTURES=1 ./gradlew :app:testDebugUnitTest --tests '*.RemoteFixtureTest'
  ```

If you change `tools/ci` or `shell-runtime/tools`, also run:

```bash
python3 -m unittest discover -s tools/ci -p 'test_*.py'
python3 -m unittest discover -s shell-runtime/tools -p 'test_*.py'
```

CI runs all of these on every pull request, with the protocol servers and a short test
on an emulator.

## Send a pull request

- Branch from `main` and keep to one subject. Leave unrelated tidying out.
- Say what was wrong or missing, what you changed, and how you tested it. Name the
  device and Android version if you ran it on one.
- Add or change a test when behaviour changes. File operations, recovery, archives and
  connections especially need one.
- Include a screenshot for a visible change, using files that are safe to publish.
- Update the documentation if it is no longer true.

### Code

- Kotlin follows the official Kotlin style (`kotlin.code.style=official`). No formatter
  is enforced, so match the file you are editing.
- Start each new source file with `SPDX-License-Identifier: AGPL-3.0-or-later` in a
  comment.
- Tests live beside the code they cover, in the same package under `src/test`.
- Use the words in the [glossary](GLOSSARY.md) for names in code and documents.
- Text shown to the user is plain and exact. Say what happened and what they can do.
- Don't log file names, paths, host names or credentials.
- A new library needs a good reason and a licence that can be combined with the AGPL.
  Add its notice to `app/src/main/assets/notices/` and list it in `index.json` there, or
  the build fails. Add its checksum as described under
  [Gradle dependency verification](docs/development.md#gradle-dependency-verification).

### Commits

Write a short subject that says what the commit does, such as
"Keep job passwords until the job ends". Explain the reason in the body when it is not
obvious. Pull requests are merged with a merge commit, so tidy up your commits first.

## Design decisions

Decisions that are hard to reverse are recorded in [docs/adr](docs/adr/). Read the ones
for the area you are changing. If your change goes against one, say so in an issue
first. An accepted change of direction gets a new record; the old one is marked as
superseded.

## Licence

FileXplorer is licensed under the GNU Affero General Public License, version 3 or later
([LICENSE](LICENSE)).

Code copied from other projects keeps its own licence. See
[terminal/THIRD_PARTY.md](terminal/THIRD_PARTY.md) and
[app/THIRD_PARTY.md](app/THIRD_PARTY.md).
