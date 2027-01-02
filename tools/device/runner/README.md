# Scripted phone test

One command plays the test steps on a phone, checks the files by SHA-256 at both ends after every
step, takes named pictures and writes one results page. A second command compares the pictures later.

**It was written for the screens of FileXplorer 1.0.0.** Only `update-before` also knows those of 0.2.x (`old_screens.py`). It finds buttons by their exact words, so a later version
with other words or another layout needs changed steps. This page says what each section does. It holds no results.

It needs `bash`, `python3` (3.10 or later, no packages), `adb`, `ssh` and
[agent-device](https://github.com/callstackincubator/agent-device), a separate program that taps, types and reads the screen.
Follow the [device testing rules](../../../AGENTS.md#device-testing) and the [procedure](../../../docs/device-testing/procedure.md) for everything around a run.

## Run it

Take the phone for yourself first, and keep it until the run is over. The runner installs nothing and uninstalls nothing. Switch the screen on, unlock the phone,
and install the app.

```bash
export ANDROID_SERIAL=...          # the phone, from adb devices
export EVIDENCE_DIR=...            # a new private folder outside the repository
export FX_FIXTURE_HOST=...         # the machine with the test servers
export FX_AGENT_DEVICE='...'       # the whole agent-device command line for this phone
python3 tools/device/runner/run.py --test-app --bundle FOLDER --sections connections,transfers,paste,archives,servers
```

**Play many sections in one run.** Starting and ending a run costs more than a minute, and so does every start of the app. The runner
starts the app again at the start of each section, after a failure, and where a step tests a restart. Between two sections it deletes its own
folders on the phone and the servers.

**Use an installation of FileXplorer that holds nothing you want to keep.** With `--test-app` you confirm that. Without it a run stops
before it touches the phone. A run changes the app's own data:

- it clears all finished jobs, and the app's kept thumbnails and copies;
- it deletes the connections whose names start with `auto-`, and adds its own;
- it changes the first two tabs, and adds others;
- it writes `auto-search`, `auto-copy`, `auto-home` and `auto-home.txt` in the terminal's home folder, and removes the first three;
- it changes the app's all-files access, and saves a view preset with the name `auto-view`;
- the section `restore` overwrites the app's files, settings and connections with those of a backup.

**Keep the evidence folder private.** The pictures show the phone's status bar, and so can show the notification icons of other apps.
The captured log covers the whole phone, not only this app. Look at every picture before you share it, and don't share the log.

`--bundle` is the folder with `password`, `key-passphrase`, `client_key`, `client_key_encrypted`,
`ca.crt` and `known_hosts`. Its secrets are read when needed, and never written to the evidence folder
or a command line. The certificate and the private keys are on the phone's shared storage for a moment, while the app imports them. If this folder does not lie in `tools/device/`, name the folder with the helper
scripts with `--helpers FOLDER`, also for `--prove`.
In `test-fixtures/protocols/.state` the first four are in `secrets/`, and the last two in `trust/`.

Environment variables with a default: `FX_PACKAGE`, the ID of the app under test. A test build with an ID of its own can be tested beside
an installed FileXplorer. Every command to the phone names the ID, so it opens and stops only the test build. `FX_ROUTE_MB`, the most MB in a second that go over the route (no limit). The ports `FX_PORT_SSH`, `FX_PORT_SFTP`, `FX_PORT_SMB`, `FX_PORT_WEBDAV`,
`FX_PORT_SFTPGO` and `FX_PORT_RCLONE`, and `FX_STATUS_BAR`, the height of the phone's status bar in dp (24). The names of the
steps, such as `M8` or `C3`, are only labels, and have nothing to do with the numbers in `docs/device-testing/`.

| Option | Use |
|---|---|
| `--list` | Show the sections. |
| `--prove` | Show that the checks work. Needs no phone. With `--sections`, only the checks of those sections. With `fish` installed, it also checks that every line typed in the app's terminal is right in fish and in sh. |
| `--test-app` | Needed for every run on a phone, see above. `--list` and `--prove` don't need it. |
| `--steps LIST` | With `--sections`: play only the parts that have these steps, such as `M9,M8`, and what the section needs first. |
| `--failed FOLDER` | Play again what did not pass in the run with this evidence folder, and nothing else. |
| `--resume FOLDER` | Go on with a run that was cut off, see below. |
| `--short` | Leave out what repeats a check on another server, see "How long a full round takes". Not for a release. |
| `--apk FILE` | Also compare the installed app with this file. |
| `--before FOLDER` | For `update-after`, `restart-after` and `unfinished-after`: the evidence folder of the section before it. |
| `--restored FILE` | For `restore`: what the backup must bring back. See below. |
| `--lan-target FILE` | For `lan`: a private file that starts with the address and the port, such as `192.0.2.7 port 22`. |
| `--clean` | First delete the folders that an earlier run left. |
| `--keep` | Keep the runner's folders after a good run. |

The exit code is 0 for pass, 1 for fail and 2 for unclear. `results.md` is the page to read,
`results.json` has the same for scripts.

## Go on after a cut, and play a failed step again

`results.json` and `results.md` are written after every step. If the runner is killed or the machine goes off, start it again
with a new `EVIDENCE_DIR` and `--resume` with the old folder. It takes over the results of the sections that were done, first
puts back the route and the phone's settings that the old run had changed, deletes what it left, and plays the section in the middle from
its start, then the rest. The evidence of both runs belongs together: the new results name the files of the old folder.
The run before must have had the same APK (`run.json` has its SHA-256; this counts for `--failed` too), and the steps that `--steps` asked for stay the same. "All other files
are as before" counts from the first start: `outside-before.json` has that list, and damage from just before the cut stops the new run.
A run that is stopped by SIGTERM, SIGHUP or Ctrl-C, for example by a time limit, stops the app, looks for lost files, and deletes the runner's own folders (`end-clean`).
It keeps them after a failed step or a lost file, with `--keep`, and for `update-after`. A run that is killed can't do that: then use `--resume` or `--clean`.

A run that was cut off after its last section still has to clean up and compare. Until then its verdict is "unclear". A run that lost a file is not continued.

`--failed FOLDER --clean` plays the failed steps again, each with the part that it belongs to. A step that prepares a whole section,
such as `K-start`, brings the whole section back, and a section that never ran is played too. The steps before and after the sections, such as
`end-files`, belong to every run. If the other files were not as before, they are compared with the first list again.
The new results hold only what was played again, so keep both folders. With another APK, name the steps yourself, with `--sections` and `--steps`.

## What the test servers must hold

`test-fixtures/protocols` has the servers, but **not yet all that the runner needs**. Until somebody adds it, only `--prove` and
the sections `tests` and `datacopy` run without extra work. By hand, before the first run:

- **A view of all servers over SSH.** The runner reads what is on a server without the app. For that the OpenSSH server must
  show the data folder of each server, read-only, as `/check/ssh`, `/check/sftp-only`, `/check/smb`, `/check/webdav`,
  `/check/sftpgo` and `/check/rclone`.
- **A folder `phone-test`** at the top of each server's data, with a short text file `hello-phone.txt`. The runner works in
  `phone-test/auto`, and compares everything else before and after.
- **On the OpenSSH, SMB and WebDAV servers,** in `phone-test`:
  - `arch/` with `small.zip`, `locked.zip` (the same files, password `test1234`), `outer.zip` (which holds both), and
    `links.tar` (two files, a hard link and a symbolic link);
  - `many.zip`, with many small files in folders;
  - `types/`: `sample.txt`, `Trail guide.pdf`, `Soft chime.wav`, `clip.mp4`, `big-noise.png` (over the size limit for
    thumbnails), and `broken.jpg` and `broken.mp4`, which cannot be decoded;
  - `thumbs/`: `Harbour lights.jpg`, `Coral waves.webp`, `Soft confetti.gif`, `Mountain portrait.jpg` and `Leaf badge.png`
    from `test-fixtures/device`.
- **On the OpenSSH server only,** in `phone-test`: `pics200/` with `p001.jpg` to `p200.jpg`, `stall-src/big.bin` (60 MB), and
  `linktest/` with `target.txt` (mode 0644), `link.txt` (a link to it) and a file whose name has the character U+202E.

`fixtures()` and `archives()` in `prove.py` make small copies of all this, and show the exact names.

## How long a full round takes

About ten hours of phone time for a release, without repeats, and eleven over a slow link to the test servers. Split it: `--resume` and `--failed` make that cheap.
"Measured now" is a run of the present steps on a phone. "Measured" is an earlier run, with the older and longer steps. "Counted" was never measured: it is
the number of looks and taps that the section makes in `--prove`, at 0.87 seconds each, and the fixed waits. `transfers` took 0.84 seconds for each on a phone, and
`connections` 0.93, with everything they wait for. Correct the numbers after the next round.

| Section | Minutes | Basis |
|---|---|---|
| `tests` | 5 | Guess |
| `connections` | 14 | Measured now |
| `transfers` | 62 | Measured now: 65, before the steps read all places at once |
| `cut-off` | 61 | Measured now: 51 without `M11-*-paused` and `M11-sftp-dark`, which are counted |
| `paste` | 15 | Measured now: 13, without `K4-replaced` |
| `archives` | 57, or 100 over a slow link | Counted, and measured now with answers after 55 to 145 ms; see below |
| `servers` | 15 | Counted; measured 12 |
| `dialogs` | 11 | Measured now |
| `find` | 22 | Measured 25 |
| `thumbnails` | 21 | Counted; most of it is the scrolling through 10,000 files |
| `idle`, `idle-dark` | 21, 4 | Counted; `idle` has 5 minutes of fixed waits |
| `dav-folders` | 23 | Measured 25 |
| `answers` | 14 | Counted |
| `pages` | 16 | Counted; measured 13, without `D2-1-3`, `D2-2-0`, `Q1-notice` and most of `Q7` |
| `folders` | 19 | Counted |
| `trouble` | 24 | Counted, with 9 minutes of fixed waits and 300 MB copies |
| `terminal` | 7 | Counted |
| `linux` | 15 | Counted; without the download of one small program. `unzip` alone took 137 s on a phone |
| `zip-repeats` | 16 | Counted |
| `grid`, `grid-servers` | 29, 27 | Counted |
| `look` | 4 | Counted |
| **All of these in one run** | **about 490, or 535 over a slow link** | Only `archives` is known for both links |
| `smoke` | 51 | Counted; measured 55 |
| `release` | 55 | Counted |
| `update-before`, `update-after` | 15, 27 | Counted; without the time to install |
| `restart-before`, `restart-last`, `restart-after` | 14, 3, 40 | Partly measured; without the restart |
| `unfinished-before`, `unfinished-after` | 7, 7 | Counted; without the time to install, and without a restart |
| `large` | 35 | Counted; it depends on the speed of the phone's storage |
| `datacopy`, `restore`, `lan` | 10 each | Guess; only when they are needed |

`archives` depends on the link more than the others. In the run of 100 minutes, with `FX_ROUTE_MB=3`, the steps on the phone alone took 25, as in a run before. The other 75 went to the servers:
about 23 to download the archive of 200 MB five times (3 to 9 minutes each), and 19 to extract 124 small files there (7 to 12 seconds for each). The runner itself waited for
nothing else, apart from two minutes in which the servers did not answer. So give a run a time limit of 150 minutes for `archives`, 90 for `cut-off` and 30 for
`dialogs`. For another section take twice its minutes.

`--short` saves about 24 minutes: 5 in `transfers`, 7 in `archives`, 6 in `smoke` and 6 in `release`. The results name what it leaves out. On SMB and WebDAV these
are copying a folder back (`M2`), the questions about files on the phone (`M4`), and deleting on the phone (a part of `M10`). `A2` reads a small archive there,
not the one of 200 MB. No ZIP is created on SMB (`B1-smb-create`), and `smoke` plays two of the five WebDAV rounds.

Sections that no phone has played yet are best played on an emulator first. Things only a real phone can show are the gestures, the
keyboard, the screen in the dark, the memory and what the pictures look like.

## Files that change before Paste, and interrupted copies

Copy and Cut only note the items, and Paste starts the job in another tab. The section `paste` changes the noted files over adb between the two:
it edits one, deletes one, and puts another file with the same size and time in the place of a third. The app has to name each of them.
It also closes the app after Cut, changes an option for one paste, and pastes into a document folder and out of it. In `K4-replaced`
a document is replaced while its move is paused. The new one must stay.

In `folders`, `C7-resume` takes the all-files access away while a move is paused. What Android hides then fails, and must stay on the phone.

The jobs that are paused or force-stopped copy 30 MB to or from a server. If the network is so fast that such a job is over before it
can be stopped, the step says "not tested". Then set `FX_ROUTE_MB=3`. This is needed when the servers run on the machine that has the phone. The archives on the phone itself keep 300 MB, because 30 MB are
unpacked too fast there. Pausing and force-stopping is played with SFTP only.

## An uninstall, and an update

These sections run on their own, because somebody has to install a build before or after them.
The runner never does.

1. `--sections datacopy` lets the app copy its own private data, takes the copy off the phone and
   compares it with a list of all files. The copy is in a folder beside the evidence, with `-appdata`
   at the end of its name. It is private, so keep it out of the evidence. The results say either
   "The data copy is complete" or "Do NOT uninstall". Before you uninstall, store the copy on another machine.
   Saved passwords and private keys of connections don't survive an uninstall, even with the copy.
   At the end the copy on the phone's shared storage is removed, also after a failure.
2. Install the older release, then run `--sections update-before`. It gives the app tabs, a bookmark, a preset,
   connections, a document folder, an unsaved change and a paused copy, and leaves them there. It sees by the
   bottom bar whether that release still has the screens of 0.2.x.
3. Install the newer release over it with `adb install -r`. Then run `--sections update-after --before FOLDER`.
   FOLDER is the one in which the section `update-before` was played, also when `--resume` finished that run in another folder.
4. `--sections release --apk FILE` checks the release build itself.

## Smoke test of a release build

`--sections smoke --apk FILE` takes about 46 minutes, right after a fresh installation of the signed release. It needs the
route to the test servers, and not the app's test package. It compares the installed APK with FILE (without `--apk` that step
is "unclear"), and gives the app its access to all files. On the phone, SFTP, SMB and WebDAV it moves, copies with Replace,
copies back and deletes small files, compared by SHA-256 at both ends. It moves a file with Replace on the phone and from SFTP,
and notes the hashes before and after. Then come a ZIP, the editor, the terminal, the grid, and from `idle` and `dav-folders` a new
folder and a new name after pauses, and the five rounds. After a failure it goes on with the next part, unless a file was lost.

## Changes on WebDAV after a pause

`--sections idle` can run on its own. Apache closes a connection after 5 idle seconds, so each kind of change is made
about 6 and about 9 seconds after the app's last request. The results give the pause as "at least … to at most …",
because the app does not log its requests: the last one lies between a tap and the look that showed its result.
A try counts only when the whole range lies between 5.5 and 9.8 seconds. After two tries that don't, the step is
"unclear". A change that fails is a failure in any case.

`--sections idle-dark` is one more step of this kind, and can run without the others in a few minutes. It types the name of
a new folder, switches the screen off for 60 seconds and on again, and taps Create once. The folder must then be on the
server. The step is "unclear: not tested" when the screen was off for less than 50 seconds by the phone's own clock, or
the dialog or its text is gone. The notes say how long the phone really slept, because USB power can keep it awake.

## Folders inside folders on WebDAV

`--sections dav-folders` can run on its own. Five times it copies a tree, five folders deep, to WebDAV with the app, and
deletes it with the app in one go. For about a second after a change Apache gives a folder a weak version tag, and an app
that takes this for somebody else's change leaves empty folders behind. Each round has a result of its own (`DF-delete-1` to
`-5`). A round that fails names every item the app did not delete, in the app's own words. Then the app deletes the rest, in up to
8 more tries, and the next round follows. The results count the rounds: "5 of 5". A second tree beside it must stay as
it is. If a file of that one is lost, the whole run stops.

## A job that a force-stop cut off

The app goes on by itself with a job that was running, and only a paused one waits. It never writes over a part
that it cannot know to be its own. So a big file that was being written has two right ends, and `M9`, `M9-paused` and `A4`
accept only these: the file is whole at its new place, and a moved one is gone from the old. Or the job ends "Completed with
problems", the source is whole, and the job names the exact `.fx-stage-…` file in the target folder. Then the step does the
same again, which must work, and deletes the named part. `M8` and `M9-paused` say "not tested" when the pause did not come inside the big file.

## A Replace on a server that is cut off

The section `cut-off` has only `M11`. It replaces a file of 6 MB on SFTP, SMB and WebDAV, and cuts the job off in each of its four phases, once by a lost connection (`M11-sftp-lost`)
and once by a force-stop (`M11-sftp-stop`): while the new file is written, after that and before the older one moves, while the older one is moved
aside, and with the new one in place and the older one still there. A command on the SFTP server, which sees the files of all servers, waits for the
phase, and `remote-route-stall.sh start --when-told` then stops all traffic at once. After that the route is taken down until the
job says that it waits for the server, or the app is stopped and opened again. `M11-sftp-paused` leaves the route down until the job has paused by itself,
which takes more than two minutes, brings it back and taps **Resume**. It does so only while the older file is aside.

The files on the server decide, compared by SHA-256, and not what the app shows. The original or the new file must be complete under its own
name, `big.bin`, and `big.bin` must never be incomplete. After a force-stop the app is opened again and goes on by itself first. The name may be
missing only until the server can be reached again. A step of its own, such as `M11-sftp-lost-text`, checks the app's words about the hidden files that are left: which is the old and which the new
file, that they are hidden, how to see them, and what to rename when `big.bin` is missing. Which file is which is decided by the checksums on the
server, not by the hidden names. When it fails, it names what the result does not say, or says wrongly.
After a force-stop it checks only an unfinished new file and an old file that is still hidden. When the app put the old file back, the result names the
new file that is left, but the step doesn't ask whether it says that this file is hidden. Every `.fx-stage-…` and `.fx-backup-…` file that is left must
be named in the result, and the file on the phone must be as before. A job that says "Completed" must have left the new file and nothing else.

The notes tell which phase was hit, what the job said, and what the server had. The third phase can last only milliseconds. A phase that was missed is tried a
second time, and if it is missed again the step says "not tested" and names it; the others count all the same. At its end
the step deletes its folder on the server, together with the files that the jobs named. Each step is a part of its own, so a cut
costs only the one that runs.

`M11-sftp-dark` switches the screen off while the job waits for the server, brings the route back after 20 seconds in the dark, and
switches the screen on a minute later. The original must be back before that, without a tap: the runner looks at the server while the screen is still off.

## A restart of the phone

At the first start after a file was made, Android's media scan gives the file a new change time once, half a minute or more after the start. At some restarts
the number of the storage changes too. Nobody changed the files, so a job that was planned before the restart must still come to its end.

1. `--sections restart-before` writes 100 new files for each of four jobs: a copy on the phone, a copy on the phone that replaces older files, a move to SFTP and
   a copy to SFTP. It pauses each one after some files. It takes the change times and the number of the storage that the jobs noted from the app's own record,
   through the app's terminal. Then it copies a file of 6 GiB over an older one, and pauses that job while the older file has only its hidden backup name:
   the app reads the new file back then. This needs 32 GiB of free space; with less, only these steps are "not tested".
2. `--sections restart-last --before FOLDER` starts the same copy with a file of 8 GiB. When the older file is aside, it prints `RESTART THE PHONE NOW` and ends without
   touching the phone again. Restart the phone at that moment, with a program that waits for these words. The runner refuses to restart a phone.
   Then copy `running.json` from its evidence into the folder of step 1. Look whether `big/cut-running-1` in the work folder still has a `.fx-backup-` file. If not, the
   restart was too late: play step 2 again. Without step 2, `T-cut-running` is "not tested".
3. Unlock the phone if it has a lock, and don't open the app. The program that drives the phone may need a new session.
4. `--sections restart-after --before FOLDER`, as soon as the phone answers, with the folder of step 1. It first lists the large files as the restart left them. Then it resumes
   the copy to SFTP, so that the change times differ while the job runs. When the media scan does not come then, the runner gives the last 20 files, which still wait,
   another change time with `touch`. Their contents and dates stay. The other jobs go on after the scan: the step `T-times` waits for it, for 3 minutes at most.

All 100 files of each job must arrive, and no job may refuse a file or pause again. The copy that replaces files is different:

- It asks again, because an answer for all files does not outlive the app. The step `T-question` compares the question with the files, and puts it off with Decide later. The plain copy
  must come to its end meanwhile. One answer for all then has to be enough.
- It may leave files whose older version has another change time now, when the job says to start them again. Both versions must still be there, and the runner then does what the job says.
- It may leave the one file that the pause cut off while the older version was aside. The job must name the hidden file that is the older version.

After a large copy that was cut off, the older file, the new one and the source must all be complete, and the job must name the places. `cut-paused.txt`, `cut-running.txt` and
`restart-not-replaced.txt` have every file and the job's words. An older file that is nowhere is a lost file.

When no file that waits has another time, the step `T-times` or `T-at-once` is "not tested", and the good end of the jobs proves nothing about this. Then do all
again. `restart-times.txt` names every file that differs.

## Jobs that an older version left unfinished

`--sections unfinished-before` runs on the older version. It leaves a paused copy of 300 files to SFTP, and a Replace on SFTP that a force-stop cut off while
the older file was aside. The app stays closed. Install the newer version over it with `adb install -r`; the version code may be the same. Then
`--sections unfinished-after --before FOLDER` opens the app for the first time. The Replace must end by itself with the original or the new file
under its name. Only when it stands at "The server can't be reached. Choose Resume when it can be reached again.", the runner taps Resume, once; `J-replaced` says which way it went. The paused copy must wait, and then finish.

The phone can also be restarted after the installation. The runner sees it, waits until files that the copy did not take yet have another change time, and only then
opens the app (`J-times`). When the APK is still the one from before, `J-same` is "not tested".

## Large archives

`--sections large` needs 13 GiB of free space. It asks the phone again before each large extraction. With less, it extracts nothing large, and `H-large-cancel` and `H-large` are "not tested". It opens and extracts a ZIP and a TAR
with 10,000 files each. Then come a ZIP and a TAR with 9 GiB of contents: the limit has to be raised, and Cancel must work within 5 seconds in the middle of an extraction,
in the question Extract while the app reads the archive, and with Back while it opens. After Cancel the app must not use the processor any more.
The archives themselves take about 50 MB, because their contents repeat.

At its start the section opens Android's settings, the camera and the browser, so that the memory is shared as in daily use. It taps nothing there, and takes no picture.
Every second it reads the memory of the app; `memory-*.csv` has all readings, and the results give the peak.

## The other screens and the grid

Without `--sections`, all sections run that need no installation. `--list` shows them. Some need a word:

- `cut-off` takes the route to the servers down for a moment, and brings it back (see above).
- `trouble` lets the route to the servers stand still for a moment, with `remote-route-stall.sh`, and always lets it go on.
  It also switches the screen off for two minutes.
- `terminal` judges by what commands write, because the text of a terminal is drawn. What it looks like is for a person.
- `linux` needs a phone with internet: `L4-apk` installs the program `pv` (about 95 kB) from Alpine Linux in the app's Linux system. Without internet that
  step is "unclear". The section takes the last command from the history with the Up key, puts a text on the phone's clipboard, and taps "End local shells"
  in the notification. `L4-unzip` puts a ZIP with 5,000 small files on the phone, which the app can't open, and extracts it with `unzip` in Linux. The section also removes the Linux system in Settings, with everything that was installed in it.
- `zip-repeats` extracts one small ZIP 20 times. A round of 20 seconds or more fails the step, also when every file is right.
- `grid-servers` signs in with a wrong password on purpose. The app must do so exactly once for each server. The results give
  the times in UTC, and somebody has to count the failed sign-ins in the servers' logs.
- `look` opens Android's pages for "Open with" and "Share", and the list of all apps. It touches nothing there. Of the list of
  all apps only the part with this app's icon is kept.

**The gestures and the keyboard labels were tuned on one phone with one keyboard app.** Another phone or keyboard may need other values.
Everything that depends on how fingers move is in `gestures.py`. The words by which the runner recognises the keyboard are at the top
of `screen.py`. Correct them there.

## A restore, and the local network

These two also run on their own. They take no picture and keep no screen, because what they show may be private.
Write their results nowhere public.

- `--sections restore --restored FILE` needs a freshly installed app that nobody has opened yet, and the backup in
  the phone's Download folder. It opens the app, types the restore line in the app's terminal, uses Force stop in
  Android's settings, and compares what is back. Then it lets the paused job go on for a minute, and opens the app
  again. It resumes only a copy whose source and destination both lie inside `FileXplorerFixtures` on the phone, and only
  when that is the one unfinished job. It reads this from the app's own record, through the app's terminal. Otherwise it stops
  before it taps Resume, and the step is "unclear". It never writes to the backup or deletes it. The file is JSON with these entries: `tabs`, `draft characters`,
  `finished jobs` and `edit limit` (numbers), `bookmarks`, `presets`, `connections` and `host keys` (lists of names;
  the last are the connections that know their server's key), `view` (labels in the group View of Settings, with true or false),
  `time format`, `paused` (`{"done": 400, "total": 3001}`), `home folder` (the plain name of one folder in the terminal's home) and
  `home`: for each path in it `[mode, "file", time, SHA-256]`, `[mode, "link", null, target]` or
  `[mode, "folder", null, null]`.
- `--sections lan --lan-target FILE` makes one SFTP connection from the app to that server, with a user and a password
  that it makes up. Any answer is enough. It deletes the connection straight after, and takes the address out of
  the log. The agent-device program may keep its own log, which the runner cannot clean.

## What it touches

- On the phone: only `FileXplorerFixtures/test-work/auto`. In the app: its first tabs, and the connections
  whose names start with `auto-`. It clears finished jobs, and the app's kept thumbnails and copies with the app's own "Clear cache".
  The update sections also add what is named above, and `auto-home.txt` in the terminal's home.
- On each server: the folder `phone-test/auto`, and for a moment
  `phone-test/auto-terminal.txt`. The steps under test make and delete it with the app. To prepare
  and to clean up, the runner uses its own sign-in: SSH, SFTP, WebDAV through `curl`, and SMB through `smbclient`. Without `smbclient` on this
  machine the app deletes the folder on SMB, which takes longer. It never deletes anything outside `phone-test/auto`. All other files are listed before and after, and must be the same.
- Font size and rotation for `dialogs`, `pages` and `terminal`, the display size (`wm density`) for `grid`, and the app's
  all-files access for `folders`. The old values go back after each check, also after a failed one. They are also in
  `settings-before.txt`, for the case that the runner is killed. No other setting can be changed.
- For a moment, folders in the terminal's home: `auto-search` for the section `find`, `auto-copy` and `auto-home` for `folders`, and the file `auto-linux.txt` for `linux`.
  The commands that the runner types stay in the terminal's history.
- A private key or the certificate is on shared storage only while the app imports it.

After a failure the next part starts the app again. What the failure left then asks or goes on: the runner cancels its own unfinished jobs,
says "Don't connect" about a server whose key nobody accepted in this run, and discards old unsaved changes to its own files.
The results list all of that under "Done to go on after a failure". Look there first when that line is in the results of a run
without a failed step. A job of somebody else is never touched.

After a failed step the rest of that part is skipped, and the next part starts. If a file is lost or
changed that should not be, the run stops and deletes nothing. Look at the files before you use `--clean`.

When the test servers don't answer for five minutes, the run stops too, because no later step could compare a file. The step that ran then
is "unclear" and gives the reason, and "Not compared" in the results tells what nobody looked at. The other files on the phone are still
compared (`end-phone-files`). Nothing is deleted. When the servers come back sooner, the files are compared and the run goes on.

## Pictures

```bash
python3 tools/device/runner/pictures.py --accepted FOLDER --new EVIDENCE_DIR/pictures --out FOLDER
```

This needs ImageMagick, and runs away from the phone. It sends nothing anywhere. The clock, dates and times are left out of the
comparison. Pictures never decide whether files are right.

`pictures.md` is the one list to look at after a round. It has the pictures that only eyes can judge, with what to look for,
every picture that is new, changed or gone, and the exact words of every error text. It also names the pictures that must
never be published. Look at the others too before you publish one. What no run covers is under "Not tested" in `results.md`.

## Add a step

Put it in a `steps_*.py` file, inside `with run.step(...)`. Find things by their exact label, wait for
the next screen instead of sleeping, tell `run.world` what the files must be, and call `check`. Then
add a fault to `faults.py` for which the step must fail, and let the stand-in app make that mistake.
The stand-in is in `stand_in/`, with one file for each part of the app. The comment above the faults tells how
to describe a wrong text, a dead button or a wrong file there, without a change to the stand-in.
