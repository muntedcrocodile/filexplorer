# Device testing procedure

How to test FileXplorer on a real phone. The scenarios are in the
[smoke test](smoke-test-build.md) and the [full acceptance plan](full-acceptance.md).
The [device testing rules](../../AGENTS.md#device-testing) apply to every session.

"The test phone" is the phone you use for this. It should hold nothing that can't be lost, but
treat what is on it with care all the same. Two machines are involved, and they can be the same
one:

- The **coordinating machine** holds the repository, gets the APK, builds the fixtures and keeps
  the results.
- The **device host** has the phone attached with adb. It only runs device work: no builds and no
  test suites.

In the commands, replace anything in `<angle brackets>`. `<package>` is
`dev.muntedcrocodile.filexplorer`.

## Rules

1. Take exclusive use of the phone for the whole session, before the first command, also for checks
   that only read. If someone else is using it, wait. Never force access.
2. Launch the app, tap, type and take screenshots with a UI automation tool or by hand. Use
   `adb -s "$ANDROID_SERIAL"` for installs, logs, `ps`, `push`, `pull` and checks on files.
3. Release the phone when done, after an error, and before waiting for an answer.
4. Never run `adb kill-server`, `adb reconnect` or `adb root`. Nothing here needs root.
5. Never reboot without approval from the phone's owner.
6. Never uninstall the app or clear its data before the [data copy](#copy-the-apps-data-first) is
   complete, checked and off the phone. Uninstall only where a scenario says so, and only this app
   and its test package. Other packages can have a similar, longer name.
7. Stay inside `<fixture-root>`, which is `/sdcard/FileXplorerFixtures/`. Change files only in
   `<fixture-root>/test-work/`. The one exception is the backup file in `/sdcard/Download/` that
   U23 to U25 use.
8. List every bookmark, connection, tab, preset, draft and job that the run adds to the app, and
   remove them at the end. Leave other entries alone.
9. Never kill processes by pattern or name. Stop only what you started, by its recorded process ID.
10. Report what actually ran. If a result is uncertain, mark it "unclear". Don't repeat a failed
    check until it passes; say how many tries it took. A result on one OS says nothing about
    another, such as GrapheneOS.

### Changes that need approval first

Some scenarios change a setting of the phone or the app. They stay in the plan, with these
conditions: whoever runs the session approves each change, you record the old value first, and you
restore it straight after the scenario, even if the scenario fails.

| Change | Restore |
|---|---|
| `settings put system accelerometer_rotation` and `user_rotation` | the recorded values |
| `wm density <dpi>` for a 360 dp wide screen: the screen width in pixels × 160 ÷ 360 | `wm density reset`, or the recorded override |
| `cmd uimode night no` or `yes` | the recorded value |
| Gesture or 3-button navigation | the recorded choice |
| TalkBack on | TalkBack off, and the recorded accessibility services |
| Notification or all-files permission revoked | the recorded grant |
| `appops set <package> START_FOREGROUND ignore` | the recorded mode |
| `device_config put activity_manager data_sync_fgs_timeout_duration <ms>` | the recorded value, or `device_config delete` if it was unset |
| Storage filled with a filler file | delete the file at once |
| Files in the app's private folder replaced or added | the backup made first |

A reboot, a second keyboard app, an SD card and a cloud document provider need the **phone's
owner**.

## Copy the app's data first

Do this before **every** uninstall of the app and before every "clear data", whatever build is
installed. Both delete all the app's data for good. No root is needed, because the app can read its
own folder.

1. The app needs file access, so that its terminal can write to shared storage. In the app's own
   terminal, in a tab that shows a folder on the phone, run:

   ```bash
   cd ~/../..
   ls -laR . > /sdcard/FileXplorerFixtures/test-work/appdata-list.txt
   tar -cf /sdcard/FileXplorerFixtures/test-work/appdata.tar .
   ```

2. Take a screenshot and record every error that `tar` prints. Errors about files in `./cache` and
   `./code_cache` don't matter, because those are temporary. **Any other error makes the copy
   incomplete**, even though `tar` saves the rest. For "Permission denied", enter `chmod 600` and the
   file's path, or `chmod 700` for a folder, delete both files and start again at step 1.
3. Pull both files off the phone with `adb pull`, into a private folder (mode 700). Compare the
   SHA-256 on the phone and on the computer.
4. Compare the tar's own list (`tar -tvf appdata.tar`) with the file list: every file and folder,
   with sizes. Only files in `./cache` and `./code_cache` may be missing or different. If another
   file changed while the copy was made, delete both files and start again at step 1.
5. Delete both files from the phone. Any app with file access can read them there.

**Saved server passwords and private keys don't survive an uninstall or a "clear data", even with a
complete copy.** The copy holds them only encrypted, and Android deletes their key in its Keystore
together with the app's data. Before you go on, make sure that whoever needs them has them elsewhere.

**If the copy stays incomplete, or the terminal doesn't work, stop. Don't uninstall. Ask whoever
runs the session. Nobody can accept a gap outside the two cache folders.**

Look only at names and sizes in the copy. Never open drafts, keys or other private contents, and
never publish the copy.

For repeated runs of the same automatic test, whoever runs the session can approve one copy before
the first uninstall instead of one before each. That holds only while you keep exclusive use of the
phone and nothing but the test has opened the app.

## Prepare on the coordinating machine

1. **Get the APK.** It is one of these:
   - **A signed APK from CI.** Download it with its checksums and check both:

     ```bash
     gh release download <tag> --dir <apk-dir>
     (cd <apk-dir> && sha256sum -c SHA256SUMS)
     apksigner verify --print-certs <apk-dir>/filexplorer-arm64-v8a.apk
     ```

     The signer's SHA-256 must equal `certificateSha256` in
     [distribution-signing.json](../../distribution-signing.json).
   - **The two smoke APKs**, for the [automatic tests](smoke-test-build.md#part-b-automatic-tests):
     `app-smoke.apk` and `app-smoke-androidTest.apk`. See [below](#build-the-smoke-apks).

   Record each APK's SHA-256, version code and source commit.
2. **Build the local fixtures** from [test-fixtures/device](../../test-fixtures/device/README.md).
   This gives `FileXplorerFixtures.tar` and `FileXplorerFixtures.manifest.sha256`.
3. **Copy to the device host:** the APKs, both fixture files, `tools/device/` and these documents.
   Check the SHA-256 of the APKs and the tar on both machines.

### Build the smoke APKs

The `smoke` build is shrunk like a release, but signed with a debug key, so that a test package can
drive it. The repository builds it for x86_64 emulators only. For an ARM64 phone, change `x86_64`
to `arm64-v8a` for the smoke build in `app/build.gradle.kts`, `terminal/build.gradle.kts` and
`shell-runtime/build.gradle.kts`, in a separate checkout. Don't commit that change. Then:

```bash
./gradlew -PfilexplorerSmoke=true :app:assembleSmoke :app:assembleSmokeAndroidTest
```

Android refuses to install a build over one that was signed with another key. That is so between a
smoke build and a release, and between releases signed with different keys. Then the only way is a
data copy, an uninstall and a fresh install.

## Start a session

Set these in the session. Keep `EVIDENCE_DIR` outside any repository.

```bash
export ANDROID_SERIAL=<serial from adb devices>
export EVIDENCE_DIR=<new private directory>
export FX_CERT_SHA256=<certificateSha256>   # only if distribution-signing.json wasn't copied
```

1. Record the phone and the installed app: `tools/device/identity.sh start`.
2. If the app is installed, look for leftover processes before and after a force-stop:

   ```bash
   tools/device/app-processes.sh start-before no-orphans
   adb -s "$ANDROID_SERIAL" shell am force-stop dev.muntedcrocodile.filexplorer
   sleep 5
   tools/device/app-processes.sh start-after none
   ```

   If anything survives the force-stop, **stop and report**. Clearing it needs a reboot, which
   needs approval. Without the app, the script says "not installed" and there is nothing to check.
3. Check that `<fixture-root>` doesn't exist yet. If it does and this run didn't create it, stop
   and ask. Then unpack and verify:

   ```bash
   adb -s "$ANDROID_SERIAL" shell ls -d /sdcard/FileXplorerFixtures   # expect "No such file"
   adb -s "$ANDROID_SERIAL" shell -T 'tar -xf - -C /sdcard' < FileXplorerFixtures.tar
   adb -s "$ANDROID_SERIAL" shell mkdir /sdcard/FileXplorerFixtures/test-work
   ```

   Android's shared storage refuses names that contain `"`. So `tar` reports an error for
   `Workspace/Unusual names/"quoted" name.txt` and exits 1. Then [check the
   fixtures](#check-the-fixtures) with the label `start`. If the phone refuses any other name, record
   which one and mark the scenarios that use it "unclear".
4. Start the log: `tools/device/logcat.sh start <label>`. This clears the phone's log buffers.

### Check the fixtures

Run this in the folder that holds the manifest. The label is `start` or `end`:

```bash
manifest=FileXplorerFixtures.manifest.sha256
out=$EVIDENCE_DIR/fixtures-<label>
adb -s "$ANDROID_SERIAL" shell -T 'cd /sdcard/FileXplorerFixtures && sha256sum -c -' \
  < "$manifest" > "$out.txt"
adb -s "$ANDROID_SERIAL" shell 'cd /sdcard/FileXplorerFixtures && find . -type f' |
  sed 's|^\./||' | grep -v '^test-work/' | LC_ALL=C sort > "$out-names.txt"
echo "$(grep -c ': OK$' "$out.txt") of $(wc -l < "$manifest") files are OK"
cut -c67- "$manifest" | LC_ALL=C sort | diff - "$out-names.txt"
adb -s "$ANDROID_SERIAL" shell ls -d /sdcard/FileXplorerFixtures/Workspace/copy-target
```

It passes only if all of this is so:

- The number of files that are OK is the manifest's number **minus one**. A lower number means a
  changed or missing file, or a check that was cut off.
- `diff` prints one difference, the line `< Workspace/Unusual names/"quoted" name.txt`. A line with
  `>` is a file that wasn't there before.
- The empty folder `Workspace/copy-target` exists. The manifest lists only files.

## Evidence

- Take one screenshot per step, named after the scenario ID, such as `S16-confirm.png`.
- For file operations, also save `ls -ln` and `sha256sum` output from adb.
- Finish every log capture with `logcat.sh stop <label>` and `crash-scan.sh <label>`. The stop
  also saves the crash buffer. Use a new label for each capture.
- Write one line per scenario: `<ID> PASS|FAIL|UNCLEAR: what was seen, and the evidence files`.
- A crash or an "app not responding" message (ANR) in FileXplorer is a FAIL for the scenario that
  caused it, even if the bug is already known. Relaunch the app, start a new log label and carry on.
- Don't capture other files, bookmarks or connections on the phone beyond what a scenario needs.
  Never put passwords in evidence. Evidence is private and doesn't go in the repository.

The app's private state can't be read through adb: the release build isn't debuggable and
backups are off. Use the app's own screens. The app's local terminal runs as the app, so it can
list its own files: `~/..` is the app's `files` folder, and `~/../..` holds all its data. Outside
the data copy, use it only for names, sizes and hashes of test entries.

`adb input text` can't type non-ASCII characters. Copy such text from the app and paste it. Some
overlays may be missing from the accessibility tree, so check those by screenshot. The text in the
terminal is never in it.

The on-screen keyboard often covers the button you need next, and it stays open after you leave the
editor or the terminal. Hide it with the arrow at its bottom left.

### Double taps

Send two taps to the same place, and measure the real time from the first press to the second in
the phone's input events, for example with `adb -s "$ANDROID_SERIAL" shell getevent -lt`. Record
that number, not the one you aimed for. 100, 200 and 300 ms are what a person does. If your tool
can't reach a gap, say so.

### Helper scripts

They exit 0 for pass, 1 for fail and 2 for "could not tell", which you record as unclear. They
never overwrite evidence, so use a new label for each run.

| Script in `tools/device/` | Use |
|---|---|
| `identity.sh LABEL [APK]` | Phone, OS and installed app. With an APK, compares it with the installed one and checks the signer if `apksigner` is available. |
| `app-processes.sh LABEL none` | No process with the app's uid. |
| `app-processes.sh LABEL app-only` | Only the app itself, with no shells or forks. |
| `app-processes.sh LABEL no-orphans` | Child processes are fine, but none that lost its parent. |
| `logcat.sh start\|stop LABEL` | Capture the log. Clears the buffers at the start. |
| `crash-scan.sh LABEL` | Find app crashes, native crashes and ANRs in a stopped capture. |
| `app-state.sh snapshot LABEL` | Installation facts adb can read: uid, signer, install time, permissions. |
| `app-state.sh compare BEFORE AFTER` | After an update with the same key: same installation, newer version. |
| `remote-route-up.sh`, `-check.sh up\|down`, `-down.sh` | The device host's half of the remote route. |
| `remote-route-stall.sh start\|end` | Stalls the route's connections, or lets them go on. |

`identity.sh` compares the signer with the release key. A smoke APK has a debug key, so turn that
part off: `APKSIGNER=none tools/device/identity.sh <label> app-smoke.apk`.

## Remote fixture route

Remote scenarios use the disposable servers in
[test-fixtures/protocols](../../test-fixtures/protocols/README.md). They listen only on the
coordinating machine's loopback address, and the phone reaches them like this:

```text
phone 127.0.0.1:<port>  --adb reverse-->  device host 127.0.0.1:<port>
  --forwarder-->  coordinating machine <port> on a private network  -->  127.0.0.1:<port>
```

Any private network between the two machines will do, such as a VPN. The
commands below show [Tailscale](https://tailscale.com/) as an example. If the servers run on the
device host itself, you need neither the network nor the forwarder: one `adb reverse` per port is
enough. The helper scripts don't cover that case.

| Variable | Default | Service |
|---|---|---|
| `FX_PORT_SSH` | 22222 | SFTP and SSH terminal |
| `FX_PORT_SFTP` | 22223 | SFTP without a shell |
| `FX_PORT_SMB` | 24445 | SMB, share `files` |
| `FX_PORT_WEBDAV` | 24443 | HTTPS WebDAV |
| `FX_PORT_SFTPGO` | 22224 | SFTPGo, SFTP with a key only |
| `FX_PORT_RCLONE` | 22225 | rclone, SFTP with a key only |

While the route is up, **every device on that private network can reach these ports**. So use only
the fixtures' throwaway credentials, and keep the route up only during a run. Never open the ports
to the internet, for example with Tailscale Funnel.

### Bring it up

1. On the coordinating machine, start and check the servers:

   ```bash
   cd test-fixtures/protocols
   ./fixture.sh doctor && ./fixture.sh init && ./fixture.sh up && ./fixture.sh smoke
   ./fixture.sh endpoints
   ```

   Skip `init` if the fixtures are already initialised.
   If Docker says the address pool overlaps, set `FIXTURE_SUBNET` to a free private range for every
   `fixture.sh` command of the run, as the fixture README describes.
2. Offer the six ports on the private network. With Tailscale, save `tailscale serve status` first.
   If one of the ports is already listed, stop and ask. Then, for each port:

   ```bash
   tailscale serve --bg --tcp=<port> tcp://127.0.0.1:<port>
   ```

   If you moved the servers' own ports with `FIXTURE_PORT_SSH` and the like, set those variables for
   every `fixture.sh` command and use the moved port in the `tcp://` part.
3. In the device session, name the coordinating machine and run the helper:

   ```bash
   export FX_FIXTURE_HOST=<coordinating machine on the private network>
   tools/device/remote-route-up.sh
   ```

   It starts a forwarder that listens on 127.0.0.1 only, records its process ID, adds one
   `adb reverse` entry per port and checks that the right kind of server answers on each. It needs
   `python3`. It refuses ports that are already in use and removes its own entries if a step fails.

### Credentials

The user name is `fixture`. The password is in `test-fixtures/protocols/.state/secrets/password`
on the coordinating machine. Send it to the device session privately and never write it in a
report, a screenshot name or a log. Compare the host key fingerprints the app shows with
`./fixture.sh endpoints`.

WebDAV needs the fixtures' own certificate authority, `.state/trust/ca.crt`. Push it to
`<fixture-root>/test-work/ca.crt` and load it in the connection form. Don't add it to the phone's
trust store. For the key sign-in, push `.state/secrets/client_key_encrypted` the same way and
delete it straight after. Its passphrase is in `.state/secrets/key-passphrase`.

### Stall a connection

Some scenarios need a server that stops answering while the connection stays open. This pauses the
forwarder that `remote-route-up.sh` started, and nothing else:

```bash
tools/device/remote-route-stall.sh start
tools/device/remote-route-stall.sh end
```

This stalls all six ports, and `remote-route-check.sh up` fails until the stall ends. Always end
the stall, even after a failure.

To stall at the moment when a Replace has moved the original out of the way, let the script wait
for its backup file. Start this before you answer the question with **Replace**:

```bash
dir=/sdcard/FileXplorerFixtures/test-work/<folder>
tools/device/remote-route-stall.sh start --when-backup "$dir"
adb -s "$ANDROID_SERIAL" shell ls -la "$dir"
```

The pause worked only if the last listing still shows a `.fx-backup-` file and the original name is
missing.

### Take it down

Do this after every run, including a failed one. Remove only your own entries. Never run
`tailscale serve reset` or `adb reverse --remove-all`, because other services can share both.

1. In the device session, before you release the phone: `tools/device/remote-route-down.sh`. It
   removes the recorded `adb reverse` entries, stops the forwarder by its recorded process ID and
   checks that the ports are gone. It is safe to run twice while you hold the phone.

   If it says that entries may still be on the phone, run it again. If that doesn't help, list the
   entries. Remove a line only if it ends in `tcp:<port> tcp:<port>` for a port in
   `$EVIDENCE_DIR/remote-route/reversed-ports`, one port at a time. Then run the script again:

   ```bash
   adb -s "$ANDROID_SERIAL" reverse --list
   adb -s "$ANDROID_SERIAL" reverse --remove tcp:<port>
   ```

   If you released the phone or lost it in between, someone else may have added the same ports
   since. Then list the entries and ask before you remove any or run the script again.
2. On the coordinating machine, for each port: `tailscale serve --tcp=<port> off`.
3. Run `tailscale serve status` again. The six ports must be gone and every other line the same
   as in the saved copy. Then stop the servers with `./fixture.sh stop`.
4. Record both checks in the results. If a port is still there, the run isn't finished.

## End a session

1. Remove the test entries from the app, using the list made during the run.
2. Stop the log and run `crash-scan.sh`.
3. Force-stop the app, wait 5 seconds and run `app-processes.sh end none`.
4. Restore every changed setting and check its value.
5. [Check the fixtures](#check-the-fixtures) again, with the label `end`. Then delete them:
   `adb -s "$ANDROID_SERIAL" shell rm -r /sdcard/FileXplorerFixtures`. Use this exact path, and
   only if this run created it.
6. Take the remote route down if it was up.
7. Release the phone.
8. Copy `EVIDENCE_DIR` to the coordinating machine and compare the archive's SHA-256 on both
   machines. Then delete the evidence, APKs and fixtures from the device host.

The report gives the phone model, OS build, APK SHA-256, version code and signer, then the
result of every scenario, what was left on the phone, and anything that needs a decision. Before
any part of it is published, remove serial numbers, names, addresses and pictures of other apps.
