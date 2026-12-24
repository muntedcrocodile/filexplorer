# 17. Distribute Sora Editor with corresponding source

Date: 2026-12-21

Amended 2026-12-25: the rule for the time before publication was replaced.

## Context

FileXplorer uses unmodified [Sora Editor 0.23.6](https://github.com/Rosemoe/sora-editor/tree/b1777d0d465b42515739ffe529b4ec1634ac2175)
under [LGPL-2.1](../../app/src/main/assets/notices/sora-editor-LGPL-2.1.txt).
Gradle resolves an AAR at build time and compiles the editor into the APK's
DEX files. Replacing Sora requires rebuilding the app.

## Decision

FileXplorer is published under [AGPLv3](../../LICENSE) with its full
corresponding source, to meet the source and rebuild requirements of
[LGPL-2.1 section 6](https://opensource.org/license/lgpl-2-1). Sora retains its LGPL-2.1 licence.

Do not distribute a project APK unless the full FileXplorer source, build
scripts and instructions for it are public.

## Consequences

- For each APK, recipients must be able to obtain the exact source and rebuild
  with a modified editor. Start with the FileXplorer commit identified in the
  release notes and the Sora revision linked above. Publish the modified
  editor to a local Maven repository under the same group and artifact with
  a distinct version. Add that repository to the local checkout's
  [dependency repositories](../../settings.gradle.kts), select the new
  version in the [version catalog](../../gradle/libs.versions.toml), and
  update the [verification metadata](../development.md#gradle-dependency-verification)
  and [About notice](../../app/src/main/assets/notices/index.json) for the
  modified build. Follow the [debug build instructions](../development.md#commands)
  to rebuild with a local signing key. The project release key stays private.
- **About → Open-source licences → Sora Editor** credits Rosemoe and gives
  the pinned source URL before the licence text. See the
  [bundled notice](../../app/src/main/assets/notices/sora-editor-NOTICE.txt)
  added earlier.
