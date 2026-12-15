package com.personal.ironfocus

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import java.time.LocalDate
import java.time.LocalTime

class PrefsManager(context: Context) {

    private val appContext: Context = context.applicationContext
    val prefs: SharedPreferences =
        appContext.getSharedPreferences("ironfocus_apex_v3", Context.MODE_PRIVATE)

    companion object {
        val DEFAULT_BLOCKED = setOf(
            "com.instagram.android",
            "com.google.android.youtube",
            "com.zhiliaoapp.musically",
            "com.snapchat.android",
            "com.facebook.katana",
            "com.twitter.android",
            "com.reddit.frontpage"
        )

        val DEFAULT_BLOCKED_DOMAINS = setOf(
            "instagram.com",
            "youtube.com/shorts",
            "m.youtube.com/shorts",
            "tiktok.com",
            "reddit.com",
            "x.com",
            "twitter.com",
            "facebook.com/reel",
            "snapchat.com"
        )

        val BROWSER_URL_IDS = mapOf(
            "com.android.chrome" to "url_bar",
            "com.chrome.beta" to "url_bar",
            "com.chrome.dev" to "url_bar",
            "com.brave.browser" to "url_bar",
            "com.microsoft.emmx" to "url_bar",
            "com.opera.browser" to "url_field",
            "com.opera.mini.native" to "url_field",
            "com.sec.android.app.sbrowser" to "location_bar_edit_text",
            "org.mozilla.firefox" to "mozac_browser_toolbar_url_view",
            "com.duckduckgo.mobile.android" to "omnibarTextInput",
            "com.kiwibrowser.browser" to "url_bar",
            "com.vivaldi.browser" to "url_bar"
        )

        val STRICT_GUARD_PACKAGES = setOf(
            "com.android.settings",
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.securitycenter",
            "com.samsung.android.lool",
            "com.oplus.safecenter",
            "com.coloros.safecenter",
            "com.iqoo.secure",
            "com.vivo.permissionmanager"
        )

        // Safe essential apps never locked during Nuclear Allowlist Sprint
        val CORE_SAFE_PREFIXES = listOf(
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.contacts",
            "com.google.android.contacts",
            "com.android.emergency",
            "com.android.systemui",
            "com.android.calculator2",
            "com.google.android.calculator"
        )
    }

    fun getCurrentBootCount(): Int {
        return try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Checks wall clock against monotonic elapsedRealtime to catch Date/Time tampering.
     * Returns true if a suspicious manual clock jump (>3 min drift within same boot) is detected.
     */
    fun checkAndRecordClockIntegrity(): Boolean {
        val nowWall = System.currentTimeMillis()
        val nowMono = SystemClock.elapsedRealtime()
        val bootCount = getCurrentBootCount()

        val savedBoot = prefs.getInt("clk_boot", -1)
        val savedWall = prefs.getLong("clk_wall", 0L)
        val savedMono = prefs.getLong("clk_mono", 0L)

        var tampered = false
        if (savedBoot == bootCount && savedWall > 0L && nowMono >= savedMono) {
            val expectedWall = savedWall + (nowMono - savedMono)
            val driftMs = kotlin.math.abs(nowWall - expectedWall)
            // Ignore tiny NTP corrections (<3 min); flag manual clock manipulation
            if (driftMs > 180_000L) {
                tampered = true
            }
        }

        prefs.edit()
            .putInt("clk_boot", bootCount)
            .putLong("clk_wall", nowWall)
            .putLong("clk_mono", nowMono)
            .apply()

        if (tampered && isStrictLockMode()) {
            triggerClockTamperPenalty()
        }
        return tampered
    }

    fun triggerClockTamperPenalty() {
        val untilMono = SystemClock.elapsedRealtime() + 30 * 60_000L
        prefs.edit()
            .putInt("tamper_boot", getCurrentBootCount())
            .putLong("tamper_until_mono", untilMono)
            .apply()
    }

    fun getClockTamperRemainingSec(): Int {
        val savedBoot = prefs.getInt("tamper_boot", -1)
        if (savedBoot != getCurrentBootCount()) return 0
        val until = prefs.getLong("tamper_until_mono", 0L)
        val rem = until - SystemClock.elapsedRealtime()
        return if (rem > 0L) (rem / 1000L).toInt() else 0
    }

    private fun ensureToday() {
        checkAndRecordClockIntegrity()
        val today = LocalDate.now().toString()
        val storedDate = prefs.getString("stats_date", "")
        if (storedDate != today) {
            // Do not allow clock-tamper penalty state to wipe today's counters
            if (getClockTamperRemainingSec() > 0) return

            if (!storedDate.isNullOrEmpty()) {
                evaluateAdaptiveRatchet()
            }
            val editor = prefs.edit()
            prefs.all.keys
                .filter { it.startsWith("opens_") || it.startsWith("secs_") || it.startsWith("zombies_") }
                .forEach { editor.remove(it) }
            editor.putString("stats_date", today)
            editor.apply()
        }
    }

    private fun evaluateAdaptiveRatchet() {
        if (!isAdaptiveRatchetEnabled()) return
        val usedSec = prefs.all
            .filterKeys { it.startsWith("secs_") }
            .values
            .sumOf { (it as? Int) ?: 0 }
        val budgetSec = getDailyBudgetMinutes() * 60
        if (usedSec <= budgetSec) {
            val streak = prefs.getInt("clean_day_streak", 0) + 1
            if (streak >= 3) {
                val newBudget = (getDailyBudgetMinutes() - 2).coerceAtLeast(10)
                setDailyBudgetMinutes(newBudget)
                prefs.edit().putInt("clean_day_streak", 0).apply()
            } else {
                prefs.edit().putInt("clean_day_streak", streak).apply()
            }
        } else {
            prefs.edit().putInt("clean_day_streak", 0).apply()
        }
    }

    fun getCleanDayStreak(): Int = prefs.getInt("clean_day_streak", 0)

    fun getBlockedPackages(): Set<String> {
        if (!prefs.contains("blocked_packages")) {
            prefs.edit().putStringSet("blocked_packages", DEFAULT_BLOCKED).apply()
            return DEFAULT_BLOCKED
        }
        return prefs.getStringSet("blocked_packages", emptySet())?.toSet() ?: emptySet()
    }

    fun setBlockedPackages(packages: Set<String>) {
        prefs.edit().putStringSet("blocked_packages", packages.toSet()).apply()
    }

    fun getBlockedDomains(): Set<String> {
        if (!prefs.contains("blocked_domains")) {
            prefs.edit().putStringSet("blocked_domains", DEFAULT_BLOCKED_DOMAINS).apply()
            return DEFAULT_BLOCKED_DOMAINS
        }
        return prefs.getStringSet("blocked_domains", emptySet())?.toSet() ?: emptySet()
    }

    fun setBlockedDomains(domains: Set<String>) {
        prefs.edit().putStringSet("blocked_domains", domains.toSet()).apply()
    }

    fun getReplacementAppPackage(): String? = prefs.getString("replacement_pkg", null)
    fun setReplacementAppPackage(pkg: String?) {
        prefs.edit().putString("replacement_pkg", pkg).apply()
    }

    fun getSprintAllowlistPackages(): Set<String> {
        return prefs.getStringSet("sprint_allowlist", emptySet())?.toSet() ?: emptySet()
    }

    fun setSprintAllowlistPackages(pkgs: Set<String>) {
        prefs.edit().putStringSet("sprint_allowlist", pkgs.toSet()).apply()
    }

    fun startNuclearSprint(minutes: Int) {
        val untilMono = SystemClock.elapsedRealtime() + minutes * 60_000L
        prefs.edit()
            .putInt("sprint_boot", getCurrentBootCount())
            .putLong("sprint_until_mono", untilMono)
            .apply()
        IronDeviceAdminReceiver.setBlockedPackagesSuspended(appContext, getBlockedPackages(), true)
    }

    fun clearNuclearSprint() {
        prefs.edit().putLong("sprint_until_mono", 0L).apply()
        IronDeviceAdminReceiver.setBlockedPackagesSuspended(appContext, getBlockedPackages(), false)
    }

    fun getNuclearSprintRemainingSec(): Int {
        if (prefs.getInt("sprint_boot", -1) != getCurrentBootCount()) return 0
        val rem = prefs.getLong("sprint_until_mono", 0L) - SystemClock.elapsedRealtime()
        if (rem <= 0L) {
            if (prefs.getLong("sprint_until_mono", 0L) > 0L) {
                clearNuclearSprint()
            }
            return 0
        }
        return (rem / 1000L).toInt()
    }

    fun getHomeLauncherPackages(): Set<String> {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            appContext.packageManager
                .queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo.packageName }
                .toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun getBaseDelaySeconds(): Int = prefs.getInt("base_delay_sec", 15)
    fun setBaseDelaySeconds(sec: Int) = prefs.edit().putInt("base_delay_sec", sec).apply()

    fun getMaxOpensPerDay(): Int = prefs.getInt("max_opens_day", 5)
    fun setMaxOpensPerDay(opens: Int) = prefs.edit().putInt("max_opens_day", opens).apply()

    fun getMaxSessionMinutes(): Int = prefs.getInt("max_session_min", 5)
    fun setMaxSessionMinutes(min: Int) = prefs.edit().putInt("max_session_min", min).apply()

    fun getCooldownMinutes(): Int = prefs.getInt("cooldown_min", 10)
    fun setCooldownMinutes(min: Int) = prefs.edit().putInt("cooldown_min", min).apply()

    fun getDailyBudgetMinutes(): Int = prefs.getInt("daily_budget_min", 25)
    fun setDailyBudgetMinutes(min: Int) = prefs.edit().putInt("daily_budget_min", min).apply()

    fun isNightLockEnabled(): Boolean = prefs.getBoolean("night_lock_enabled", true)
    fun setNightLockEnabled(enabled: Boolean) = prefs.edit().putBoolean("night_lock_enabled", enabled).apply()

    fun getNightStartHour(): Int = prefs.getInt("night_start_hour", 22)
    fun setNightStartHour(hour: Int) = prefs.edit().putInt("night_start_hour", ((hour % 24) + 24) % 24).apply()

    fun getNightEndHour(): Int = prefs.getInt("night_end_hour", 7)
    fun setNightEndHour(hour: Int) = prefs.edit().putInt("night_end_hour", ((hour % 24) + 24) % 24).apply()

    fun isBlockShortForm(): Boolean = prefs.getBoolean("block_short_form", true)
    fun setBlockShortForm(enabled: Boolean) = prefs.edit().putBoolean("block_short_form", enabled).apply()

    fun isBrowserGuardEnabled(): Boolean = prefs.getBoolean("browser_guard_enabled", true)
    fun setBrowserGuardEnabled(enabled: Boolean) = prefs.edit().putBoolean("browser_guard_enabled", enabled).apply()

    fun isZombieDetectorEnabled(): Boolean = prefs.getBoolean("zombie_detector_enabled", true)
    fun setZombieDetectorEnabled(enabled: Boolean) = prefs.edit().putBoolean("zombie_detector_enabled", enabled).apply()

    fun isAdaptiveRatchetEnabled(): Boolean = prefs.getBoolean("adaptive_ratchet_enabled", true)
    fun setAdaptiveRatchetEnabled(enabled: Boolean) = prefs.edit().putBoolean("adaptive_ratchet_enabled", enabled).apply()

    fun isStrictLockMode(): Boolean = prefs.getBoolean("strict_lock_mode", false)
    fun setStrictLockMode(enabled: Boolean) {
        prefs.edit().putBoolean("strict_lock_mode", enabled).apply()
        IronDeviceAdminReceiver.syncDeviceOwnerHardening(appContext, enabled)
    }

    fun isNightLockoutNow(): Boolean {
        if (!isNightLockEnabled()) return false
        val nowHour = LocalTime.now().hour
        val start = getNightStartHour()
        val end = getNightEndHour()
        return if (start > end) {
            nowHour >= start || nowHour < end
        } else if (start < end) {
            nowHour in start until end
        } else {
            false
        }
    }

    fun getOpensToday(pkg: String): Int {
        ensureToday()
        return prefs.getInt("opens_$pkg", 0)
    }

    fun incrementOpensToday(pkg: String) {
        ensureToday()
        prefs.edit().putInt("opens_$pkg", getOpensToday(pkg) + 1).apply()
    }

    fun getSecondsToday(pkg: String): Int {
        ensureToday()
        return prefs.getInt("secs_$pkg", 0)
    }

    fun addSecondsToday(pkg: String, deltaSec: Int) {
        if (deltaSec <= 0) return
        ensureToday()
        prefs.edit().putInt("secs_$pkg", getSecondsToday(pkg) + deltaSec).apply()
    }

    fun getTotalSecondsToday(): Int {
        ensureToday()
        return prefs.all
            .filterKeys { it.startsWith("secs_") }
            .values
            .sumOf { (it as? Int) ?: 0 }
    }

    fun getZombieTriggersToday(): Int {
        ensureToday()
        return prefs.getInt("zombies_total", 0)
    }

    fun incrementZombieTriggersToday() {
        ensureToday()
        prefs.edit().putInt("zombies_total", getZombieTriggersToday() + 1).apply()
    }

    /**
     * Monotonic cooldown (immune to manual clock forwarding within the same boot).
     */
    fun recordSessionEndMonotonic(pkg: String) {
        prefs.edit()
            .putInt("cd_boot_$pkg", getCurrentBootCount())
            .putLong("cd_mono_$pkg", SystemClock.elapsedRealtime())
            .apply()
    }

    fun getCooldownRemainingSec(pkg: String): Int {
        val cooldownMs = getCooldownMinutes() * 60_000L
        if (cooldownMs <= 0L) return 0
        if (prefs.getInt("cd_boot_$pkg", -1) != getCurrentBootCount()) return 0
        val lastMono = prefs.getLong("cd_mono_$pkg", 0L)
        if (lastMono <= 0L) return 0
        val elapsed = SystemClock.elapsedRealtime() - lastMono
        return if (elapsed in 0 until cooldownMs) {
            ((cooldownMs - elapsed) / 1000L).toInt().coerceAtLeast(1)
        } else {
            0
        }
    }

    fun getRecentRelapseEma(): Double = prefs.getFloat("relapse_ema", 0.5f).toDouble()
    fun updateRecentRelapseEma(relapsed: Boolean) {
        val prev = getRecentRelapseEma()
        val next = 0.75 * prev + 0.25 * (if (relapsed) 1.0 else 0.0)
        prefs.edit().putFloat("relapse_ema", next.toFloat()).apply()
    }
}
