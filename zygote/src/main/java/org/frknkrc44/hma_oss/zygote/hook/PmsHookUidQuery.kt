package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_ENGINE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PMS_IPACKAGE_MANAGER_IMPL_CLASS
import java.io.File

/**
 * Hides the uid -> package name direction, ported from the standalone `uidhide` Xposed module.
 *
 * Upstream only hooks `getNamesForUids` on `package_native` ([PmsHookPMN]), the path used by zygote
 * and ActivityThread. An application talks to the `package` service instead, so `getNameForUid`,
 * `getPackagesForUid` and `getNamesForUids` are still answered by the package manager
 * implementation and a detector can enumerate uids to prove that an app is installed but hidden.
 *
 * The decision never calls back into PackageManagerService while a PackageManagerService method is
 * on the stack: uid <-> package name comes from `/data/system/packages.list`, and "is this package
 * hidden from that caller" comes from HMA's own [HMAService.shouldHide], so the answer is exactly
 * the one HMA itself would give.
 */
@SuppressLint("PrivateApi")
@RequiresApi(Build.VERSION_CODES.P)
class PmsHookUidQuery : IFrameworkHook {
    override val TAG = "PmsHookUidQuery"

    override fun load() {
        hooker.apply {
            for (clazz in UID_QUERY_CLASSES) {
                hookBefore(clazz, "getNameForUid") { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore
                    val callingUid = Binder.getCallingUid()
                    if (!isHidden(callingUid, targetUid)) return@hookBefore
                    hookData.result = null
                    logI(TAG) { "@$methodName: $callingUid => $targetUid" }
                }

                hookBefore(clazz, "getPackagesForUid") { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore
                    val callingUid = Binder.getCallingUid()
                    if (!isHidden(callingUid, targetUid)) return@hookBefore
                    hookData.result = null
                    logI(TAG) { "@$methodName: $callingUid => $targetUid" }
                }

                hookAfter(clazz, "getNamesForUids") { methodName, frame, hookData ->
                    val uids = frame.getArgument(1) as? IntArray ?: return@hookAfter

                    @Suppress("UNCHECKED_CAST")
                    val names = hookData.result as? Array<String?> ?: return@hookAfter

                    val callerUid = Binder.getCallingUid()
                    var changed = false

                    for (index in uids.indices) {
                        if (index >= names.size) break
                        if (!isHidden(callerUid, uids[index])) continue
                        names[index] = null
                        changed = true
                    }

                    if (changed) {
                        hookData.result = names
                        logI(TAG) { "@$methodName: $callerUid => ${uids.contentToString()}" }
                    }
                }
            }
        }
    }

    private fun isHidden(callerUid: Int, targetUid: Int): Boolean {
        if (callerUid == targetUid) return false
        if (callerUid < ORDINARY_UID_START || targetUid < ORDINARY_UID_START) return false

        val caller = UidNames.firstPackage(callerUid) ?: return false
        val targets = UidNames.packages(targetUid)
        if (targets.isEmpty()) return false

        return targets.any { service.shouldHide(caller, it) }
    }

    private companion object {
        const val ORDINARY_UID_START = 10_000
        const val IPACKAGE_MANAGER_BASE_CLASS = "com.android.server.pm.IPackageManagerBase"
        const val PACKAGE_MANAGER_INTERNAL_BASE_CLASS =
            "com.android.server.pm.PackageManagerInternalBase"

        val UID_QUERY_CLASSES = arrayOf(
            COMPUTER_ENGINE_CLASS,
            PMS_IPACKAGE_MANAGER_IMPL_CLASS,
            IPACKAGE_MANAGER_BASE_CLASS,
            PACKAGE_MANAGER_INTERNAL_BASE_CLASS,
        )
    }

    /**
     * Minimal reader of `/data/system/packages.list` (`package uid ...`, one per line), so nothing
     * in the hook path has to call PackageManagerService again. The cache is keyed on mtime *and*
     * size: the file is rewritten in place on every install/uninstall, and mtime alone can miss two
     * rewrites inside the same second.
     */
    private object UidNames {
        private val file = File("/data/system/packages.list")

        @Volatile
        private var byUid: Map<Int, List<String>> = emptyMap()

        @Volatile
        private var lastModified = -1L

        @Volatile
        private var lastSize = -1L

        fun packages(uid: Int): List<String> {
            refresh()
            return byUid[uid] ?: emptyList()
        }

        fun firstPackage(uid: Int): String? = packages(uid).firstOrNull()

        @Synchronized
        private fun refresh() {
            val modified = file.lastModified()
            val size = file.length()
            if (modified == lastModified && size == lastSize && byUid.isNotEmpty()) return

            val map = HashMap<Int, MutableList<String>>()
            try {
                file.forEachLine { line ->
                    val first = line.indexOf(' ')
                    if (first <= 0) return@forEachLine
                    val second = line.indexOf(' ', first + 1)
                    val uidText = if (second < 0) {
                        line.substring(first + 1)
                    } else {
                        line.substring(first + 1, second)
                    }
                    val uid = uidText.toIntOrNull() ?: return@forEachLine
                    map.getOrPut(uid) { ArrayList(2) }.add(line.substring(0, first))
                }
            } catch (cause: Throwable) {
                return
            }

            byUid = map.mapValues { it.value.toList() }
            lastModified = modified
            lastSize = size
        }
    }
}