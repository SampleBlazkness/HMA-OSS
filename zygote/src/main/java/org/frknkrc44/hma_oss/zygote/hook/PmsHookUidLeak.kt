package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import com.v7878.unsafe.invoke.EmulatedStackFrame
import org.frknkrc44.hma_oss.zygote.service.HookData
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.lastOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_ENGINE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.IPACKAGE_MANAGER_BASE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PACKAGE_MANAGER_INTERNAL_BASE_CLASS
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Executable

/**
 * The two holes that upstream still leaves open, ported one to one from the standalone modules that
 * were verified on this device.
 *
 * 1. uid -> package name (`getNameForUid`, `getPackagesForUid`, `getNamesForUids`).
 *    Upstream [PmsHookPMN] only hooks `getNamesForUids` on the `package_native` object, which is the
 *    zygote / ActivityThread path; an application asks the `package` service instead.
 * 2. `checkUidPermission`. A caller that cannot resolve a uid still learns from it which permissions
 *    that uid holds, while `getPackagesForUid` reports nothing, and that pair is what a detector
 *    reports as a hidden app.
 *
 * Two rules are kept identical to the standalone module on purpose:
 *
 * - the hidden set is read straight from HMA's own `config.json` ([UidConfig]) instead of
 *   `HMAService.shouldHide`, so the extra HMA preconditions (GMS exception, packages that must
 *   never hide, whitelist callers) cannot answer "not hidden" for an app HMA does hide;
 * - uid <-> package is read from `/data/system/packages.list` ([PkgList]) instead of calling
 *   PackageManagerService, so a hook never re-enters the service it is answering for.
 *
 * Every overload of every name on every class that can answer it is hooked, not just the first one
 * that reflection happens to return.
 */
@SuppressLint("PrivateApi")
@RequiresApi(Build.VERSION_CODES.P)
class PmsHookUidLeak : IFrameworkHook {
    override val TAG = "PmsHookUidLeak"

    override fun load() {
        for (clazz in UID_QUERY_CLASSES) {
            hookBeforeAll(clazz, "getNameForUid") { methodName, frame, hookData ->
                val targetUid = frame.getArgument(1) as? Int ?: return@hookBeforeAll
                val callingUid = Binder.getCallingUid()
                if (!isHidden(callingUid, targetUid)) return@hookBeforeAll
                hookData.result = null
                logD(TAG) { "@$methodName: $callingUid => $targetUid" }
            }

            hookBeforeAll(clazz, "getPackagesForUid") { methodName, frame, hookData ->
                val targetUid = frame.getArgument(1) as? Int ?: return@hookBeforeAll
                val callingUid = Binder.getCallingUid()
                if (!isHidden(callingUid, targetUid)) return@hookBeforeAll
                hookData.result = null
                logD(TAG) { "@$methodName: $callingUid => $targetUid" }
            }

            hookAfterAll(clazz, "getNamesForUids") { methodName, frame, hookData ->
                val uids = frame.getArgument(1) as? IntArray ?: return@hookAfterAll

                @Suppress("UNCHECKED_CAST")
                val names = hookData.result as? Array<String?> ?: return@hookAfterAll

                val callingUid = Binder.getCallingUid()
                var changed = false

                for (index in uids.indices) {
                    if (index >= names.size) break
                    if (!isHidden(callingUid, uids[index])) continue
                    names[index] = null
                    changed = true
                }

                if (changed) {
                    hookData.result = names
                    logD(TAG) { "@$methodName: $callingUid => ${uids.contentToString()}" }
                }
            }
        }

        // AIDL side (`package` service) and in-process side; PermissionManagerService itself is
        // already covered by upstream PermissionManagerHook.
        for (clazz in CHECK_UID_PERMISSION_CLASSES) {
            hookBeforeAll(clazz, "checkUidPermission") { methodName, frame, hookData ->
                val targetUid = frame.dumpArgs().lastOrNullWithType<Int>() ?: return@hookBeforeAll
                val callingUid = Binder.getCallingUid()
                if (!isHidden(callingUid, targetUid)) return@hookBeforeAll
                hookData.result = PackageManager.PERMISSION_DENIED
                logD(TAG) { "@$methodName: $callingUid => $targetUid denied" }
            }
        }

        logI(TAG) { "uid hiding hooks installed" }
    }

    private fun hookBeforeAll(
        className: String,
        methodName: String,
        body: (String, EmulatedStackFrame, HookData) -> Unit,
    ) {
        val methods = methods(className, methodName)
        if (methods.isEmpty()) {
            logI(TAG) { "No $className.$methodName to hook" }
            return
        }
        for (executable in methods) {
            hooker.addHookOnMethod(executable) { original, frame ->
                hooker.hookBeforeCommon(methodName, original, frame) { name, currentFrame, hookData ->
                    body(name, currentFrame, hookData)
                }
            }
        }
    }

    private fun hookAfterAll(
        className: String,
        methodName: String,
        body: (String, EmulatedStackFrame, HookData) -> Unit,
    ) {
        val methods = methods(className, methodName)
        if (methods.isEmpty()) {
            logI(TAG) { "No $className.$methodName to hook" }
            return
        }
        for (executable in methods) {
            hooker.addHookOnMethod(executable) { original, frame ->
                hooker.hookAfterCommon(methodName, false, original, frame) { name, currentFrame, hookData ->
                    body(name, currentFrame, hookData)
                }
            }
        }
    }

    /** Every declaration of [methodName] on [className] and its superclasses, like hookAllMethods. */
    private fun methods(className: String, methodName: String): List<Executable> {
        var clazz: Class<*>? = try {
            SystemServerHook.classLoader.loadClass(className)
        } catch (cause: Throwable) {
            logD(TAG) { "Class $className not found" }
            return emptyList()
        }

        val found = ArrayList<Executable>()
        while (clazz != null && clazz != Any::class.java) {
            for (method in clazz.declaredMethods) {
                if (method.name == methodName) found.add(method)
            }
            clazz = clazz.superclass
        }
        return found
    }

    private fun isHidden(callerUid: Int, targetUid: Int): Boolean {
        if (callerUid == targetUid) return false
        if (callerUid < ORDINARY_UID_START || targetUid < ORDINARY_UID_START) return false

        val caller = PkgList.firstPackage(callerUid) ?: return false
        val hidden = UidConfig.hiddenFor(caller)
        if (hidden.isEmpty()) return false

        for (target in PkgList.packages(targetUid)) {
            if (target in hidden) return true
        }
        return false
    }

    private companion object {
        const val ORDINARY_UID_START = 10_000

        val UID_QUERY_CLASSES = arrayOf(
            "com.android.server.pm.ComputerEngine",
            IPACKAGE_MANAGER_BASE_CLASS,
            PACKAGE_MANAGER_INTERNAL_BASE_CLASS,
        )

        val CHECK_UID_PERMISSION_CLASSES = arrayOf(
            IPACKAGE_MANAGER_BASE_CLASS,
            COMPUTER_ENGINE_CLASS,
        )
    }

    /**
     * `caller package -> packages HMA hides from it`, read from HMA's `config.json` with the same
     * rules the standalone module used: templates (non whitelist) + `extraAppList`, minus
     * `extraOppositeAppList`; a whitelist caller gets an empty set.
     */
    private object UidConfig {
        private val cache = HashMap<String, Set<String>>()
        private var lastModified = -1L

        @Synchronized
        fun hiddenFor(caller: String): Set<String> {
            val config = findConfig() ?: return emptySet()

            val modified = config.lastModified()
            if (modified != lastModified) {
                cache.clear()
                lastModified = modified
            }
            cache[caller]?.let { return it }

            val hidden = runCatching { parse(config, caller) }.getOrElse { emptySet() }
            cache[caller] = hidden
            return hidden
        }

        private fun parse(config: File, caller: String): Set<String> {
            val root = JSONObject(config.readText())
            val scope = root.optJSONObject("scope") ?: return emptySet()
            val appConfig = scope.optJSONObject(caller) ?: return emptySet()
            if (appConfig.optBoolean("useWhitelist", false)) return emptySet()

            val hidden = HashSet<String>()

            val templates = root.optJSONObject("templates")
            val apply = appConfig.optJSONArray("applyTemplates")
            if (templates != null && apply != null) {
                for (index in 0 until apply.length()) {
                    val template = templates.optJSONObject(apply.optString(index)) ?: continue
                    if (template.optBoolean("isWhitelist", false)) continue
                    val apps = template.optJSONArray("appList") ?: continue
                    for (app in 0 until apps.length()) hidden.add(apps.optString(app))
                }
            }

            appConfig.optJSONArray("extraAppList")?.let { extra ->
                for (index in 0 until extra.length()) hidden.add(extra.optString(index))
            }

            appConfig.optJSONArray("extraOppositeAppList")?.let { opposite ->
                for (index in 0 until opposite.length()) hidden.remove(opposite.optString(index))
            }

            return hidden
        }

        private fun findConfig(): File? {
            val dirs = File("/data/misc").listFiles() ?: return null
            for (dir in dirs) {
                if (!dir.isDirectory || !dir.name.startsWith("hide_my_applist_")) continue
                val config = File(dir, "config.json")
                if (config.isFile) return config
            }
            return null
        }
    }

    /**
     * Reader for `/data/system/packages.list` (`package uid ...`). The cache is keyed on mtime *and*
     * size because the file is rewritten in place on every install/uninstall.
     */
    private object PkgList {
        private val file = File("/data/system/packages.list")
        private val byUid = HashMap<Int, List<String>>()
        private var lastModified = -1L
        private var lastSize = -1L

        fun packages(uid: Int): List<String> {
            refresh()
            synchronized(byUid) { return byUid[uid] ?: emptyList() }
        }

        fun firstPackage(uid: Int): String? = packages(uid).firstOrNull()

        @Synchronized
        private fun refresh() {
            val modified = file.lastModified()
            val size = file.length()
            if (modified == lastModified && size == lastSize && byUid.isNotEmpty()) return

            val parsed = HashMap<Int, MutableList<String>>()
            runCatching {
                file.forEachLine { line ->
                    val firstSpace = line.indexOf(' ')
                    if (firstSpace <= 0) return@forEachLine
                    val secondSpace = line.indexOf(' ', firstSpace + 1)
                    val uidText = if (secondSpace < 0) {
                        line.substring(firstSpace + 1)
                    } else {
                        line.substring(firstSpace + 1, secondSpace)
                    }
                    val uid = uidText.toIntOrNull() ?: return@forEachLine
                    parsed.getOrPut(uid) { ArrayList(2) }.add(line.substring(0, firstSpace))
                }
            }

            synchronized(byUid) {
                byUid.clear()
                for ((uid, names) in parsed) byUid[uid] = names.toList()
            }
            lastModified = modified
            lastSize = size
        }
    }
}