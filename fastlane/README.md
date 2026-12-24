# Store metadata

F-Droid and compatible repositories read the app's name, description, icon,
screenshots and changelogs from `metadata/android/<locale>/`. `en-US` is the
fallback language, so it must be complete. The layout is documented in
[All About Descriptions, Graphics, and Screenshots](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/).

| File | Limit |
|---|---|
| `title.txt` | 50 characters |
| `short_description.txt` | 80 characters, no full stop at the end |
| `full_description.txt` | 4000 characters |
| `changelogs/<versionCode>.txt` | 500 characters |
| `images/icon.png` | 512 × 512 PNG |
| `images/phoneScreenshots/*.png` | shown in file-name order |

Check the text limits from the repository root:

```bash
cd fastlane/metadata/android/en-US
for f in title.txt short_description.txt full_description.txt changelogs/*.txt; do
  [ -f "$f" ] && printf '%5d %s\n' "$(LC_ALL=C.UTF-8 wc -m < "$f")" "$f"
done
```

`wc -m` counts the final newline, so subtract one.

## Description

F-Droid accepts simple tags: `b`, `i`, `em`, `strong`, `ul`, `ol`, `li`, `br` and a few
more. It turns every line break into `<br>`, so keep each list on one line. Describe
only what the released version does.

## Changelogs

Name each file after the exact version code of the release, with no padding or prefix:
version code `200000` is `changelogs/200000.txt`. F-Droid ignores a file whose name is
not the version code of a published APK. Commit the file before tagging, because F-Droid
reads it from the tagged commit.

## Icon

`images/icon.png` is the launcher icon: `app/src/main/res/drawable/ic_launcher_foreground.xml`
on the `wrap_accent` background, cropped to the 72 dp square a launcher shows. It has no
rounded corners because stores add their own mask. Render it again if either file changes.

## Screenshots

See [phoneScreenshots](metadata/android/en-US/images/phoneScreenshots/README.md).
