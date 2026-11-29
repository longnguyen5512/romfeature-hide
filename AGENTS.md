# AGENTS.md

This file provides guidance to Antigravity and other AI coding agents when working with code in this repository.

## Overview

RomFeatureHide is an LSPosed / Vector (Xposed API) module with package `com.fix.romfeatures`. It runs inside `system_server` (scope `android` / `system`, set in `res/values/arrays.xml`) and hides custom-ROM features, permissions, and packages (`org.lineageos.*`, `org.omnirom.*`, `org.crdroid.*`, etc.) from third-party apps. It is one component of the Pixel 5 (`redfin`, Android 17 / API 37) stack described in `../pixel5-root-suite/`.

All the logic is in `src/com/fix/romfeatures/RomFeatureHideHook.java`, which is the entry point listed in `assets/xposed_init`.

## Build

```bash
./build.sh   # → RomFeatureHide.apk
```

There is no Gradle. The script runs aapt2 (manifest + `res/`), then `javac --release 11` against `android-37.2/android.jar` plus `stubs/`, then d8 (`--min-api 30`), zips `assets/`, and signs with `apksigner` using `debug.keystore`. The keystore is auto-generated if missing and is git-ignored. The script needs `$ANDROID_HOME` (defaults to `/Users/karrynguyen/Library/Android/sdk`) with build-tools `37.0.0` and platform `android-37.2`.

- `stubs/` holds compile-only declarations: the Xposed API (`de.robv.android.xposed.*`) and hidden framework classes such as `android.content.pm.ParceledListSlice`. d8 only receives `build/classes/com/**`, so the stubs never reach `classes.dex`. Keep new stubs outside `com/` or they will be dexed and shadow the framework or Xposed bridge classes at runtime.
- The built `RomFeatureHide.apk` is **committed to git**. Rebuild it and commit it together with any source change.

There are no tests. To verify on a device: install the APK, enable it in Vector with the System Framework scope, reboot, then check `adb logcat -s RomFeatureHide`. Every hook logs `Hooked ...` on success or `Failed to hook ...` on failure.

## Hook design

- `handleLoadPackage` returns early unless `packageName` is `android` or `system`.
- Every hook sits in its own `try/catch (Throwable)` and is registered with `XposedHelpers.findAndHookMethod` / `XposedBridge.hookAllMethods` using **string class names** of `system_server` internals: `PackageManagerService`, `PackageManagerService$IPackageManagerImpl`, `IPackageManagerBase`, and `PermissionService`. Those signatures change between Android releases. A mismatch only logs a warning, so read logcat after every ROM update.
- Filtering is decided by `isCustomRomPrefix(name)` (the list of prefixes and exact names) and by `shouldFilterCaller()`, which is true when `Binder.getCallingUid() % 100000 >= 10000`. That check makes the filter apply per user, to app UIDs only. System callers always see the real data.
- List results (`ParceledListSlice`) are rebuilt rather than mutated in place.

## Invariants (each one fixes a past crash)

- The `getPackagesForUid` hook **must** skip filtering when `uid == Binder.getCallingUid()`. When the filtered result is empty it must return `null`, never `new String[0]`. Otherwise built-in ROM apps (`org.lineageos.glimpse`, `audiofx`, `recorder`, `org.omnirom.logcat`) crash with `ArrayIndexOutOfBoundsException` in `Settings.getPackageNameForUid()` / `finishAttachApplication`.
- Never filter for system UIDs (`< 10000`), because `system_server` relies on the real answers.
