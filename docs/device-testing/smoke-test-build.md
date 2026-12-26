# Smoke test

Checks that a new build installs on a clean phone, passes the automatic tests, and that its main
features work. Follow the [device procedure](procedure.md) throughout. Its rules apply to every
step.

| Part | Items | What |
|---|---|---|
| A, preparation | S01 to S04 | Phone, APKs, fixtures, fresh install |
| B, automatic tests | S05 | The whole test package on the fresh install |
| C, local | S06 to S24 | Main features, no servers needed |
| D, remote | S25 to S32 | Needs the [remote fixture route](procedure.md#remote-fixture-route). Without it, record "not run". |
| E, end | S33 to S35 | Always runs last |

Run the parts in order. Part B needs a fresh install that nobody has opened, so it comes first.

If the app crashes, mark the item FAIL, save the log, relaunch and carry on. Stop the whole run
only if an APK is the wrong one, data on the phone looks damaged, or an app process survives a
force-stop.

Parts A to E use the [two smoke APKs](procedure.md#build-the-smoke-apks) of the commit under test.
Their code is shrunk like a release, but they have a debug key. To check a signed release APK as
well, do [a second run](#a-second-run-on-a-signed-release) after part E.

`<fixture-root>` is `/sdcard/FileXplorerFixtures`. In the app, always enter it as
`/storage/emulated/0/FileXplorerFixtures`, because the app keeps the form you type. Everything the
run adds to the app has a name starting with "Test" or points into `<fixture-root>`.

The steps match the screens of FileXplorer 0.2.1. This page is a plan and holds no results.

| Run | Value |
|---|---|
| Date, tester | |
| Phone model, OS build | |
| Version, source commit | |
| SHA-256 of each APK | |
| Remote route used | yes / no |

## Part A: preparation

#### S01 Phone and leftover processes

1. Run `tools/device/identity.sh start`.
2. See whether the app or its test package is installed. Compare the whole name, because other
   packages can have a similar, longer one:

   ```bash
   adb -s "$ANDROID_SERIAL" shell pm list packages | tr -d '\r' |
     grep -xE 'package:dev\.muntedcrocodile\.filexplorer(\.test)?'
   ```

3. If the app is installed, run the leftover process check from
   [Start a session](procedure.md#start-a-session): `start-before`, force-stop, `start-after`.

- **Expect:** The model and OS build are those of the phone you meant to use. `start-after` passes
  with no process left. If one survives, stop the run.
- **Evidence:** `identity-start.txt`, the package list, `processes-start-before.txt`,
  `processes-start-after.txt`.
- **Result:** pass / fail / unclear

#### S02 The right APKs

1. Compare the SHA-256 of both smoke APKs on the coordinating machine and the device host.
2. Record the commit they were built from, and list the tests that this commit contains:

   ```bash
   git grep -A1 -E '@Test' <commit> -- app/src/androidTest
   ```

- **Expect:** The SHA-256 values are equal on both machines. The list is the one to check in S05.
- **Evidence:** Hashes, commit and test list in `S02-apks.txt`.
- **Result:** pass / fail / unclear

#### S03 Fixtures on the phone

1. Unpack and check the fixtures as in [Start a session](procedure.md#start-a-session).
2. Create the working files:

   ```bash
   adb -s "$ANDROID_SERIAL" shell 'cd /sdcard/FileXplorerFixtures/test-work && mkdir -p many-src many-dst files move-dst arch &&
     i=1; while [ $i -le 3000 ]; do echo "small file $i" > many-src/f$i.txt; i=$((i+1)); done
     echo "Test note, first line" > draft-note.txt
     cp "../Documents/Packing list.txt" files/copy-me.txt
     cp "../Documents/Reading notes.txt" files/move-me.txt
     echo "delete me" > files/delete-me.txt
     cp "../Documents/Tomato soup.md" files/edit-me.md
     cp "../Documents/Packing list.txt" "../Documents/Reading notes.txt" arch/
     ls many-src | wc -l; ls -ln . files arch; sha256sum files/* arch/*'
   ```

   This takes about a minute.

- **Expect:** The [fixture check](procedure.md#check-the-fixtures) passes, and `many-src` has 3000
  files.
- **Evidence:** `fixtures-start.txt`, `fixtures-start-names.txt`, and the command output as
  `S03-files.txt`.
- **Result:** pass / fail / unclear

#### S04 Fresh install

1. If the app is installed: make the [data copy](procedure.md#copy-the-apps-data-first) first. If it
   is incomplete, stop. Then, with approval, uninstall the app and its test package:

   ```bash
   adb -s "$ANDROID_SERIAL" uninstall dev.muntedcrocodile.filexplorer
   adb -s "$ANDROID_SERIAL" uninstall dev.muntedcrocodile.filexplorer.test
   ```

2. Install both APKs. **Don't open the app.**

   ```bash
   adb -s "$ANDROID_SERIAL" install app-smoke.apk
   adb -s "$ANDROID_SERIAL" install app-smoke-androidTest.apk
   APKSIGNER=none tools/device/identity.sh installed app-smoke.apk
   ```

- **Expect:** Both installs print `Success`. The installed APK's SHA-256 equals the smoke APK's.
- **Evidence:** If there was a data copy: its SHA-256 and the comparison, without its contents.
  Install output, `identity-installed.txt`.
- **Result:** pass / fail / unclear

## Part B: automatic tests

#### S05 The whole test package

1. Stop every UI automation helper on the phone, by its recorded process ID. Android lets only one
   program at a time hold its `UiAutomation` service, and the tests need it. If a helper still holds
   it, the run dies with "UiAutomationService … already registered!" before it has tested anything.
   That is not a fault of the app: stop the helper, run again and report both runs.
2. Switch the screen on and unlock the phone. Run `tools/device/logcat.sh start tests`.
3. Run **all** tests, without a class filter:

   ```bash
   adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
     dev.muntedcrocodile.filexplorer.test/androidx.test.runner.AndroidJUnitRunner \
     > "$EVIDENCE_DIR/S05-instrument.txt"
   ```

4. List every test by name with its status code:

   ```bash
   tr -d '\r' < "$EVIDENCE_DIR/S05-instrument.txt" | awk '
     /^INSTRUMENTATION_STATUS: class=/ { sub(/.*=/, ""); class = $0 }
     /^INSTRUMENTATION_STATUS: test=/ { sub(/.*=/, ""); test = $0 }
     /^INSTRUMENTATION_STATUS_CODE: / && $2 != 1 { print $2, class "#" test }'
   ```

5. Run `logcat.sh stop tests` and `crash-scan.sh tests`.

- **Expect:** Every test from S02 is listed **by name** with status code 0, and the output ends in
  `OK` with the same number of tests. These must be there:

  | Class in `dev.muntedcrocodile.filexplorer` | Test |
  |---|---|
  | `MinifiedSmokeTest` | `listOpenSearchAndStartShell` |
  | `MinifiedSmokeTest` | `fixedPatternsCompileOnAndroid` |
  | `MinifiedCryptoTest` | `cryptoProviderStarts` |

  A missing, skipped or ignored test is a FAIL, and so is `OK (0 tests)`, even though the run looks
  green. No crash or ANR.
- **If it fails:** keep the whole message. When a wait times out, the test puts a
  picture and a text file in `/sdcard/Android/media/dev.muntedcrocodile.filexplorer/`. Pull them
  before any uninstall, which deletes them.
- **Evidence:** `S05-instrument.txt`, the list from step 4, `crash-scan-tests.txt`.
- **Result:** pass / fail / unclear

## Part C: local

Choose every copy or move destination like this. The dialog preselects a tab's folder, which can be
the app's private folder, and **Browse…** can't get from there to shared storage:

- Select the tab at `<fixture-root>/Documents` in the dialog first, then tap **Browse…**.
- Go up with `../`, open the folder you want and tap **Use this folder**.
- Check the path shown under **Browse…**. Change no options unless the item says so.

#### S06 Open the app and allow file access

1. Run `tools/device/logcat.sh start local`. Open the app from its icon.
2. Tap **Grant** in the yellow bar and turn on **Allow access to manage all files**. Go back.

- **Expect:** No crash. The app opens on the test's own folder, whose name starts with `smoke`,
  because the test left that tab behind. On an install where the tests didn't run, it opens one tab
  at `/storage/emulated/0`. The bar with "All-files access is off: shared storage listings may be
  incomplete." goes away after the grant.
- **Evidence:** Screenshots before and after.
- **Result:** pass / fail / unclear

#### S07 Tabs, bookmark and view settings survive a force-stop

1. Tabs → **+ New tab**, then tap **Explore**. Go to `<fixture-root>/Documents` with More → **Go to
   local path…**. Tap **Bookmark** and save it.
2. Open a second new tab at `<fixture-root>/Workspace/readings`. Open View and switch to **Editing
   this tab only**. Set sizes to **Exact bytes**, time to **UTC** and order to **Files first**. Type
   `Test preset` as the preset name and tap **Save current**.
3. Wait 5 seconds. Force-stop the app with adb and open it again.

- **Expect:** Both tabs, the bookmark and `Test preset` are there. The readings tab shows exact bytes,
  UTC times and files first. The defaults for all tabs are unchanged.
- **Evidence:** Screenshots of the Tabs drawer, Locations, View and the listing, before and after.
- **Result:** pass / fail / unclear

#### S08 Unsaved draft survives a force-stop

1. Tap ⋮ beside `test-work/draft-note.txt` → **Edit as text**. Tap the empty last line and type
   `Test draft marker`. Don't save.
2. Wait 15 seconds, because the app saves drafts every few seconds. Force-stop the app, then check
   the file on disk:

   ```bash
   adb -s "$ANDROID_SERIAL" shell am force-stop dev.muntedcrocodile.filexplorer
   adb -s "$ANDROID_SERIAL" shell cat /sdcard/FileXplorerFixtures/test-work/draft-note.txt
   ```

3. Open the app, then Locations → **Recovery drafts…**. Check that the draft is listed.
4. Open the file with **Edit as text** and choose **Restore**. Save, and read the file again.

- **Expect:** After the force-stop the file has only its first line, and the draft is listed. After
  Save the file has both lines, and the draft is gone from the list.
- **Evidence:** Screenshots of the editor, the draft list and the question, and the file content
  both times.
- **Result:** pass / fail / unclear

#### S09 Paused copy goes on after a restart

1. In `test-work`, tick the box of `many-src`, tap **Copy** and choose `test-work/many-dst`.
2. Open Jobs. When the counter is between 200 and 1500 items, tap **Pause**. A folder of many small
   files is used because it copies slowly enough to pause in time.
3. Count the copied files twice, 10 seconds apart, and record when each was written:

   ```bash
   adb -s "$ANDROID_SERIAL" shell 'cd /sdcard/FileXplorerFixtures/test-work/many-dst; find . -type f | wc -l; sleep 10; find . -type f | wc -l'
   adb -s "$ANDROID_SERIAL" shell 'find /sdcard/FileXplorerFixtures/test-work/many-dst -type f -exec stat -c "%n %Z" {} +' | sort \
     > "$EVIDENCE_DIR/S09-paused.txt"
   wc -l < "$EVIDENCE_DIR/S09-paused.txt"
   ```

   The list must have as many lines as the two counts say. If not, make it again before you go on:
   with an empty or short list, step 6 proves nothing.

4. Force-stop the app and open it again. Open Jobs, wait 30 seconds and check that nothing was
   copied meanwhile.
5. Tap **Resume** and wait for it to finish. Note how long it takes. Allow up to an hour.
6. Compare the two folders, and check that the finished files weren't copied again:

   ```bash
   adb -s "$ANDROID_SERIAL" shell 'cd /sdcard/FileXplorerFixtures/test-work/many-src && find . -type f | sort | xargs sha256sum | sha256sum;
     cd ../many-dst/many-src && find . -type f | sort | xargs sha256sum | sha256sum; find . -type f | wc -l'
   adb -s "$ANDROID_SERIAL" shell 'find /sdcard/FileXplorerFixtures/test-work/many-dst -type f -exec stat -c "%n %Z" {} +' | sort \
     > "$EVIDENCE_DIR/S09-finished.txt"
   wc -l < "$EVIDENCE_DIR/S09-finished.txt"
   comm -23 "$EVIDENCE_DIR/S09-paused.txt" "$EVIDENCE_DIR/S09-finished.txt" | wc -l
   ```

7. Remove both folders:
   `adb -s "$ANDROID_SERIAL" shell rm -r /sdcard/FileXplorerFixtures/test-work/many-src /sdcard/FileXplorerFixtures/test-work/many-dst`.

- **Expect:** The job says **Paused**, also after the restart, and never starts by itself. Both
  counts are equal, above 0 and below 3000, and the first list has that many lines. The
  job's counter can be one higher, because it includes the folder. After Resume it says
  **Completed**, with 3000 files, 3000 lines in the second list and equal hashes. `comm` prints 0, or
  1 if one file was in progress when the job was paused.
- **Evidence:** Screenshots of Jobs when paused, after the restart and at the end, both lists and
  the command output.
- **Result:** pass / fail / unclear

#### S10 List view

1. Open `<fixture-root>/Workspace`, then `Unusual names`. Go back with `..`.
2. Open `<fixture-root>/Pictures`.

- **Expect:** Names, sizes and dates match `ls -la`, including the hidden file, the names with an
  apostrophe and spaces, and the 250-byte name. Sizes are rounded, and folders show none. Rows
  wrap and don't need sideways scrolling.
- **Evidence:** Screenshots, and `ls -la` of both folders.
- **Result:** pass / fail / unclear

#### S11 Grid view

1. In `Pictures`, tap **Switch to grid view**.
2. Hold one tile, then tap two more. Clear the selection.
3. Switch to another tab and back. Force-stop and relaunch.

- **Expect:** 4 columns, with the name, size and date under each tile. The status line's count
  matches the listing. Three tiles are selected. The grid stays on for this tab only, also
  after the relaunch.
- **Evidence:** Screenshots of the grid, the selection and the relaunched tab.
- **Result:** pass / fail / unclear

#### S12 Thumbnails

1. Scroll through `Pictures` in the grid, then in the list.
2. Look at `<fixture-root>/Documents` and `<fixture-root>/Videos` in the grid. If the fixtures were
   built without a video, record that.

- **Expect:** Every JPEG, PNG, WebP and GIF shows its own picture, cropped to fill.
  `Mountain portrait.jpg` is upright. `Trail guide.pdf` shows its first page, text files show their
  first lines and `Drifting waves.webm` shows a frame. The status line reports no failed thumbnails.
- **Evidence:** Screenshots of the whole grid and list.
- **Result:** pass / fail / unclear

#### S13 Edit and save a text file

1. Tap ⋮ beside `test-work/files/edit-me.md` → **Edit as text**. Tap the empty last line, type
   `Test edit check` and tap **Save**.
2. Read it back:

   ```bash
   adb -s "$ANDROID_SERIAL" shell tail -n 2 /sdcard/FileXplorerFixtures/test-work/files/edit-me.md
   adb -s "$ANDROID_SERIAL" shell ls -la /sdcard/FileXplorerFixtures/test-work/files
   ```

- **Expect:** The new line is on disk and the rest of the file is unchanged. No temporary file
  is left in the folder.
- **Evidence:** Screenshot, file content and listing.
- **Result:** pass / fail / unclear

#### S14 Copy

1. Select `files/copy-me.txt` → **Copy** → choose `test-work/move-dst` as described at the start of
   this part. Tap **Copy**.
2. Compare:

   ```bash
   adb -s "$ANDROID_SERIAL" shell sha256sum /sdcard/FileXplorerFixtures/test-work/files/copy-me.txt /sdcard/FileXplorerFixtures/test-work/move-dst/copy-me.txt
   ```

- **Expect:** The job completes. Both files exist and their hashes are equal.
- **Evidence:** Screenshots of the dialog and the job, and the hashes.
- **Result:** pass / fail / unclear

#### S15 Move

1. Record the hash of `files/move-me.txt`. Select it → **Move** → choose
   `test-work/move-dst` in the same way. Tap **Move**.
2. Check both places:

   ```bash
   adb -s "$ANDROID_SERIAL" shell 'ls -l /sdcard/FileXplorerFixtures/test-work/files/move-me.txt; sha256sum /sdcard/FileXplorerFixtures/test-work/move-dst/move-me.txt'
   ```

- **Expect:** The job completes. The source is gone, and the moved file has the recorded hash.
- **Evidence:** Hash before and after, screenshot.
- **Result:** pass / fail / unclear

#### S16 Delete

1. Select `files/delete-me.txt` → **Delete**. Read the question, then tap **Delete
   permanently**.
2. Check:

   ```bash
   adb -s "$ANDROID_SERIAL" shell ls -l /sdcard/FileXplorerFixtures/test-work/files
   ```

- **Expect:** Only `delete-me.txt` is gone, and the listing updates by itself. The other files
  keep their hashes.
- **Evidence:** Screenshots of the question and the result, and the listing.
- **Result:** pass / fail / unclear

#### S17 Create an archive with a password

1. In `test-work`, select the folder `arch` → More in the selection bar → **Create archive…**.
2. Choose ZIP, name it `test-secret.zip`, turn on **Protect with a password (AES-256)** and enter
   `test-pass-1` twice. Hide the keyboard and tap **Create**. Wait for the job to end. Don't tap
   **Refresh**.
3. Pull the archive to the device host with adb, and list it there if a tool such as `7z` is
   available.

- **Expect:** The job completes and the listing shows the new archive by itself. If it needs
  **Refresh**, the item fails. The files inside are marked as encrypted.
- **Evidence:** Screenshots of the dialog and the job, `ls -l`, and the tool's listing if
  there is one.
- **Result:** pass / fail / unclear

#### S18 Open it: wrong and right password

1. Open `test-secret.zip`, then `arch`. Both names show without a password, because a ZIP doesn't
   encrypt file names.
2. Open `Packing list.txt`. When asked for the password, enter `wrong-pass`.
3. Enter `test-pass-1`.

- **Expect:** The app asks for the password. The wrong one is rejected with a clear message and
  shows no content. The right one opens the file, and the text is readable. If the app only says
  that the archive is password protected and never asks, the item fails.
- **Evidence:** Screenshots of both attempts and the open file.
- **Result:** pass / fail / unclear

#### S19 Extract it

1. Go back to `test-work`. Tap ⋮ beside `test-secret.zip` → **Extract…**. Keep **Into a new
   directory**.
2. Enter `wrong-pass`, hide the keyboard and tap **Extract**. Then do the same with `test-pass-1`.
3. Compare with the originals:

   ```bash
   adb -s "$ANDROID_SERIAL" shell 'cd /sdcard/FileXplorerFixtures/test-work && find . -name "Packing list.txt" -o -name "Reading notes.txt" | sort | while read -r f; do sha256sum "$f"; done'
   ```

- **Expect:** The wrong password is rejected with a clear message and nothing is extracted. With
  the right one, the job completes, the new folder shows in the listing without **Refresh**, and both
  extracted files have the same hashes as those in `arch`.
- **Evidence:** Screenshots of both attempts, and the hashes.
- **Result:** pass / fail / unclear

#### S20 Local terminal

1. In a tab at `<fixture-root>/Documents`, open **Terminal**. Allow notifications if asked,
   and note it.
2. Tap the terminal to open the keyboard. Type `echo shell-ok`, then `pwd`, then `id -u`.
3. Run `tools/device/app-processes.sh term-live no-orphans`.

- **Expect:** The shell starts within a few seconds. There is exactly one prompt, showing the
  folder and ending in `%`: no second prompt, and no stray `%` on a line of its own. On a
  narrow screen the path can fill the line, so that the prompt's own `%` wraps to the next line. That
  one is fine. The commands print `shell-ok`, the Documents path and the app's uid.
- **Evidence:** Screenshots of the first prompt and the output, `processes-term-live.txt`.
- **Result:** pass / fail / unclear

#### S21 No runaway process after exit

1. Type `exit`.
2. Run `app-processes.sh term-exit app-only` at once, and
   `app-processes.sh term-exit-30s app-only` 30 seconds later.

- **Expect:** The app reports that the shell exited. Both checks pass: only the app itself is
  left.
- **Evidence:** Screenshot and both process files.
- **Result:** pass / fail / unclear

#### S22 No crashes so far

1. Run `logcat.sh stop local` and `crash-scan.sh local`.

- **Expect:** No crash or ANR. If there is one, name the item that caused it.
- **Evidence:** `logcat-local.log`, `crash-buffer-local.log`, `crash-scan-local.txt`.
- **Result:** pass / fail / unclear

### Search checks

Save the crash buffer straight after each of these two checks, relaunch if needed, and carry on. Run
both even if the first one crashes.

#### S23 Search for text inside files

1. Find the expected answer:

   ```bash
   adb -s "$ANDROID_SERIAL" shell "grep -rl 'eight folders down' /sdcard/FileXplorerFixtures"
   ```

2. Run `tools/device/logcat.sh start search-text`.
3. Open `<fixture-root>` in the app → **Search here**. Leave Name empty and the mode on
   **Contains**. Enter `eight folders down` in **Containing text (optional)**, hide the keyboard
   and tap **Search**.
4. Wait for "Finished" or a crash. This can take 15 seconds. Then at once run
   `logcat.sh stop search-text` and `crash-scan.sh search-text`. Relaunch if it crashed.

- **Expect:** No crash. The search finishes with exactly one match,
  `Workspace/deep/level-1/…/level-8/End of the path.txt`, the same as `grep`.
- **Evidence:** Screenshot of the result, `crash-buffer-search-text.log`,
  `crash-scan-search-text.txt`, `grep` output.
- **Result:** pass / fail / unclear

#### S24 Search names with a glob

1. Find the expected answer:

   ```bash
   adb -s "$ANDROID_SERIAL" shell "find /sdcard/FileXplorerFixtures -name '*.webp'"
   ```

2. Run `tools/device/logcat.sh start search-glob`.
3. Close the last search with ✕. Open `<fixture-root>` → **Search here**. Choose **Glob (*, ?)**,
   enter `*.webp` as the name and leave the text field empty. Hide the keyboard and tap **Search**.
4. Wait for "Finished" or a crash. Then at once run `logcat.sh stop search-glob` and
   `crash-scan.sh search-glob`. Relaunch if it crashed.

- **Expect:** No crash. The search finishes with exactly two matches, `Coral waves.webp` and
  `Desert dunes.webp` in `Pictures`, the same as `find`.
- **Evidence:** Screenshot of the result, `crash-buffer-search-glob.log`,
  `crash-scan-search-glob.txt`, `find` output.
- **Result:** pass / fail / unclear

## Part D: remote

Preconditions: the route is up as described in
[Remote fixture route](procedure.md#remote-fixture-route), and
`tools/device/remote-route-check.sh up` passes. The ports used here are `FX_PORT_SSH`, `FX_PORT_SFTP`,
`FX_PORT_SMB` and `FX_PORT_WEBDAV`, by default 22222, 22223, 24445 and 24443.

If the route isn't up, record S25 to S32 as "not run" and go to part E. That doesn't change
the result of parts A to C.

Start a log with `tools/device/logcat.sh start remote`. Create `test-work/remote` with the empty
folders `sftp`, `smb` and `dav` for the downloads. The SHA-256 of every file on the servers is in
`test-fixtures/protocols/.state/results/baseline-*.sha256` on the coordinating machine. Check uploads
there too, in the server's folder under `.state/data/`, not only in the app.

For evidence, take screenshots of each question, listing and job, and save the hashes from both
sides. Never capture a visible password.

#### S25 SFTP: browse and copy

1. Add a connection `Test SFTP`: SFTP, `127.0.0.1`, port `$FX_PORT_SSH`, user `fixture`, start
   folder `/data`. Connect.
2. Compare the fingerprint with `./fixture.sh endpoints`, then **Trust and connect** and sign
   in.
3. Open `space dir`. Open `hello.txt`. Copy `hello.txt` and `transfers/payload.bin` (16 MiB) to
   `test-work/remote/sftp`. Copy `test-work/files/copy-me.txt` to `/data`.

- **Expect:** The fingerprint matches. The listing shows the fixture files, including the Unicode name.
  The text is readable. All copies complete and the hashes are equal on both sides.
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S26 SMB: browse and copy

1. Add `Test SMB`: SMB, `127.0.0.1`, port `$FX_PORT_SMB`, share `files`, domain `FIXTURE`, user
   `fixture`. Connect.
2. Open `hello.txt`. Copy it and `transfers/payload.bin` to `test-work/remote/smb`, and `copy-me.txt`
   to the share.

- **Expect:** The text is readable. All copies complete with equal hashes. **Terminal** is greyed out and
  gives a reason.
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S27 WebDAV: browse and copy

1. Push the fixture CA to `test-work/ca.crt`.
2. Add `Test WebDAV`: WebDAV, `127.0.0.1`, port `$FX_PORT_WEBDAV`, user `fixture`. Run **Test
   connection** without the certificate first.
3. Load the certificate from the file and connect.
4. Open `hello.txt`. Copy it and `transfers/payload.bin` to `test-work/remote/dav`, and `copy-me.txt`
   to the server.

- **Expect:** Without the CA the connection fails with "The server's certificate is not trusted. …". With
  it, the text is readable and all copies complete with equal hashes.
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S28 SFTP with a key file

1. Push the encrypted client key to `test-work`, as in [Credentials](procedure.md#credentials).
2. Add `Test SFTP key` like `Test SFTP`, but sign in with the key: **Load key from a file**, and enter its
   passphrase. Connect and open `/data`.
3. Delete the key file from the phone.

- **Expect:** The connection opens and lists the same files.
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S29 SSH terminal

1. From the `Test SFTP` tab, open **Terminal**. Type `echo ssh-ok`, `pwd` and `tty`.
2. Type `exit`, then run `app-processes.sh ssh-exit app-only`.

- **Expect:** A remote shell opens in the tab's folder with a real terminal device. After exit the app
  says "Remote shell exited with status 0" and offers **Reconnect**, and no local process is left.
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S30 All server tabs after a restart

1. Leave one tab open on each of `Test SFTP`, `Test SMB` and `Test WebDAV`.
2. Force-stop the app and open it again. Go to each tab in turn, without waiting for the others.

- **Expect:** Each tab connects, or asks for its password and then connects. None shows another error,
  such as "BKS not found".
- **Evidence:** As above.
- **Result:** pass / fail / unclear

#### S31 Remove the test connections

1. Delete `Test SFTP`, `Test SFTP key`, `Test SMB` and `Test WebDAV`, close their tabs, and delete
   `test-work/ca.crt`.
2. Run `logcat.sh stop remote` and `crash-scan.sh remote`.

- **Expect:** The four connections are gone. No crash or ANR.
- **Evidence:** Screenshot of Connections, `crash-scan-remote.txt`.
- **Result:** pass / fail / unclear

#### S32 Route down

1. Take the route down on both machines as in [Take it down](procedure.md#take-it-down).

- **Expect:** `remote-route-check.sh down` passes. The private network no longer offers the four
  ports, and everything else on it is unchanged.
- **Evidence:** The route-check file. With Tailscale, `tailscale serve status` before and after.
- **Result:** pass / fail / unclear

## Part E: end

Always run this part.

#### S33 Remove the test entries

1. Run `tools/device/logcat.sh start finish`.
2. Close the test tabs. Remove the Documents bookmark, `Test preset`, any test draft and the test jobs.
   To remove a job, tap it, then tap **Remove** below its results. The large copy job lists many
   results, so scroll down to reach it.

- **Expect:** Nothing of the run is left in the app. List anything that couldn't be removed.
- **Evidence:** Screenshots of the Tabs drawer, Locations, Connections, Recovery drafts, View and
  Jobs.
- **Result:** pass / fail / unclear

#### S34 No process after a force-stop

1. Force-stop, wait 5 seconds and check:

   ```bash
   adb -s "$ANDROID_SERIAL" shell am force-stop dev.muntedcrocodile.filexplorer
   sleep 5
   tools/device/app-processes.sh end none
   ```

2. Run `logcat.sh stop finish` and `crash-scan.sh finish`.

- **Expect:** No process with the app's uid is left. If one survives, report it and don't
  reboot. No crash or ANR.
- **Evidence:** `processes-end.txt`, `crash-scan-finish.txt`.
- **Result:** pass / fail / unclear

#### S35 Clean up the phone

1. [Check the fixtures](procedure.md#check-the-fixtures) again. Then delete `<fixture-root>` as in
   [End a session](procedure.md#end-a-session).
2. Check that every changed setting has its old value. Release the phone.
3. Copy the evidence back, compare hashes, and delete it from the device host.

- **Expect:** The fixture check passes as in S03, so the app changed, deleted and added no file
  outside `test-work`. `<fixture-root>` is gone. Record what stays installed.
- **Evidence:** `fixtures-end.txt`, `fixtures-end-names.txt`, the final `ls`, and the archive hash
  from both machines.
- **Result:** pass / fail / unclear

## A second run on a signed release

This is a separate run, with its own `EVIDENCE_DIR` and its own results. Start it when the first run
has ended with S35. It needs the release APK, checked as in
[Prepare on the coordinating machine](procedure.md#prepare-on-the-coordinating-machine).

1. Copy the release APK, both fixture files and `tools/device/` to the device host again, because
   the first run deleted its copies. Then take the phone and do S01.
2. Do S03 again. Part C used up its working files, and S35 deleted them all.
3. Make the [data copy](procedure.md#copy-the-apps-data-first) of the smoke build. If it is
   incomplete, stop.
4. With approval, uninstall both smoke packages as in S04. Then install the release:

   ```bash
   adb -s "$ANDROID_SERIAL" install filexplorer-arm64-v8a.apk
   tools/device/identity.sh installed filexplorer-arm64-v8a.apk
   ```

   The installed APK and its signer must be the expected ones.
5. Leave out S02 and part B. The test package has the debug key, so it can't test a release.
6. Do part C.
7. For part D, put the servers' files back with `./fixture.sh scenario reset`, and
   [bring the route up](procedure.md#bring-it-up) again. S32 took it down.
8. Do parts D and E.

The second run passes when S01, S03, step 4 above and every item in parts C and E pass. Record
S02, S04 and part B as "not applicable", and report part D separately.

## Result

| Part | Items | Pass | Fail | Unclear | Not run |
|---|---|---|---|---|---|
| A, preparation | 4 | | | | |
| B, automatic tests | 1 | | | | |
| C, local | 19 | | | | |
| D, remote | 8 | | | | |
| E, end | 3 | | | | |

The smoke test passes when every item in parts A, B, C and E passes. Report part D separately. List
each failure with its ID, what happened and the evidence file.
