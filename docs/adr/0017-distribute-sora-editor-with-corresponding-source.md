# 17. Distribute Sora Editor with corresponding source

Date: 2026-12-21

## Context

FileXplorer uses unmodified [Sora Editor 0.23.6](https://github.com/Rosemoe/sora-editor/tree/b1777d0d465b42515739ffe529b4ec1634ac2175)
under [LGPL-2.1](../../app/src/main/assets/notices/sora-editor-LGPL-2.1.txt).
Gradle resolves an AAR at build time and compiles the editor into the APK's
DEX files. Replacing Sora requires rebuilding the app.

## Decision

The owner plans to publish FileXplorer under [AGPLv3](../../LICENSE) and
make the full corresponding source public to meet the source and rebuild
requirements of [LGPL-2.1 section 6](https://opensource.org/license/lgpl-2-1).
Sora retains its LGPL-2.1 licence.

Until the corresponding source is public, the project distributes APKs only
to private repository collaborators. They already have access to the full
FileXplorer source, build scripts and instructions. Only the owner decides
whether and when to make the repository public.

## Consequences

- [Manual downloads and Obtainium updates](../development.md#before-the-repository-is-public) remain
  collaborator-only. Obtainium uses a private GitHub token. Do not distribute
  project APKs beyond collaborators before the source is public.
- The owner has also held new releases until the repository is public. CI
  publishes only when the owner sets the `PUBLISH_RELEASES` repository
  variable, so no new releases appear in the meantime. See the
  [release hold](../development.md#release-hold).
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
