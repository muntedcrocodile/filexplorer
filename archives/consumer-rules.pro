# Version-pinned, fail-closed inspection of plain-header 7z coder work before decoding.
-keepclassmembers class org.apache.commons.compress.archivers.sevenz.SevenZFile { *** archive; }
-keep class org.apache.commons.compress.archivers.sevenz.Archive { <fields>; }
-keep class org.apache.commons.compress.archivers.sevenz.Folder { <fields>; }
-keep class org.apache.commons.compress.archivers.sevenz.Coder { <fields>; }

-keep class org.apache.commons.compress.archivers.sevenz.BindPair { <fields>; }
