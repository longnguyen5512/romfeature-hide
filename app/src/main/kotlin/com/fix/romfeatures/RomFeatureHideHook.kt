package com.fix.romfeatures

import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ParceledListSlice
import android.content.pm.PermissionGroupInfo
import android.content.pm.PermissionInfo
import android.os.Binder
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodHook.MethodHookParam
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method

private const val TAG = "RomFeatureHide"

@Volatile
private var sPmBase: Any? = null

@Volatile
private var sGetPackagesForUidMethod: Method? = null

private val sInUidVisibilityCheck: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

private fun isCustomRomPrefix(name: String?): Boolean {
    if (name == null) return false
    return name.startsWith("org.lineageos.") ||
        name.startsWith("lineageos.") ||
        name.startsWith("org.omnirom.") ||
        name.startsWith("org.evolution.") ||
        name.startsWith("org.crdroid.") ||
        name.startsWith("com.crdroid.") ||
        name.startsWith("org.protonaosp.") ||
        name.startsWith("org.calyxos.") ||
        name.startsWith("com.libremobileos.") ||
        name.startsWith("com.android.axion.") ||
        name.startsWith("io.chaldeaprjkt.") ||
        name == "com.android.applocker" ||
        name == "com.chiller3.bcr" ||
        name == "com.android.frameworks.core.batterystatsviewer"
}

private fun isUidVisibleToCaller(targetUid: Int): Boolean {
    val callingUid = Binder.getCallingUid()
    if (callingUid % 100000 < 10000) return true
    if (targetUid % 100000 < 10000) return true
    if (targetUid == callingUid) return true
    if (sInUidVisibilityCheck.get() == true) return true

    var pmBase = sPmBase
    if (pmBase == null) {
        try {
            val smClass = Class.forName("android.os.ServiceManager")
            pmBase = smClass.getMethod("getService", String::class.java).invoke(null, "package")
            if (pmBase != null) sPmBase = pmBase
        } catch (_: Throwable) {
        }
    }
    if (pmBase == null) return true

    sInUidVisibilityCheck.set(true)
    return try {
        var m = sGetPackagesForUidMethod
        if (m == null) {
            m = pmBase.javaClass.getMethod("getPackagesForUid", Int::class.java)
            m.isAccessible = true
            sGetPackagesForUidMethod = m
        }
        val res = m!!.invoke(pmBase, targetUid)
        if (res !is Array<*>) false else res.isNotEmpty()
    } catch (_: Throwable) {
        true
    } finally {
        sInUidVisibilityCheck.set(false)
    }
}

private fun shouldFilterCaller(): Boolean = Binder.getCallingUid() % 100000 >= 10000

/**
 * The elements of [orig] without those matching [drop] (null elements are kept), or
 * null when nothing matched, so callers only replace the result when they changed it.
 */
private inline fun <T> dropMatching(orig: List<T?>, drop: (T) -> Boolean): List<T?>? {
    val kept = orig.filterNot { it != null && drop(it) }
    return if (kept.size == orig.size) null else kept
}

private inline fun before(crossinline block: (MethodHookParam) -> Unit): XC_MethodHook =
    object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) = block(param)
    }

private inline fun after(crossinline block: (MethodHookParam) -> Unit): XC_MethodHook =
    object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) = block(param)
    }

/**
 * For a hooked permission check that returned PERMISSION_GRANTED: flip it to DENIED when
 * the uid at [uidArgIndex] is one the caller must not see.
 */
private fun denyIfUidInvisible(param: MethodHookParam, uidArgIndex: Int) {
    if (!shouldFilterCaller()) return
    val res = param.result
    if (res !is Int || res != PackageManager.PERMISSION_GRANTED) return
    val uid = param.args[uidArgIndex]
    if (uid is Int && !isUidVisibleToCaller(uid)) {
        param.result = PackageManager.PERMISSION_DENIED
    }
}

private fun rememberPmBase(param: MethodHookParam) {
    if (sPmBase == null && param.thisObject != null) {
        sPmBase = param.thisObject
    }
}

class RomFeatureHideHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android" && lpparam.packageName != "system") return
        Log.i(TAG, "Loaded in System Framework (${lpparam.processName})")

        try {
            XposedHelpers.findAndHookMethod(
                "com.android.server.pm.PackageManagerService",
                lpparam.classLoader,
                "hasSystemFeature",
                String::class.java,
                Int::class.java,
                before { param ->
                    val name = param.args[0] as String?
                    if (shouldFilterCaller() && isCustomRomPrefix(name)) {
                        param.result = false
                    }
                },
            )
            Log.i(TAG, "Hooked PackageManagerService.hasSystemFeature")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook hasSystemFeature: $t")
        }

        try {
            XposedHelpers.findAndHookMethod(
                "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
                lpparam.classLoader,
                "getSystemAvailableFeatures",
                after { param ->
                    if (!shouldFilterCaller()) return@after
                    val res = param.result
                    if (res !is ParceledListSlice<*>) return@after
                    @Suppress("UNCHECKED_CAST")
                    val orig = (res as ParceledListSlice<FeatureInfo>).list
                    if (orig == null || orig.isEmpty()) return@after
                    val filtered = dropMatching(orig) { isCustomRomPrefix(it.name) }
                    if (filtered != null) {
                        @Suppress("UNCHECKED_CAST")
                        param.result = ParceledListSlice(filtered as List<FeatureInfo>)
                    }
                },
            )
            Log.i(TAG, "Hooked IPackageManagerImpl.getSystemAvailableFeatures")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook getSystemAvailableFeatures: $t")
        }

        hookPermissions(lpparam.classLoader)
        hookPackageManagerQueries(lpparam.classLoader)
    }

    private fun hookPermissions(cl: ClassLoader) {
        val permSvc = XposedHelpers.findClassIfExists(
            "com.android.server.permission.access.permission.PermissionService", cl,
        ) ?: return

        try {
            XposedHelpers.findAndHookMethod(
                permSvc,
                "getPermissionInfo",
                String::class.java,
                Int::class.java,
                String::class.java,
                before { param ->
                    if (shouldFilterCaller() && isCustomRomPrefix(param.args[0] as String?)) {
                        param.result = null
                    }
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook PermissionService.getPermissionInfo: $t")
        }

        try {
            XposedHelpers.findAndHookMethod(
                permSvc,
                "queryPermissionsByGroup",
                String::class.java,
                Int::class.java,
                after { param ->
                    if (!shouldFilterCaller()) return@after
                    val res = param.result
                    if (res !is List<*>) return@after
                    @Suppress("UNCHECKED_CAST")
                    val orig = res as List<PermissionInfo?>
                    val filtered = dropMatching(orig) {
                        isCustomRomPrefix(it.name) || isCustomRomPrefix(it.packageName)
                    }
                    if (filtered != null) param.result = filtered
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook PermissionService.queryPermissionsByGroup: $t")
        }

        try {
            XposedHelpers.findAndHookMethod(
                permSvc,
                "getAllPermissionGroups",
                Int::class.java,
                after { param ->
                    if (!shouldFilterCaller()) return@after
                    val res = param.result
                    if (res !is List<*>) return@after
                    @Suppress("UNCHECKED_CAST")
                    val orig = res as List<PermissionGroupInfo?>
                    val filtered = dropMatching(orig) {
                        isCustomRomPrefix(it.name) || isCustomRomPrefix(it.packageName)
                    }
                    if (filtered != null) param.result = filtered
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook PermissionService.getAllPermissionGroups: $t")
        }

        try {
            XposedHelpers.findAndHookMethod(
                permSvc,
                "checkUidPermission",
                Int::class.java,
                String::class.java,
                String::class.java,
                after { param -> denyIfUidInvisible(param, 0) },
            )
            Log.i(TAG, "Hooked PermissionService.checkUidPermission")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook PermissionService.checkUidPermission: $t")
        }
    }

    private fun hookPackageManagerQueries(cl: ClassLoader) {
        val pmBase = XposedHelpers.findClassIfExists(
            "com.android.server.pm.IPackageManagerBase", cl,
        ) ?: return

        try {
            XposedHelpers.findAndHookMethod(
                pmBase,
                "getPackagesForUid",
                Int::class.java,
                after { param ->
                    rememberPmBase(param)
                    if (!shouldFilterCaller()) return@after
                    // Allow a process to resolve its own package name (e.g. system/Lineage/OmniROM apps in Settings)
                    val uid = param.args[0]
                    if (uid is Int && uid == Binder.getCallingUid()) return@after
                    @Suppress("UNCHECKED_CAST")
                    val pkgs = param.result as Array<String?>?
                    if (pkgs == null || pkgs.isEmpty()) return@after
                    val filtered = dropMatching(pkgs.asList()) { isCustomRomPrefix(it) }
                    if (filtered != null) {
                        // Return null (not empty array) when all packages were filtered to match AOSP contract
                        param.result = if (filtered.isEmpty()) null else filtered.toTypedArray()
                    }
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook getPackagesForUid: $t")
        }

        try {
            XposedHelpers.findAndHookMethod(
                pmBase,
                "checkUidPermission",
                String::class.java,
                Int::class.java,
                after { param ->
                    rememberPmBase(param)
                    denyIfUidInvisible(param, 1)
                },
            )
            Log.i(TAG, "Hooked IPackageManagerBase.checkUidPermission")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook IPackageManagerBase.checkUidPermission: $t")
        }

        try {
            val ams = XposedHelpers.findClassIfExists("com.android.server.am.ActivityManagerService", cl)
            if (ams != null) {
                XposedHelpers.findAndHookMethod(
                    ams,
                    "checkPermissionForDevice",
                    String::class.java,
                    Int::class.java,
                    Int::class.java,
                    Int::class.java,
                    after { param -> denyIfUidInvisible(param, 2) },
                )
                Log.i(TAG, "Hooked ActivityManagerService.checkPermissionForDevice")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook ActivityManagerService.checkPermissionForDevice: $t")
        }

        try {
            XposedBridge.hookAllMethods(
                pmBase,
                "getPackageInfo",
                after { param ->
                    rememberPmBase(param)
                    if (!shouldFilterCaller()) return@after
                    val pi = param.result as? PackageInfo ?: return@after
                    val perms = pi.permissions
                    if (pi.packageName == "android" && perms != null) {
                        val kept = dropMatching(perms.asList()) { isCustomRomPrefix(it.name) }
                        if (kept != null) {
                            pi.permissions = kept.toTypedArray()
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to hook getPackageInfo: $t")
        }
    }
}
