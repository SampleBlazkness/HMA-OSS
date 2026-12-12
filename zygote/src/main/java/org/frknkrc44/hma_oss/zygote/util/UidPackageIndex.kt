package org.frknkrc44.hma_oss.zygote.util

import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import java.io.File

/**
 * Deterministic uid <-> package name map, read from /data/system/packages.list.
 *
 * Every hook in this module runs inside PackageManagerService / PermissionManagerService.
 * Resolving a package name by calling back into those services (getPackagesForUid) re-enters the
 * very code that is being filtered, so the answer depends on the caller identity that the nested
 * call happens to carry and on the caller-package cache. That made the uid filters disagree with
 * the package filters for a few seconds at a time, which detectors read as "an app is hidden".
 *
 * The file is written by the system itself on install/uninstall, so reading it keeps the decision
 * independent from any state this module is filtering.
 */
object UidPackageIndex {
    private const val TAG = "HMA-UidPackageIndex"
    private const val LIST_PATH = "/data/system/packages.list"

    @Volatile
    private var byUid: Map<Int, List<String>> = emptyMap()

    private var stampMtime = -1L
    private var stampSize = -1L

    /**
     * The list is rewritten in place on every install/uninstall. Keying the cache on mtime alone
     * keeps a stale uid map when two rewrites land in the same second (uid reuse), so the size is
     * part of the key as well.
     */
    @Synchronized
    private fun refresh() {
        val file = File(LIST_PATH)
        val mtime = file.lastModified()
        val size = file.length()

        if (mtime == stampMtime && size == stampSize && byUid.isNotEmpty()) return

        val map = HashMap<Int, MutableList<String>>()

        try {
            file.bufferedReader().useLines { lines ->
                for (line in lines) {
                    // <package> <uid> <debuggable> <dataDir> ...
                    val firstSpace = line.indexOf(' ')
                    if (firstSpace <= 0) continue

                    val secondSpace = line.indexOf(' ', firstSpace + 1)
                    val uidText = if (secondSpace < 0) {
                        line.substring(firstSpace + 1)
                    } else {
                        line.substring(firstSpace + 1, secondSpace)
                    }

                    val uid = uidText.toIntOrNull() ?: continue
                    map.getOrPut(uid) { ArrayList(2) }.add(line.substring(0, firstSpace))
                }
            }
        } catch (t: Throwable) {
            logE(TAG, t) { "Cannot read $LIST_PATH" }
            return
        }

        byUid = map
        stampMtime = mtime
        stampSize = size
    }

    fun packages(uid: Int): List<String> {
        refresh()
        return byUid[uid] ?: emptyList()
    }
}
