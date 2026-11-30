# The framework (Vector/LSPosed) loads the module through assets/xposed_init, which
# names the entry class as a plain string, so R8 cannot see that reference.
-keep class * implements de.robv.android.xposed.IXposedHookLoadPackage { *; }

# The Xposed API (and the hidden-framework stubs) are compile-only: the framework
# provides the real classes at runtime, so R8 must not warn about or touch them.
-dontwarn de.robv.android.xposed.**
-dontwarn android.content.pm.ParceledListSlice

# Keep stack traces readable in `adb logcat` after renaming.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
