package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import com.v7878.unsafe.Reflection.getDeclaredMethod
import icu.nullptr.hidemyapplist.common.OSUtils
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.firstOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.lastOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.binderLocalScope
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getPackageNameFromPackageSettings
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getPackagesForUidLocal
import org.frknkrc44.hma_oss.zygote.util.UidPackageIndex
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.APPS_FILTER_IMPL_CLASS
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.COMPUTER_CLASS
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
            SystemServerHook.classLoader!!.loadClass(COMPUTER_CLASS),
            "getPackagesForUid",
            Int::class.java,
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG) { "Load hook" }

        hooker.apply {
            // Samsung related fix
            if (OSUtils.isSamsung()) {
                hookAfter(
                    COMPUTER_ENGINE_CLASS,
                    "generatePackageInfo",
                ) { methodName, frame, returnValue ->
                    applyPackageHiding(
                        methodName,
                        returnValue,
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
                ) { methodName, frame, returnValue ->
                    applyPackageHiding(
                        methodName,
                        returnValue,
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
            ) { methodName, frame, returnValue ->
                val args = frame.dumpArgs()

                applyPackageHiding(
                    methodName,
                    returnValue,
                    { args.firstOrNullWithType() },
                    { args.firstOrNullWithType() },
                    ::getPackagesForUidLocal,
                    null,
                )
            }

            hookAfter(
                COMPUTER_ENGINE_CLASS,
                "getApplicationInfoInternal",
            ) { methodName, frame, returnValue ->
                val args = frame.dumpArgs()

                applyPackageHiding(
                    methodName,
                    returnValue,
                    { args.firstOrNullWithType() },
                    { args.firstOrNullWithType() },
                    ::getPackagesForUidLocal,
                    null,
                )
            }

            hookBefore(
                APPS_FILTER_IMPL_CLASS,
                "shouldFilterApplication",
            ) { methodName, frame, returnValue ->
                applyPackageHiding(
                    methodName,
                    returnValue,
                    { frame.getArgument(2) as? Int },
                    { getPackageNameFromPackageSettings(frame.getArgument(4)) },
                    { _, it ->
                        binderLocalScope {
                            getPackagesForUidMethod.invoke(frame.getArgument(1), it) as? Array<String>
                        }
                    },
                    true,
                )
            }

            // checkUidPermission is the only uid-scoped surface that is not a package query: a
            // caller that cannot resolve a uid still learns from it which permissions that uid
            // holds, while getPackagesForUid reports nothing. That pair ("uid has a permission,
            // uid has no package") is what detectors report as a hidden app, so it is filtered
            // wherever it can be answered:
            //  - IPackageManagerBase is the AIDL implementation, so app -> binder calls land here
            //    (on Android 14+ ComputerEngine is a snapshot class whose parent is Object, it is
            //    not on the binder path at all),
            //  - ComputerEngine answers in-process callers,
            //  - PermissionManagerService has an (userId, permName, uid) overload, so the uid is
            //    the last int argument, not the first one.
            for (clazz in CHECK_UID_PERMISSION_CLASSES) {
                hookBefore(clazz, "checkUidPermission") { methodName, frame, returnValue ->
                    val uid = frame.dumpArgs().lastOrNullWithType<Int>() ?: return@hookBefore

                    if (isUidQueryHidden(methodName, uid)) {
                        returnValue.result = PackageManager.PERMISSION_DENIED
                    }
                }
            }

            loadUidReverseLookupHooks()
        }
    }

    private fun loadUidReverseLookupHooks() {
        hooker.apply {
            // UID -> package name reverse lookups leak the package name of a hidden app, so
            // they are filtered here like every other package manager query. The same methods
            // exist on the binder side (ComputerEngine / IPackageManagerBase) and on the
            // in-process side (PackageManagerInternalBase, used by other system services),
            // so every candidate class is hooked. BulkHooker skips a method that was already
            // hooked, so nothing is hooked twice.
            for (clazz in UID_QUERY_CLASSES) {
                hookBefore(clazz, "getNameForUid", 1) { methodName, frame, returnValue ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore

                    if (isUidQueryHidden(methodName, targetUid)) {
                        returnValue.result = null
                    }
                }

                hookBefore(clazz, "getPackagesForUid", 1) { methodName, frame, returnValue ->
                    val targetUid = frame.getArgument(1) as? Int ?: return@hookBefore

                    if (isUidQueryHidden(methodName, targetUid)) {
                        returnValue.result = null
                    }
                }

                hookAfter(clazz, "getNamesForUids", 1) { methodName, frame, returnValue ->
                    val uids = frame.getArgument(1) as? IntArray ?: return@hookAfter
                    val names = returnValue.result as? Array<Any?> ?: return@hookAfter

                    var changed = false

                    for (index in uids.indices) {
                        if (index >= names.size) break

                        if (names[index] != null && isUidQueryHidden(methodName, uids[index])) {
                            names[index] = null
                            changed = true
                        }
                    }

                    if (changed) returnValue.result = names
                }
            }
        }
    }

    /**
     * True when the packages of [targetUid] must stay hidden from the caller that is asking
     * through [methodName].
     *
     * Both sides are resolved from packages.list instead of the package service. Calling back into
     * getPackagesForUid from here re-enters the very hook that is asking, and the answer of that
     * nested call depends on the caller identity it happens to carry and on the caller-package
     * cache, which made this decision flip for a few seconds at a time.
     */
    private fun isUidQueryHidden(methodName: String, targetUid: Int): Boolean {
        val callingUid = Binder.getCallingUid()

        // System, root and every other non-app caller keeps the real answer.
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
}
