# SPDX-License-Identifier: AGPL-3.0-or-later
# Keep stack traces readable in bug reports.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,*Annotation*
-renamesourcefileattribute SourceFile

# JNI entry points.
-keep class dev.muntedcrocodile.filexplorer.terminal.Pty { *; }

# Job kinds and filesystem backends are looked up by name/registration; keep them intact.
-keep class dev.muntedcrocodile.filexplorer.** implements dev.muntedcrocodile.filexplorer.jobs.JobKind { *; }

# Crypto providers and protocol libraries use reflection and service loading.
-keep class org.bouncycastle.** { *; }
-keep class net.schmizz.** { *; }
-keep class com.hierynomus.** { *; }
-keep class net.engio.mbassy.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keep class net.lingala.zip4j.** { *; }
-keep class org.tukaani.xz.** { *; }
-keep class com.google.re2j.** { *; }

# Optional dependencies of the libraries above that Android does not provide.
-dontwarn javax.naming.**
-dontwarn javax.security.auth.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.**
-dontwarn org.brotli.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.objectweb.asm.**
-dontwarn org.osgi.**
-dontwarn javax.el.**
-dontwarn java.awt.**
-dontwarn sun.security.**
-dontwarn org.bouncycastle.jsse.**
# The build removes these two (docs/development.md). Only BcDefaultDigestProvider in bcpkix creates them, and
# nothing in the app uses it. Keep the exact names, so that R8 reports any other use of a removed class.
-dontwarn org.bouncycastle.crypto.digests.GOST3411_2012_256Digest
-dontwarn org.bouncycastle.crypto.digests.GOST3411_2012_512Digest
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-dontwarn com.jcraft.jzlib.**
-dontwarn edu.umd.cs.findbugs.annotations.**
-dontwarn javax.annotation.**
-dontwarn kotlin.reflect.jvm.internal.**

# Code editor component (LGPL, one class replaced: see app/THIRD_PARTY.md). Kept unobfuscated.
-keep class io.github.rosemoe.** { *; }
-dontwarn io.github.rosemoe.**
