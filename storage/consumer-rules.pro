# Fixed JNI entrypoint; implementation remains a private storage worker detail.
-keep class dev.muntedcrocodile.filexplorer.storage.NativeNoReplace {
    native <methods>;
}
-keep class dev.muntedcrocodile.filexplorer.storage.NativePrivateIo {
    native <methods>;
}
