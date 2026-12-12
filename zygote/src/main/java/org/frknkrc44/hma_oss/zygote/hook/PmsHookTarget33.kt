package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import com.v7878.unsafe.Reflection.getDeclaredMethod
import icu.nullptr.hidemyapplist.common.OSUtils
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook.classLoader
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.firstOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.lastOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.binderLocalScope
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getPackageNameFromPackageSettings
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.APPS_FILTER_IMPL_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_CLASS
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.UidPackageIndex
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_ENGINE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.IPACKAGE_MANAGER_BASE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PACKAGE_MANAGER_INTERNAL_BASE_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PERMISSION_MANAGER_SERVICE_CLASS
import java.lang.reflect.Method

@SuppressLint("PrivateApi")
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
open class PmsHookTarget33 : PmsHookTargetBase() {
    override val TAG = "PmsHookTarget33"

    protected open val getPackagesForUidMethod: Method by lazy {
        getDeclaredMethod(
            classLoader.loadClass(COMPUTER_CLASS),
            "getPackagesForUid",
            Int::class.java,
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        hooker.apply {
            // Samsung related fix
            if (OSUtils.isSamsung()) {
                hookAfter(
                    COMPUTER_ENGINE_CLASS,
                    "generatePackageInfo",
                ) { methodName, frame, hookData ->
                    applyPackageHiding(
                        methodName,
                        hookData,
                        { Binder.getCallingUid() },
                        { getPackageNameFromPackageSettings(frame.getArgument(1)) },
                        ::getPackagesForUidLocal,
                        null,
                    )
                }
            } else {
                hookBefore(
                    COMPUTER_ENGINE_CLASS,
                    "addPackageHoldingPermissions",
                ) { methodName, frame, hookData ->
                    applyPackageHiding(
                        methodName,
                        hookData,
                        { Binder.getCallingUid() },
                        { getPackageNameFromPackageSettings(frame.getArgument(2)) },
                        ::getPackagesForUidLocal,
                        null,
                    )
                }
            }

            hookAfter(
                COMPUTER_ENGINE_CLASS,
                "getPackageInfoInternal",
            ) { methodName, frame, hookData ->
                val args = frame.dumpArgs()

                applyPackageHiding(
                    methodName,
                    hookData,
                    { args.firstOrNullWithType() },
                    { args.firstOrNullWithType() },
                    ::getPackagesForUidLocal,
                    null,
                )
            }

            hookAfter(
                COMPUTER_ENGINE_CLASS,
                "getApplicationInfoInternal",
            ) { methodName, frame, hookData ->
                val args = frame.dumpArgs()

                applyPackageHiding(
                    methodName,
                    hookData,
                    { args.firstOrNullWithType() },
                    { args.firstOrNullWithType() },
                    ::getPackagesForUidLocal,
                    null,
                )
            }

            hookBefore(
                APPS_FILTER_IMPL_CLASS,
                "shouldFilterApplication",
            ) { methodName, frame, hookData ->
                applyPackageHiding(
                    methodName,
                    hookData,
                    { frame.getArgument(2) as? Int },
                    { getPackageNameFromPackageSettings(frame.getArgument(4)) },
                    {
                        getPackagesForUidCE(frame.getArgument(1) /* CE */, it)
                    },
                    true,
                )
            }

            for (clazz in CHECK_UID_PERMISSION_CLASSES) {
                hookBefore(clazz, "checkUidPermission") { methodName, frame, hookData ->
                    val uid = frame.dumpArgs().lastOrNullWithType<Int>() ?: return@hookBefore

                    if (isUidQueryHidden(methodName, uid)) {
                        hookData.result = PackageManager.PERMISSION_DENIED
                    }
                }
            }

            loadUidReverseLookupHooks()
        }
    }

    /**
     * UID -> package name reverse lookups leak the package name of an app that the package
     * filters hide, so they are filtered the same way. This is the part the standalone uidhide
     * module did and upstream still lacks: it only filters `getNamesForUids` on
     * `package_native`, while an app asks the `package` service.
     *
     * The same method can be reached through several class names, and BulkHooker now refuses to
     * hook one executable twice, so every candidate class is safe to list here.
     */
    private fun loadUidReverseLookupHooks() {
        hooker.apply {
            for (clazz in UID_QUERY_CLASSES) {
                hookBefore(clazz, "getNameForUid", 1) { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore

                    if (isUidQueryHidden(methodName, targetUid)) {
                        hookData.result = null
                    }
                }

                hookBefore(clazz, "getPackagesForUid", 1) { methodName, frame, hookData ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore

                    if (isUidQueryHidden(methodName, targetUid)) {
                        hookData.result = null
                    }
                }

                hookAfter(clazz, "getNamesForUids", 1) { methodName, frame, hookData ->
                    val uids = frame.getArgument(1) as? IntArray ?: return@hookAfter
                    val names = hookData.result as? Array<Any?> ?: return@hookAfter

                    var changed = false

                    for (index in uids.indices) {
                        if (index >= names.size) break
                        if (names[index] == null) continue
                        if (!isUidQueryHidden(methodName, uids[index])) continue

                        names[index] = null
                        changed = true
                    }

                    if (changed) {
                        hookData.result = names
                    }
                }
            }
        }
    }

    /**
     * True when the packages of [targetUid] must stay hidden from whoever is asking through
     * [methodName].
     *
     * Both sides are resolved from `packages.list` instead of the package service: calling back
     * into `getPackagesForUid` from here re-enters the hook that is asking, and the nested call
     * answers with whatever caller identity it happens to carry. That made this decision flip for
     * a few seconds at a time, which a detector reads as "an app is hidden sometimes".
     */
    private fun isUidQueryHidden(methodName: String, targetUid: Int): Boolean {
        val callingUid = Binder.getCallingUid()

        // system, root and every other non-app caller keeps the real answer
        if (callingUid < ORDINARY_UID_START) return false
        if (targetUid < ORDINARY_UID_START) return false
        // an app must always be able to resolve its own uid
        if (targetUid == callingUid) return false

        val callingApps = UidPackageIndex.packages(callingUid)
        if (callingApps.isEmpty()) return false

        for (targetApp in UidPackageIndex.packages(targetUid)) {
            if (dataHolder.shouldHideFromUid(callingUid, targetApp) == true) {
                service.increasePMFilterCount(callingUid)
                logD(TAG) { "@$methodName caller cache: $callingUid => $targetUid ($targetApp)" }
                return true
            }

            val caller = callingApps.firstOrNull { service.shouldHide(it, targetApp) }

            if (caller != null) {
                dataHolder.putShouldHideUidCache(callingUid, caller, targetApp)
                service.increasePMFilterCount(caller)
                logD(TAG) { "@$methodName uid query: $caller => $targetUid ($targetApp)" }
                return true
            }
        }

        return false
    }

    private companion object {
        const val ORDINARY_UID_START = 10_000

        val UID_QUERY_CLASSES = arrayOf(
            COMPUTER_ENGINE_CLASS,
            IPACKAGE_MANAGER_BASE_CLASS,
            PACKAGE_MANAGER_INTERNAL_BASE_CLASS,
        )

        val CHECK_UID_PERMISSION_CLASSES = arrayOf(
            IPACKAGE_MANAGER_BASE_CLASS,
            COMPUTER_ENGINE_CLASS,
            PERMISSION_MANAGER_SERVICE_CLASS,
        )
    }

    @Suppress("UNCHECKED_CAST")
    protected fun getPackagesForUidCE(ce: Any?, uid: Int) = binderLocalScope {
        getPackagesForUidMethod.invoke(ce, uid) as? Array<String>
    }
}
