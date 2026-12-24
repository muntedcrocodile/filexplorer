# SPDX-License-Identifier: AGPL-3.0-or-later
# Smoke build type only; release never reads this file.
# The instrumentation APK is shrunk against the unshrunk app and omits classes
# it expects the app to provide. Keep exactly the app-side members that
# androidx.test:runner/monitor reference. Recheck with a dex cross-check
# (instrumentation references vs smoke app dex + framework) when updating AndroidX Test.

# AndroidJUnitRunner and its tracing helpers.
-keep class androidx.tracing.Trace {
    public static void beginSection(java.lang.String);
    public static void endSection();
    public static void forceEnableAppTracing();
}

# androidx.test:monitor (TestDirCalculator, AppComponentFactoryRegistry) is
# Kotlin: its lambdas extend Lambda/Function0 and it calls lazy() and areEqual().
-keep class kotlin.jvm.internal.Intrinsics {
    public static boolean areEqual(java.lang.Object, java.lang.Object);
}
-keep class kotlin.jvm.internal.Lambda { public <init>(int); }
-keep interface kotlin.jvm.functions.Function0 { public java.lang.Object invoke(); }
-keep interface kotlin.Lazy { public java.lang.Object getValue(); }
# LazyKt is a multifile facade; lazy() is declared in a LazyKt__* superclass.
-keep class kotlin.LazyKt** {
    public static kotlin.Lazy lazy(kotlin.jvm.functions.Function0);
}
