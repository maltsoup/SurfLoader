package dev.surfloader.manager.utils

import android.content.pm.PackageInfo
import android.os.Build
import java.io.Serializable

/**
 * Subway Surfers version, taken either from the installed companion package or
 * from the latest stock APK metadata. Versions are dotted numbers ("3.73.1").
 */
data class SubwayVersion(
    val name: String,
    val code: Long = 0L,
) : Serializable, Comparable<SubwayVersion> {

    override fun compareTo(other: SubwayVersion): Int = compareNames(name, other.name)

    override fun toString(): String = name

    companion object {
        /** Compares dotted numeric version names. Returns 0 for equal names. */
        fun compareNames(left: String?, right: String?): Int {
            val a = normalize(left)
            val b = normalize(right)
            if (a.equals(b, ignoreCase = true)) return 0
            if (a.isEmpty()) return -1
            if (b.isEmpty()) return 1

            val aParts = a.split('.')
            val bParts = b.split('.')
            for (index in 0 until maxOf(aParts.size, bParts.size)) {
                val x = numericPrefix(aParts.getOrNull(index))
                val y = numericPrefix(bParts.getOrNull(index))
                if (x != y) return x.compareTo(y)
            }
            return a.compareTo(b, ignoreCase = true)
        }

        fun namesEqual(left: String?, right: String?): Boolean =
            compareNames(left, right) == 0

        fun fromPackageInfo(info: PackageInfo?): SubwayVersion? {
            if (info == null) return null
            val versionName = info.versionName ?: return null
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            return SubwayVersion(versionName, versionCode)
        }

        private fun normalize(value: String?): String =
            (value ?: "").trim().removePrefix("v").removePrefix("V")

        private fun numericPrefix(part: String?): Long =
            part?.takeWhile { it.isDigit() }?.toLongOrNull() ?: 0L
    }
}
