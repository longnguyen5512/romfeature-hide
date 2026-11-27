# libxposed API rules (from https://github.com/libxposed/api): keep the entry class
# that META-INF/xposed/java_init.list names, and rewrite that file if it is renamed.
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-dontwarn android.content.pm.ParceledListSlice

# Keep stack traces readable in `adb logcat` after renaming.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
