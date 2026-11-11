# Retain the legacy plain-header diagnostic exercised by compiled instrumentation.
# Production strict limits use direct source hooks and do not depend on reflection.
-keepclassmembers class org.apache.commons.compress.archivers.sevenz.SevenZFile { *** archive; }
-keep class org.apache.commons.compress.archivers.sevenz.Archive { <fields>; }
-keep class org.apache.commons.compress.archivers.sevenz.Folder { <fields>; }
-keep class org.apache.commons.compress.archivers.sevenz.Coder { <fields>; }

-keep class org.apache.commons.compress.archivers.sevenz.BindPair { <fields>; }
