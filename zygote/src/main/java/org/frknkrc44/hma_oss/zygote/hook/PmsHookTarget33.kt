package org.frknkrc44.hma_oss.zygote.hook

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import com.v7878.unsafe.Reflection.getDeclaredMethod
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.common.OSUtils
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.firstOrNullWithType
import org.frknkrc44.hma_oss.zygote.util.CollectionUtils.firstWithType
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.binderLocalScope
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getPackageNameFromPackageSettings
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getPackagesForUidLocal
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

            hookBefore(
                arrayOf(COMPUTER_ENGINE_CLASS, PERMISSION_MANAGER_SERVICE_CLASS),
                arrayOf("checkUidPermission"),
            ) { methodName, frame, returnValue ->
                val uid = frame.dumpArgs().firstWithType<Int>()

                applyPackageHiding(
                    methodName,
                    returnValue,
                    { Binder.getCallingUid() },
                    { getPackagesForUidLocal(pms, uid).firstOrNull() },
                    ::getPackagesForUidLocal,
                    PackageManager.PERMISSION_DENIED
                )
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

    private fun isUidQueryHidden(methodName: String, targetUid: Int): Boolean {
        val callingUid = Binder.getCallingUid()

        if (callingUid == Constants.UID_SYSTEM) return false
        if (targetUid < ORDINARY_UID_START) return false
        // an app must always be able to resolve its own uid
        if (targetUid == callingUid) return false
        // getPackagesForUidLocal() re-enters the hooked getPackagesForUid()
        if (uidQueryGuard.get() == true) return false

        uidQueryGuard.set(true)

        try {
            val targetApp = getPackagesForUidLocal(pms, targetUid).firstOrNull() ?: return false

            val isHidden = if (dataHolder.shouldHideFromUid(callingUid, targetApp) == true) {
                service.increasePMFilterCount(callingUid)
                true
            } else {
                val caller = getPackagesForUidLocal(pms, callingUid)
                    .firstOrNull { service.shouldHide(it, targetApp) }

                if (caller != null) {
                    dataHolder.putShouldHideUidCache(callingUid, caller, targetApp)
                    service.increasePMFilterCount(caller)
                }

                caller != null
            }

            if (isHidden) logD(TAG) { "@$methodName uid query: $callingUid => $targetUid ($targetApp)" }

            return isHidden
        } finally {
            uidQueryGuard.set(false)
        }
    }

    private companion object {
        const val ORDINARY_UID_START = 10_000

        val UID_QUERY_CLASSES = arrayOf(
            COMPUTER_ENGINE_CLASS,
            IPACKAGE_MANAGER_BASE_CLASS,
            PACKAGE_MANAGER_INTERNAL_BASE_CLASS,
        )

        val uidQueryGuard = ThreadLocal<Boolean>()
    }
}
