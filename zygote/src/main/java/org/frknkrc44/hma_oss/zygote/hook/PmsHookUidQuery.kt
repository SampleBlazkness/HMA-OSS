package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_ENGINE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PMS_IPACKAGE_MANAGER_IMPL_CLASS

/**
 * Hides the uid -> package name direction on the surfaces that upstream still leaves open.
 *
 * [PmsHookPMN] only hooks `getNamesForUids` on the `package_native` object, which is the path used
 * by zygote and ActivityThread. A normal application talks to the `package` service instead, so
 * `getNamesForUids`, `getNameForUid` and `getPackagesForUid` are still answered by the
 * package manager implementation itself, and a detector can learn which uids exist and what they
 * are called even while the installed-app lists are filtered.
 *
 * Every answer goes through [applyPackageHidingLambda], so this hook follows the same hide rules,
 * the same caller cache and the same filter counter as every other package query.
 */
@SuppressLint("PrivateApi")
@RequiresApi(Build.VERSION_CODES.P)
class PmsHookUidQuery : PmsHookTargetBase() {
    override val TAG = "PmsHookUidQuery"

    override fun load() {
        hooker.apply {
            for (clazz in UID_QUERY_CLASSES) {
                hookAfter(clazz, "getNameForUid") { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookAfter
                    val result = hookData.result as? String ?: return@hookAfter
                    if (result.isEmpty()) return@hookAfter

                    val callingUid = Binder.getCallingUid()
                    if (shouldSkip(callingUid, targetUid)) return@hookAfter

                    val targetApp = result.removePrefix(SHARED_UID_PREFIX)
                    applyPackageHidingLambda(
                        methodName,
                        hookData,
                        { callingUid },
                        { targetApp },
                        ::getPackagesForUidLocal,
                    ) { null }
                }

                hookAfter(clazz, "getPackagesForUid") { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookAfter
                    val names = hookData.result as? Array<*> ?: return@hookAfter
                    if (names.isEmpty()) return@hookAfter

                    val callingUid = Binder.getCallingUid()
                    if (shouldSkip(callingUid, targetUid)) return@hookAfter

                    // A uid can own several packages: hide the whole answer as soon as one of them
                    // is hidden, otherwise the caller still learns a name for a uid it must not see.
                    for (name in names) {
                        val targetApp = (name as? String)?.removePrefix(SHARED_UID_PREFIX) ?: continue
                        applyPackageHidingLambda(
                            methodName,
                            hookData,
                            { callingUid },
                            { targetApp },
                            ::getPackagesForUidLocal,
                        ) { null }
                        if (hookData.result == null) return@hookAfter
                    }
                }

                hookAfter(clazz, "getNamesForUids") { methodName, frame, hookData ->
                    val uids = frame.getArgument(1) as? IntArray ?: return@hookAfter

                    @Suppress("UNCHECKED_CAST")
                    val names = hookData.result as? Array<String?> ?: return@hookAfter
                    if (names.isEmpty()) return@hookAfter

                    val callingUid = Binder.getCallingUid()
                    var changed = false

                    for (index in uids.indices) {
                        if (index >= names.size) break
                        val targetUid = uids[index]
                        val name = names[index]?.takeIf { it.isNotEmpty() } ?: continue
                        if (shouldSkip(callingUid, targetUid)) continue

                        val targetApp = name.removePrefix(SHARED_UID_PREFIX)
                        applyPackageHidingLambda(
                            methodName,
                            hookData,
                            { callingUid },
                            { targetApp },
                            ::getPackagesForUidLocal,
                        ) { null }
                        // a hidden entry becomes indistinguishable from an unknown uid
                        if (hookData.result == null) {
                            names[index] = null
                            changed = true
                            hookData.result = names
                        }
                    }

                    if (changed) hookData.result = names
                }
            }
        }
    }

    private fun shouldSkip(callingUid: Int, targetUid: Int) =
        callingUid < ORDINARY_UID_START ||
                targetUid < ORDINARY_UID_START ||
                callingUid == targetUid // an app must always be able to resolve its own uid

    private companion object {
        const val ORDINARY_UID_START = 10_000
        const val SHARED_UID_PREFIX = "shared:"
        const val IPACKAGE_MANAGER_BASE_CLASS = "com.android.server.pm.IPackageManagerBase"

        val UID_QUERY_CLASSES = arrayOf(
            COMPUTER_ENGINE_CLASS,            // in-process callers
            PMS_IPACKAGE_MANAGER_IMPL_CLASS,  // application -> binder (`package` service)
            IPACKAGE_MANAGER_BASE_CLASS,      // where the A14+ implementations actually live
        )
    }
}
