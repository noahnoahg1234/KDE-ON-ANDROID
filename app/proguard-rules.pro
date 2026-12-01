# Release builds are shrunk by R8, which renames classes and fields nothing in Kotlin/Java seems to look up by name.

# zstd-jni (unpacks Ubuntu's .deb packages, which are zstd-compressed): its native code reads and writes these
# classes' fields by name (srcPos, dstPos…). Renamed, the first Ubuntu package unpacked crashed KDX in native code –
# no Java error, no crash report, just KDX closing in the middle of installing the Ubuntu base.
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**
