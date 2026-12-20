package dev.surfloader.manager.domain.manager

import android.content.Context
import androidx.annotation.StringRes
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.base.BasePreferenceManager
import java.util.concurrent.TimeUnit

/**
 * Persistent manager settings. Forked from Revenge Manager's preference
 * manager; Discord-specific knobs were replaced with SurfLoader's.
 */
class PreferenceManager(context: Context) :
    BasePreferenceManager(context.getSharedPreferences("prefs", Context.MODE_PRIVATE)) {

    /** Package ID of the patched companion app. */
    var packageName by stringPreference("package_name", BuildConfig.MODDED_APP_PACKAGE_NAME)

    var isDeveloper by booleanPreference("is_developer", false)

    var autoClearCache by booleanPreference("auto_clear_cache", true)

    var theme by enumPreference("theme", Theme.SYSTEM)

    var monet by booleanPreference("monet", false)

    var updateDuration by enumPreference("update_duration", UpdateCheckerDuration.DAILY)

    var installMethod by enumPreference("install_method", InstallMethod.DEFAULT)

    var logsAlternateBackground by booleanPreference("logs_alternate_bg", true)

    var logsLineWrap by booleanPreference("logs_line_wrap", false)

    var allowDowngrade by booleanPreference("allow_downgrade", false)

    var hasAskedForBatteryOpt by booleanPreference("has_asked_for_battery_opt", false)

    // Cached stock APK metadata (kept in sync by StockCache).
    var stockVersionName by stringPreference("stock_version_name", "")
    var stockVersionCode by stringPreference("stock_version_code", "")
    var stockSource by stringPreference("stock_source", "")

    // Last successful patch metadata (shown on the home screen).
    var patchedVersionName by stringPreference("patched_version_name", "")
    var patchedVersionCode by stringPreference("patched_version_code", "")
    var signingFingerprint by stringPreference("signing_fingerprint", "")
}

enum class Theme(@StringRes val labelRes: Int) {
    SYSTEM(R.string.theme_system),
    LIGHT(R.string.theme_light),
    DARK(R.string.theme_dark)
}

enum class UpdateCheckerDuration(@StringRes val labelRes: Int, val time: Long, val unit: TimeUnit) {
    DISABLED(R.string.duration_disabled, 0, TimeUnit.SECONDS),
    QUARTERLY(R.string.duration_fifteen_min, 15, TimeUnit.MINUTES),
    HALF_HOUR(R.string.duration_half_hour, 30, TimeUnit.MINUTES),
    HOURLY(R.string.duration_hourly, 1, TimeUnit.HOURS),
    BIHOURLY(R.string.duration_bihourly, 2, TimeUnit.HOURS),
    TWICE_DAILY(R.string.duration_twice_daily, 12, TimeUnit.HOURS),
    DAILY(R.string.duration_daily, 1, TimeUnit.DAYS),
    WEEKLY(R.string.duration_weekly, 7, TimeUnit.DAYS)
}

enum class InstallMethod(@StringRes val labelRes: Int) {
    DEFAULT(R.string.default_installer),
    SHIZUKU(R.string.shizuku_installer)
}
