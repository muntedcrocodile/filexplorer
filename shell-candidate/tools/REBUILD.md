# Candidate reproduction and obligations

This opt-in Java-only Android application is a review fixture, not a replacement
for the production Android system shell or production terminal bridge.

1. Use Linux x86_64, Python3, GNU make/GCC, host tic/infocmp, JDK17, the project's
   pinned Gradle/AGP, SDK37.0/build-tools36.0.0 and NDK29.0.14206865.
2. Set JAVA_HOME, ANDROID_HOME and GRADLE_USER_HOME explicitly. No signing secrets
   or host tools are embedded in source. Gradle creates a normal debug test key.
3. Run `./gradlew -PshellCandidate=true :shell-candidate:assembleDebug :shell-candidate:assembleDebugAndroidTest`.
   prepareShellCandidate fetches two pinned archives, verifies hashes, applies
   native1/2/4/5/6 and rebuilds static ncurses/zsh. First build needs network or
   verified archives seeded in build/candidate/downloads. Cache reuse verifies
   binary and every asset hash; delete build/candidate/complete.json for a rebuild.
4. `python3 shell-candidate/tools/host_boundary.py` rebuilds the authored-only
   ncurses/native6 selection for Linux and exercises the same JNI source with
   the host PATH variation. It never runs the ARM64 executable.
5. EmulatorDataTest.java is compiled/run on the host against the existing
   emulator sources with android-37.0/android.jar for API symbols. No emulator
   implementation is copied into this candidate APK.
6. `python3 shell-candidate/tools/verify_apk.py` checks the actual APK, packaged
   source/notice assets, executable ELF and ZIP evidence. Instrumentation is
   compiled by D8, NOT executed without separate runtime authorization.

The APK contains the full selected shell/tinfo generated C sources and per-file
headers/notices in selected-source.tar; no historical65 data entries are included.
The original source archives are fetched from their original public locations,
not silently bundled with uncleared data. The selected-source bundle is review
source, not a complete offline SDK/toolchain distribution. Recipes/configuration
plus the verified upstream archives reproduce the selection. Absolute build
paths, toolchain/host tic versions, debug build/signing metadata and timestamps
can change binary/source-tar/APK fingerprints; a bit-identical build is not claimed.

The actual compiler startup objects come from the pinned NDK. Their hashes and
link map, full NDK/sysroot/LLVM notices and toolchain source manifest are bundled.
BSD CRT code requires retained notices, not a written source offer; LLVM compiler
runtime uses Apache2 WITH LLVM-exception and its per-file notices. Android system
libc/libm/libdl are runtime references, not copied device libraries. No optional
GPL shell functions or Kotlin runtime are selected. If another GPL component is
later selected, supply its exact corresponding source and other obligations;
this recipe is not a general distribution waiver. Host tools are not APK runtime.

65-entry exclusion is a DATA SELECTION resolution for evaluation, never a claim
that the original mixed-authorship database is cleared. Candidate authored entry
and full Apache2 text are explicit assets. All later source/packaging or runtime
component changes require renewing this precise selection/notice review.

Actor spotcheck fixes: the candidate actor owns a 16-entry ledger, bounds body
characters/UTF8 bytes before frame allocation or mutation, refuses capacity
without evicting pending/UNKNOWN, and preserves final entries through ACK until
explicit retireOutcome transfers an immutable reported-outcome snapshot to the
caller. A high-water tombstone prevents replay of retired IDs. These are bounded
reported-stage facts, NOT complete kind/from/to/mapping applicability validation.
ActorBoundsTest tests cap/rejections/duplicates/ACK/retirement/UNKNOWN retention.

JNI paths use strict standardUTF8 byte arrays, validated/copied into owned bounded
parent buffers before fork; NUL, CESU8/overlong/surrogate encodings and unpaired
Java surrogates refuse. Actual host tests exec and chdir paths containing BMP,
nonBMP emoji and newline. No GetStringUTFChars/modifiedUTF8 path conversion remains.
The supplied nativeLibraryDir File is a TRUSTED FIXTURE SEAM. Only later Android
instrumentation checks the actual PackageManager installed path/permissions;
this constructor is not production executable provenance authentication.
Fixture teardown remains separate from native6 full refs/UNKNOWN/session-member
lifecycle: it is only for bounded owned commands, not escaped/background work.

Typed bridge follow-on (separate from the immutable d01f723 evidence):
`python3 shell-candidate/tools/typed_bridge.py --shell-dir /verified/host-shell-dir --out /new/typed-host-output`
rebuilds the current JNI/Java sources with GCC warnings as errors, then runs the
original boundary/UTF8/bounds checks and TypedBridgeTest against real Linux PTYs.
It records exact input/shell/JNI/result hashes. Use a preserved verified host
shell built with the same authored-only terminfo selection, never the ARM64 ELF.
The new TypedSession sits over the original reported-stage fixture: it is the
exclusive writer and validates full applicable ownership receipts. The fixture
raw API remains for old tests; production must not expose that bypass. Registry
tokens pin original PTYs and maintain per-PTY FIFO despite native label changes.
Knowledge is in memory; no durable journal/recovery or general close is implied.
