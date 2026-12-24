# 17. Distribute Sora Editor with corresponding source

Date: 2026-12-21

## Context

FileXplorer uses a modified [Sora Editor 0.23.6](https://github.com/Rosemoe/sora-editor/tree/b1777d0d465b42515739ffe529b4ec1634ac2175)
under [LGPL-2.1 or later](../../app/src/main/assets/notices/sora-editor-LGPL-2.1.txt).
On 2026-12-25 we replaced one class, `io.github.rosemoe.sora.util.Numbers`,
with our own. The original contains code copied from OpenJDK, which is licensed
under GPL-2.0 only with the Classpath exception. Replacing it avoids the question
of whether that code may ship in an AGPL app. The rest of Sora is unchanged.

Gradle resolves the original AAR at build time, removes that class, adds ours
and compiles the editor into the APK's DEX files. Replacing Sora requires
rebuilding the app.

## Decision

The owner plans to publish FileXplorer under [AGPLv3](../../LICENSE) and
make the full corresponding source public to meet the source and rebuild
requirements of [LGPL-2.1 section 6](https://opensource.org/license/lgpl-2-1).
Sora stays under LGPL-2.1 or later, and so does our replacement class.

Until the corresponding source is public, the project distributes APKs only
to private repository collaborators. They already have access to the full
FileXplorer source, build scripts and instructions. Only the owner decides
whether and when to make the repository public.

## Consequences

- [Manual downloads and Obtainium updates](../../README.md#install) remain
  collaborator-only. Obtainium uses a private GitHub token. Do not distribute
  project APKs beyond collaborators before the source is public.
- The owner has also held new releases until the repository is public. CI
  publishes only when the owner sets the `PUBLISH_RELEASES` repository
  variable, so no new releases appear in the meantime. See the
  [release hold](../development.md#release-hold).
- For each APK, recipients must be able to obtain the exact source and rebuild
  with a modified editor. The source is in two places: the Sora revision
  linked above, and the FileXplorer commit identified in the release notes.
  That commit holds our replacement class and the build step that removes the
  original.
- To rebuild with our class changed:

  **TODO before merging: 3 to 5 lines on changing the replacement class and on the
  build step that removes the original.**

- To rebuild with the rest of the editor changed, publish the modified
  editor to a local Maven repository under the same group and artifact with
  a distinct version. Add that repository to the local checkout's
  [dependency repositories](../../settings.gradle.kts), select the new
  version in the [version catalog](../../gradle/libs.versions.toml), and
  update the [verification metadata](../development.md#gradle-dependency-verification)
  and [About notice](../../app/src/main/assets/notices/index.json) for the
  modified build. Follow the [debug build instructions](../development.md#commands)
  to rebuild with a local signing key. The project release key stays private.
- **About → Open-source licences → Sora Editor** credits Rosemoe, states
  our change and its date, and gives both source addresses before the licence
  text. See the
  [bundled notice](../../app/src/main/assets/notices/sora-editor-NOTICE.txt).
