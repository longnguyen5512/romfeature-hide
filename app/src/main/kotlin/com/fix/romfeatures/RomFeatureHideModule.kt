package com.fix.romfeatures

import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ParceledListSlice
import android.content.pm.PermissionGroupInfo
import android.content.pm.PermissionInfo
import android.os.Binder
import android.util.Log
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "RomFeatureHide"

@Volatile
private var sPmBase: Any? = null

@Volatile
private var sGetPackagesForUidMethod: Method? = null

private val sInRawUidLookup: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

private val sTrustedCallerCache = ConcurrentHashMap<Int, Boolean>()

private fun isTrustedSystemPackage(pkg: String): Boolean {
    if (pkg == "com.android.vending") return false
    return pkg.startsWith("com.android.") ||
        pkg.startsWith("com.google.android.providers.") ||
        pkg == "com.google.android.permissioncontroller" ||
        pkg == "com.google.android.documentsui" ||
        isCustomRomPrefix(pkg)
}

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

private fun getPackagesForUidRaw(targetUid: Int, clearIdentity: Boolean = true): Array<String?>? {
    var pmBase = sPmBase
    if (pmBase == null) {
        try {
            val smClass = Class.forName("android.os.ServiceManager")
            pmBase = smClass.getMethod("getService", String::class.java).invoke(null, "package")
            if (pmBase != null) sPmBase = pmBase
        } catch (_: Throwable) {
        }
    }
    if (pmBase == null) return null

    sInRawUidLookup.set(true)
    val token = if (clearIdentity) Binder.clearCallingIdentity() else 0L
    return try {
        var m = sGetPackagesForUidMethod
        if (m == null) {
            m = pmBase.javaClass.getMethod("getPackagesForUid", Int::class.java)
            m.isAccessible = true
            sGetPackagesForUidMethod = m
        }
        @Suppress("UNCHECKED_CAST")
        m!!.invoke(pmBase, targetUid) as? Array<String?>
    } catch (_: Throwable) {
        null
    } finally {
        if (clearIdentity) Binder.restoreCallingIdentity(token)
        sInRawUidLookup.set(false)
    }
}

private fun isUidVisibleToCaller(targetUid: Int): Boolean {
    val callingUid = Binder.getCallingUid()
    if (callingUid % 100000 < 10000) return true
    if (targetUid % 100000 < 10000) return true
    if (targetUid == callingUid) return true

    val pkgs = getPackagesForUidRaw(targetUid, clearIdentity = true)
    if (pkgs != null && pkgs.none { it != null && !isCustomRomPrefix(it) }) return false

    // Also reflect caller-scoped hiding (e.g. HMA-OSS or Package Visibility) so
    // checkUidPermission matches getPackagesForUid(targetUid).
    val callerPkgs = getPackagesForUidRaw(targetUid, clearIdentity = false)
    return callerPkgs != null && callerPkgs.isNotEmpty()
}

private fun shouldFilterCaller(): Boolean {
    val callingUid = Binder.getCallingUid()
    if (callingUid % 100000 < 10000) return false
    if (sInRawUidLookup.get() == true) return false
    sTrustedCallerCache[callingUid]?.let { return !it }
    val pkgs = getPackagesForUidRaw(callingUid) ?: return true
    val trusted = pkgs.any { it != null && isTrustedSystemPackage(it) }
    sTrustedCallerCache[callingUid] = trusted
    return !trusted
}

/**
 * The elements of [orig] without those matching [drop] (null elements are kept), or
 * null when nothing matched, so callers only replace the result when they changed it.
 */
private inline fun <T> dropMatching(orig: List<T?>, drop: (T) -> Boolean): List<T?>? {
    val kept = orig.filterNot { it != null && drop(it) }
    return if (kept.size == orig.size) null else kept
}

private fun rememberPmBase(thisObject: Any?) {
    if (sPmBase == null && thisObject != null) {
        sPmBase = thisObject
    }
}

/**
 * For a hooked permission check whose original result was [res]: flip PERMISSION_GRANTED to
 * DENIED when the uid at [uidArgIndex] is one the caller must not see.
 */
private fun denyIfUidInvisible(chain: Chain, res: Any?, uidArgIndex: Int): Any? {
    if (!shouldFilterCaller()) return res
    if (res !is Int || res != PackageManager.PERMISSION_GRANTED) return res
    val uid = chain.getArg(uidArgIndex)
    return if (uid is Int && !isUidVisibleToCaller(uid)) PackageManager.PERMISSION_DENIED else res
}

/** [name] declared on [cls] or, like XposedHelpers did, on the nearest superclass that has it. */
private fun findMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method {
    var c: Class<*>? = cls
    while (c != null) {
        try {
            return c.getDeclaredMethod(name, *params)
        } catch (_: NoSuchMethodException) {
            c = c.superclass
        }
    }
    throw NoSuchMethodException("${cls.name}.$name")
}

private fun findClassIfExists(name: String, cl: ClassLoader): Class<*>? =
    try {
        Class.forName(name, false, cl)
    } catch (_: Throwable) {
        null
    }

/** Marker a [before] block returns to let the original method run. */
private object Proceed

/** Runs [block] ahead of [m]; its return value replaces the result unless it is [Proceed]. */
private inline fun XposedModule.before(m: Method, crossinline block: (Chain) -> Any?) {
    hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain ->
        val r = block(chain)
        if (r === Proceed) chain.proceed() else r
    }
}

/** Runs [block] after [m] with its original result; the block returns the result to use. */
private inline fun XposedModule.after(m: Method, crossinline block: (Chain, Any?) -> Any?) {
    hook(m).setExceptionMode(ExceptionMode.PROTECTIVE).intercept { chain -> block(chain, chain.proceed()) }
}

/** Runs [block], logging `Hooked [what]` on success when [logOk] and `Failed to hook` on error. */
private inline fun tryHook(what: String, logOk: Boolean = false, block: () -> Unit) {
    try {
        block()
        if (logOk) Log.i(TAG, "Hooked $what")
    } catch (t: Throwable) {
        Log.w(TAG, "Failed to hook $what: $t")
    }
}

class RomFeatureHideModule : XposedModule() {
    private var processName = "?"

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val cl = param.classLoader
        Log.i(TAG, "Loaded in System Framework ($processName)")

        tryHook("PackageManagerService.hasSystemFeature", logOk = true) {
            val pms = Class.forName("com.android.server.pm.PackageManagerService", false, cl)
            before(findMethod(pms, "hasSystemFeature", String::class.java, Int::class.java)) { chain ->
                val name = chain.getArg(0) as String?
                if (shouldFilterCaller() && isCustomRomPrefix(name)) false else Proceed
            }
        }

        tryHook("IPackageManagerImpl.getSystemAvailableFeatures", logOk = true) {
            val impl = Class.forName(
                "com.android.server.pm.PackageManagerService\$IPackageManagerImpl", false, cl,
            )
            after(findMethod(impl, "getSystemAvailableFeatures")) { _, res ->
                if (!shouldFilterCaller() || res !is ParceledListSlice<*>) return@after res
                @Suppress("UNCHECKED_CAST")
                val orig = (res as ParceledListSlice<FeatureInfo>).list
                if (orig == null || orig.isEmpty()) return@after res
                val filtered = dropMatching(orig) { isCustomRomPrefix(it.name) } ?: return@after res
                @Suppress("UNCHECKED_CAST")
                ParceledListSlice(filtered as List<FeatureInfo>)
            }
        }

        hookPermissions(cl)
        hookPackageManagerQueries(cl)
    }

    private fun hookPermissions(cl: ClassLoader) {
        val permSvc = findClassIfExists(
            "com.android.server.permission.access.permission.PermissionService", cl,
        ) ?: return

        tryHook("PermissionService.getPermissionInfo") {
            before(findMethod(permSvc, "getPermissionInfo", String::class.java, Int::class.java, String::class.java)) { chain ->
                if (shouldFilterCaller() && isCustomRomPrefix(chain.getArg(0) as String?)) null else Proceed
            }
        }

        tryHook("PermissionService.queryPermissionsByGroup") {
            after(findMethod(permSvc, "queryPermissionsByGroup", String::class.java, Int::class.java)) { _, res ->
                if (!shouldFilterCaller() || res !is List<*>) return@after res
                @Suppress("UNCHECKED_CAST")
                val orig = res as List<PermissionInfo?>
                dropMatching(orig) { isCustomRomPrefix(it.name) || isCustomRomPrefix(it.packageName) } ?: res
            }
        }

        tryHook("PermissionService.getAllPermissionGroups") {
            after(findMethod(permSvc, "getAllPermissionGroups", Int::class.java)) { _, res ->
                if (!shouldFilterCaller() || res !is List<*>) return@after res
                @Suppress("UNCHECKED_CAST")
                val orig = res as List<PermissionGroupInfo?>
                dropMatching(orig) { isCustomRomPrefix(it.name) || isCustomRomPrefix(it.packageName) } ?: res
            }
        }

        tryHook("PermissionService.checkUidPermission", logOk = true) {
            for (m in permSvc.declaredMethods) {
                if (m.name != "checkUidPermission") continue
                val p = m.parameterTypes
                val uidIdx = when {
                    p.isNotEmpty() && p[0] == Int::class.java -> 0
                    p.size >= 2 && p[1] == Int::class.java -> 1
                    else -> continue
                }
                after(m) { chain, res -> denyIfUidInvisible(chain, res, uidIdx) }
            }
        }

        val pmsPerm = findClassIfExists(
            "com.android.server.pm.permission.PermissionManagerService", cl,
        )
        if (pmsPerm != null) {
            tryHook("PermissionManagerService.checkUidPermission", logOk = true) {
                for (m in pmsPerm.declaredMethods) {
                    if (m.name != "checkUidPermission") continue
                    val p = m.parameterTypes
                    val uidIdx = when {
                        p.isNotEmpty() && p[0] == Int::class.java -> 0
                        p.size >= 2 && p[1] == Int::class.java -> 1
                        else -> continue
                    }
                    after(m) { chain, res -> denyIfUidInvisible(chain, res, uidIdx) }
                }
            }
        }
    }

    private fun hookPackageManagerQueries(cl: ClassLoader) {
        val pmBase = findClassIfExists("com.android.server.pm.IPackageManagerBase", cl) ?: return

        tryHook("getPackagesForUid") {
            after(findMethod(pmBase, "getPackagesForUid", Int::class.java)) { chain, res ->
                rememberPmBase(chain.thisObject)
                if (sInRawUidLookup.get() == true) return@after res
                if (!shouldFilterCaller()) return@after res
                // Allow a process to resolve its own package name (e.g. system/Lineage/OmniROM apps in Settings)
                val uid = chain.getArg(0)
                if (uid is Int && uid == Binder.getCallingUid()) return@after res
                @Suppress("UNCHECKED_CAST")
                val pkgs = res as Array<String?>?
                if (pkgs == null || pkgs.isEmpty()) return@after res
                val filtered = dropMatching(pkgs.asList()) { isCustomRomPrefix(it) } ?: return@after res
                // Return null (not empty array) when all packages were filtered to match AOSP contract
                if (filtered.isEmpty()) null else filtered.toTypedArray()
            }
        }

        tryHook("IPackageManagerBase.checkUidPermission", logOk = true) {
            after(findMethod(pmBase, "checkUidPermission", String::class.java, Int::class.java)) { chain, res ->
                rememberPmBase(chain.thisObject)
                denyIfUidInvisible(chain, res, 1)
            }
        }

        tryHook("ActivityManagerService.checkPermission*", logOk = true) {
            val ams = findClassIfExists("com.android.server.am.ActivityManagerService", cl)
            if (ams != null) {
                for (m in ams.declaredMethods) {
                    if (m.name != "checkPermission" && m.name != "checkPermissionForDevice") continue
                    val p = m.parameterTypes
                    if (p.size >= 3 && p[0] == String::class.java &&
                        p[1] == Int::class.java && p[2] == Int::class.java
                    ) {
                        after(m) { chain, res -> denyIfUidInvisible(chain, res, 2) }
                    }
                }
            }
        }

        tryHook("getPackageInfo") {
            for (m in pmBase.declaredMethods) {
                if (m.name != "getPackageInfo") continue
                after(m) { chain, res ->
                    rememberPmBase(chain.thisObject)
                    if (!shouldFilterCaller()) return@after res
                    val pi = res as? PackageInfo ?: return@after res
                    val perms = pi.permissions
                    if (pi.packageName == "android" && perms != null) {
                        val kept = dropMatching(perms.asList()) { isCustomRomPrefix(it.name) }
                        if (kept != null) {
                            pi.permissions = kept.toTypedArray()
                        }
                    }
                    res
                }
            }
        }
    }
}
