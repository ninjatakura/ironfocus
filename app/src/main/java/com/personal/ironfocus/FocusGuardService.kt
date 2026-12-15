package com.personal.ironfocus

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.ActionMode
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import java.security.SecureRandom
import kotlin.math.roundToInt

class FocusGuardService : AccessibilityService() {

    private lateinit var prefs: PrefsManager
    private lateinit var ml: OnDeviceMlEngine
    private lateinit var windowManager: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val rnd = SecureRandom()

    private var overlayView: View? = null
    private var gateTimer: CountDownTimer? = null
    private var gateTargetKey: String? = null

    // Active unlocked session state + ML tracking
    private var unlockedTargetKey: String? = null
    private var sessionRemainingSec: Int = 0
    private var sessionElapsedSec: Int = 0
    private var unflushedSessionSec: Int = 0
    private var activeSnapshot: ContextSnapshot? = null
    private var activeArm: InterventionArm = InterventionArm.BREATH_GATE
    private var activeRisk: Double = 0.5
    private var activeZombieHit: Boolean = false

    // In-RAM only telemetry (never persists non-blocked app names)
    private var lastUnlockElapsedMs: Long = 0L
    private var lastForegroundPkg: String? = null
    private val recentAppSwitchTimes = ArrayDeque<Long>()
    private val recentDistractionHits = ArrayDeque<Long>()
    private val recentScrollTimestamps = ArrayDeque<Long>()
    private var lastScrollEventMs: Long = 0L
    private var lastShortScanMs: Long = 0L
    private var lastMultiWindowAuditMs: Long = 0L

    private val shortFormPlayerIds = listOf(
        "clips_viewer_view_pager",
        "clips_viewer_root",
        "clips_viewer_video_layout",
        "reel_watch_fragment",
        "reel_watch_player",
        "reel_player_page_container",
        "shorts_player_view"
    )

    // Expanded anti-tamper keywords (scanned across ALL visible windows to defeat split-screen!)
    private val settingsBlockedKeywords = listOf(
        "ironfocus",
        "focus guard engine",
        "force stop",
        "clear storage",
        "clear data",
        "restricted settings",
        "display over other apps",
        "device admin",
        "downloaded apps",
        "installed apps",
        "date & time",
        "set time",
        "set date",
        "advanced protection",
        "dual apps",
        "app cloner"
    )

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    unlockedTargetKey?.let { endUnlockedSession(it, hitHardLimit = false) }
                    if (gateTargetKey != null) dismissOverlay()
                }
                Intent.ACTION_USER_PRESENT -> {
                    lastUnlockElapsedMs = SystemClock.elapsedRealtime()
                    prefs.checkAndRecordClockIntegrity()
                }
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                    if (prefs.checkAndRecordClockIntegrity() && prefs.isStrictLockMode()) {
                        unlockedTargetKey?.let { endUnlockedSession(it, hitHardLimit = true) }
                        showBannerAndKickHome("Clock tampering detected! 30-minute strict penalty lockout activated.")
                    }
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private val sessionTicker = object : Runnable {
        override fun run() {
            val activeKey = unlockedTargetKey ?: return
            val visiblePkgs = getAllVisibleApplicationPackages()

            // Verify the unlocked app (or browser hosting unlocked domain) is still visible
            val stillVisible = if (activeKey.startsWith("web:")) {
                visiblePkgs.any { PrefsManager.BROWSER_URL_IDS.containsKey(it) }
            } else {
                visiblePkgs.contains(activeKey)
            }
            if (!stillVisible) {
                endUnlockedSession(activeKey, hitHardLimit = false)
                return
            }

            // Defeat Split-Screen Tamper Bypass even during an unlocked session
            if (prefs.isStrictLockMode() && checkAllWindowsForTamper()) {
                endUnlockedSession(activeKey, hitHardLimit = true)
                showBannerAndKickHome("Strict Lock: Multi-window settings tampering blocked.")
                return
            }

            sessionRemainingSec -= 1
            sessionElapsedSec += 1
            unflushedSessionSec += 1

            if (unflushedSessionSec >= 15) {
                prefs.addSecondsToday(activeKey, unflushedSessionSec)
                unflushedSessionSec = 0
            }

            val totalUsedSec = prefs.getTotalSecondsToday() + unflushedSessionSec
            val budgetExceeded = totalUsedSec >= prefs.getDailyBudgetMinutes() * 60
            val sprintActive = prefs.getNuclearSprintRemainingSec() > 0
            if (sessionRemainingSec <= 0 || budgetExceeded || prefs.isNightLockoutNow() || sprintActive) {
                endUnlockedSession(activeKey, hitHardLimit = true)
                val msg = when {
                    sprintActive -> "Nuclear Deep-Focus Sprint active. Distractions locked."
                    budgetExceeded -> "Daily screen budget exhausted. Locked until midnight."
                    prefs.isNightLockoutNow() -> "Night lockout active. Step away from the screen."
                    else -> "Session limit reached. ${prefs.getCooldownMinutes()}m mandatory cooldown started."
                }
                showBannerAndKickHome(msg)
                return
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val gateWatchdog = object : Runnable {
        override fun run() {
            val gatedKey = gateTargetKey ?: return
            if (overlayView == null) return
            val visiblePkgs = getAllVisibleApplicationPackages()
            val targetStillPresent = if (gatedKey.startsWith("web:")) {
                visiblePkgs.any { PrefsManager.BROWSER_URL_IDS.containsKey(it) }
            } else {
                visiblePkgs.contains(gatedKey)
            }
            if (visiblePkgs.isNotEmpty() && !targetStillPresent) {
                dismissOverlay()
                return
            }
            handler.postDelayed(this, 500L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = PrefsManager(this)
        ml = OnDeviceMlEngine.getInstance(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        lastUnlockElapsedMs = SystemClock.elapsedRealtime()
        prefs.checkAndRecordClockIntegrity()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, systemReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val ev = event ?: return
        val pkg = ev.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || isDefaultIme(pkg)) return

        // 1. Track rapid app-switching cadence (in-RAM count only)
        if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != lastForegroundPkg) {
            lastForegroundPkg = pkg
            val now = SystemClock.elapsedRealtime()
            recentAppSwitchTimes.addLast(now)
            while (recentAppSwitchTimes.isNotEmpty() && now - recentAppSwitchTimes.first() > 180_000L) {
                recentAppSwitchTimes.removeFirst()
            }
        }

        // 2. Multi-Window Anti-Tamper Guard (scans ALL visible windows to defeat Split-Screen & Pop-Up View!)
        if (prefs.isStrictLockMode()) {
            val now = SystemClock.elapsedRealtime()
            val shouldCheckTamper = PrefsManager.STRICT_GUARD_PACKAGES.contains(pkg) ||
                (now - lastMultiWindowAuditMs > 450L)
            if (shouldCheckTamper) {
                lastMultiWindowAuditMs = now
                if (checkAllWindowsForTamper()) {
                    showBannerAndKickHome("Strict Lock Mode: Settings / Uninstall tampering blocked across all windows.")
                    return
                }
            }
        }

        // 3. Nuclear Deep-Focus Sprint (Inverted Allowlist Mode — blocks EVERYTHING except essentials!)
        val sprintRemSec = prefs.getNuclearSprintRemainingSec()
        if (sprintRemSec > 0) {
            val visiblePkgs = getAllVisibleApplicationPackages()
            val allowed = buildSprintAllowSet()
            val intruder = visiblePkgs.firstOrNull { !allowed.contains(it) }
            if (intruder != null) {
                val mins = (sprintRemSec / 60) + 1
                showBannerAndKickHome("Nuclear Deep-Focus Sprint: ${mins}m left. Only essential apps allowed.")
                return
            }
            return
        }

        val blockedSet = prefs.getBlockedPackages()

        // 4. Multi-Window Blocked App Check (catches Instagram/YouTube hidden in Split-Screen or Pop-Up!)
        val visiblePkgs = getAllVisibleApplicationPackages()
        val visibleBlockedPkg = visiblePkgs.firstOrNull { blockedSet.contains(it) }

        // 5. Browser URL Bar Guard (closes the chrome -> instagram.com / youtube.com/shorts loophole!)
        var detectedWebKey: String? = null
        if (visibleBlockedPkg == null && prefs.isBrowserGuardEnabled()) {
            val visibleBrowser = visiblePkgs.firstOrNull { PrefsManager.BROWSER_URL_IDS.containsKey(it) }
            if (visibleBrowser != null) {
                val matchedDomain = detectBlockedBrowserDomain(visibleBrowser)
                if (matchedDomain != null) {
                    detectedWebKey = "web:$matchedDomain"
                }
            }
        }

        val targetKey = visibleBlockedPkg ?: detectedWebKey

        // If neither a blocked app nor a blocked website is visible on any window, close any active session/gate
        if (targetKey == null) {
            if (ev.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                unlockedTargetKey?.let { endUnlockedSession(it, hitHardLimit = false) }
                if (gateTargetKey != null) dismissOverlay()
            }
            return
        }

        // 6. Active unlocked session: watch Zombie-Scroll & Short-Form players
        if (unlockedTargetKey == targetKey) {
            if (ev.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && prefs.isZombieDetectorEnabled()) {
                handleScrollCadence(targetKey)
            }
            if (prefs.isBlockShortForm() &&
                (targetKey == "com.instagram.android" || targetKey == "com.google.android.youtube")
            ) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastShortScanMs > 700L) {
                    lastShortScanMs = now
                    if (detectShortFormPlayer()) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                    }
                }
            }
            return
        }

        // 7. Clock Tamper Penalty Lockout
        val tamperRem = prefs.getClockTamperRemainingSec()
        if (tamperRem > 0) {
            showBannerAndKickHome("Clock-Tamper Penalty Lockout: ${tamperRem / 60}m ${tamperRem % 60}s remaining.")
            return
        }

        // 8. Hard Night Lockout
        if (prefs.isNightLockoutNow()) {
            showBannerAndKickHome(
                "Night Lockout Active (${formatHour(prefs.getNightStartHour())} – ${formatHour(prefs.getNightEndHour())})."
            )
            return
        }

        // 9. Total Daily Budget Check
        if (prefs.getTotalSecondsToday() >= prefs.getDailyBudgetMinutes() * 60) {
            showBannerAndKickHome("Daily total budget (${prefs.getDailyBudgetMinutes()}m) exhausted.")
            return
        }

        // 10. Per-Target Daily Open Cap Check
        val opensToday = prefs.getOpensToday(targetKey)
        if (opensToday >= prefs.getMaxOpensPerDay()) {
            showBannerAndKickHome("Daily open limit ($opensToday/${prefs.getMaxOpensPerDay()}) reached.")
            return
        }

        // 11. Monotonic Cooldown Check (immune to clock forwarding)
        val cooldownRem = prefs.getCooldownRemainingSec(targetKey)
        if (cooldownRem > 0) {
            showBannerAndKickHome("Cooldown active: wait ${cooldownRem / 60}m ${cooldownRem % 60}s before reopening.")
            return
        }

        // 12. Craving Cascade Detection (>=3 distraction hits inside 5 minutes)
        if (gateTargetKey == targetKey && overlayView != null) return
        val nowMono = SystemClock.elapsedRealtime()
        recentDistractionHits.addLast(nowMono)
        while (recentDistractionHits.isNotEmpty() && nowMono - recentDistractionHits.first() > 300_000L) {
            recentDistractionHits.removeFirst()
        }
        val cravingCascade = recentDistractionHits.size >= 3

        val secSinceUnlock = ((nowMono - lastUnlockElapsedMs) / 1000L).coerceAtLeast(0L)
        val snapshot = ml.buildContext(targetKey, secSinceUnlock, recentAppSwitchTimes.size, cravingCascade)
        val risk = ml.predictRelapseRisk(snapshot)
        val chosenArm = ml.selectInterventionArm(snapshot, risk)

        showAdaptiveGateOverlay(targetKey, snapshot, risk, chosenArm, opensToday + 1)
    }

    private fun buildSprintAllowSet(): Set<String> {
        val allowed = mutableSetOf<String>()
        allowed.add(packageName)
        allowed.add("com.android.systemui")
        allowed.addAll(prefs.getHomeLauncherPackages())
        allowed.addAll(prefs.getSprintAllowlistPackages())
        allowed.addAll(PrefsManager.CORE_SAFE_PREFIXES)
        return allowed
    }

    private fun getAllVisibleApplicationPackages(): List<String> {
        val pkgs = mutableListOf<String>()
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                for (w in winList) {
                    if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        val p = w.root?.packageName?.toString()
                        if (!p.isNullOrEmpty() && p != packageName && !isDefaultIme(p) && !pkgs.contains(p)) {
                            pkgs.add(p)
                        }
                    }
                }
            }
            if (pkgs.isEmpty()) {
                val fallback = rootInActiveWindow?.packageName?.toString()
                if (!fallback.isNullOrEmpty() && fallback != packageName && !isDefaultIme(fallback)) {
                    pkgs.add(fallback)
                }
            }
        } catch (_: Exception) {
        }
        return pkgs
    }

    /**
     * Scans ALL visible windows (defeats Split-Screen + Pop-Up View bypasses!).
     */
    private fun checkAllWindowsForTamper(): Boolean {
        // 10-minute post-reboot grace period unless elevated to ADB Device Owner
        if (!IronDeviceAdminReceiver.isDeviceOwner(this) &&
            SystemClock.elapsedRealtime() <= 10 * 60 * 1000L
        ) {
            return false
        }
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                for (w in winList) {
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = w.root ?: continue
                    val pkg = root.packageName?.toString() ?: continue
                    if (PrefsManager.STRICT_GUARD_PACKAGES.contains(pkg)) {
                        if (isTamperNodeTree(root, pkg)) return true
                    }
                }
                return false
            }
            val root = rootInActiveWindow ?: return false
            val pkg = root.packageName?.toString() ?: return false
            return PrefsManager.STRICT_GUARD_PACKAGES.contains(pkg) && isTamperNodeTree(root, pkg)
        } catch (_: Exception) {
            return false
        }
    }

    private fun isTamperNodeTree(root: AccessibilityNodeInfo, pkg: String): Boolean {
        val isInstaller = pkg.contains("packageinstaller")
        return traverseNodes(root, maxNodes = 120) { node ->
            val txt = node.text?.toString()?.lowercase() ?: ""
            val desc = node.contentDescription?.toString()?.lowercase() ?: ""
            if (isInstaller) {
                txt.contains("ironfocus") || desc.contains("ironfocus")
            } else {
                settingsBlockedKeywords.any { kw -> txt.contains(kw) || desc.contains(kw) }
            }
        }
    }

    private fun detectBlockedBrowserDomain(browserPkg: String): String? {
        val urlIdHint = PrefsManager.BROWSER_URL_IDS[browserPkg] ?: return null
        val blockedDomains = prefs.getBlockedDomains()
        if (blockedDomains.isEmpty()) return null

        try {
            val winList = windows
            val roots = if (!winList.isNullOrEmpty()) {
                winList.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .mapNotNull { it.root }
                    .filter { it.packageName?.toString() == browserPkg }
            } else {
                listOfNotNull(rootInActiveWindow)
            }

            for (root in roots) {
                var foundUrl: String? = null
                traverseNodes(root, maxNodes = 80) { node ->
                    val id = node.viewIdResourceName?.lowercase() ?: ""
                    if (id.contains(urlIdHint)) {
                        val candidate = node.text?.toString()?.lowercase()?.trim() ?: ""
                        if (candidate.isNotEmpty()) {
                            foundUrl = candidate
                            return@traverseNodes true
                        }
                    }
                    false
                }
                val url = foundUrl ?: continue
                val cleanUrl = url.removePrefix("https://").removePrefix("http://").removePrefix("www.")
                for (dom in blockedDomains) {
                    val cleanDom = dom.lowercase().trim().removePrefix("www.")
                    if (cleanDom.isNotEmpty() && cleanUrl.contains(cleanDom)) {
                        return cleanDom
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun handleScrollCadence(targetKey: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastScrollEventMs < 600L) return
        lastScrollEventMs = now
        recentScrollTimestamps.addLast(now)
        while (recentScrollTimestamps.isNotEmpty() && now - recentScrollTimestamps.first() > 25_000L) {
            recentScrollTimestamps.removeFirst()
        }
        if (recentScrollTimestamps.size >= 11) {
            recentScrollTimestamps.clear()
            activeZombieHit = true
            prefs.incrementZombieTriggersToday()
            endUnlockedSession(targetKey, hitHardLimit = true)
            showBannerAndKickHome("ML Zombie-Scroll Detected: Mindless flick rhythm interrupted.")
        }
    }

    private fun endUnlockedSession(targetKey: String, hitHardLimit: Boolean) {
        handler.removeCallbacks(sessionTicker)
        if (unflushedSessionSec > 0) {
            prefs.addSecondsToday(targetKey, unflushedSessionSec)
            unflushedSessionSec = 0
        }
        prefs.recordSessionEndMonotonic(targetKey)

        activeSnapshot?.let { snap ->
            val relapsed = hitHardLimit || activeZombieHit || sessionElapsedSec >= 90
            val reward = when {
                activeZombieHit || hitHardLimit -> 0.0
                sessionElapsedSec <= 60 -> 0.45
                else -> 0.10
            }
            ml.observeOutcome(
                snapshot = snap,
                targetName = formatTargetLabel(targetKey),
                arm = activeArm,
                predictedRisk = activeRisk,
                relapsed = relapsed,
                reward = reward,
                sessionSec = sessionElapsedSec,
                zombieTriggered = activeZombieHit
            )
        }

        unlockedTargetKey = null
        activeSnapshot = null
        sessionRemainingSec = 0
        sessionElapsedSec = 0
        activeZombieHit = false
        recentScrollTimestamps.clear()
    }

    private fun showAdaptiveGateOverlay(
        targetKey: String,
        snapshot: ContextSnapshot,
        risk: Double,
        arm: InterventionArm,
        upcomingOpenNum: Int
    ) {
        dismissOverlay()
        if (!Settings.canDrawOverlays(this)) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }

        gateTargetKey = targetKey
        val targetLabel = formatTargetLabel(targetKey)
        val themedCtx = ContextThemeWrapper(this, android.R.style.Theme_Material)
        val riskPct = (risk * 100.0).roundToInt()
        val failsOnArm = ml.getConsecutiveFails(arm)

        val baseDelay = prefs.getBaseDelaySeconds()
        val riskMultiplier = 0.85 + risk * 1.45
        val computedDelay = when (arm) {
            InterventionArm.HARD_STARE_LOCK -> (baseDelay * 2.5 * riskMultiplier).roundToInt().coerceIn(45, 90)
            InterventionArm.BREATH_GATE -> (baseDelay * upcomingOpenNum * riskMultiplier).roundToInt().coerceIn(10, 75)
            else -> (baseDelay * 0.6 * riskMultiplier).roundToInt().coerceIn(6, 30)
        }

        val usesKeyboard = arm == InterventionArm.ARITHMETIC_SHOCK ||
            arm == InterventionArm.INTENTION_MIRROR ||
            arm == InterventionArm.MEMORY_RECALL

        val root = FrameLayout(themedCtx).apply {
            setBackgroundColor(Color.parseColor("#F7090D12"))
            if (!usesKeyboard) {
                isFocusableInTouchMode = true
                requestFocus()
                setOnKeyListener { _, keyCode, event ->
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                        quitAndRedirect(snapshot, targetLabel, arm, risk)
                        true
                    } else {
                        false
                    }
                }
            }
        }

        val card = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(24), dp(22), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161B22"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#30363D"))
            }
        }

        val badgeColor = when {
            snapshot.cravingCascade || riskPct >= 70 -> "#F85149"
            riskPct >= 45 -> "#F0883E"
            else -> "#58A6FF"
        }

        val cascadeTag = if (snapshot.cravingCascade) "  •  CRAVING SPIKE!" else ""
        card.addView(TextView(themedCtx).apply {
            text = "APEX ML  •  RISK: $riskPct%  •  ${arm.label.uppercase()}$cascadeTag"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(badgeColor))
            gravity = Gravity.CENTER
        })

        card.addView(TextView(themedCtx).apply {
            text = targetLabel
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        })

        val usedMin = prefs.getTotalSecondsToday() / 60
        card.addView(TextView(themedCtx).apply {
            text = "Open #$upcomingOpenNum/${prefs.getMaxOpensPerDay()}  •  Used ${usedMin}/${prefs.getDailyBudgetMinutes()}m  •  Switches(3m): ${snapshot.switchesLast3Min}"
            textSize = 12f
            setTextColor(Color.parseColor("#8B949E"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        })

        val challengeHost = LinearLayout(themedCtx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 0, 0, dp(14))
        }
        card.addView(challengeHost)

        val repPkg = prefs.getReplacementAppPackage()
        val quitLabel = if (!repPkg.isNullOrEmpty()) {
            "Quit & Launch ${getAppLabel(repPkg)}"
        } else {
            "Quit & Reclaim Focus"
        }

        val closeBtn = Button(themedCtx).apply {
            text = quitLabel
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#238636"))
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(18), dp(13), dp(18), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                quitAndRedirect(snapshot, targetLabel, arm, risk)
            }
        }

        val continueBtn = Button(themedCtx).apply {
            text = "Locked..."
            textSize = 13f
            isEnabled = false
            setTextColor(Color.parseColor("#6E7681"))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(12), dp(12), dp(12), dp(4))
        }

        val statusErrorView = TextView(themedCtx).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#F85149"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }

        var validationFn: () -> Boolean = { true }
        var autoFocusEdit: EditText? = null

        when (arm) {
            InterventionArm.BREATH_GATE, InterventionArm.HARD_STARE_LOCK -> {
                val bigNum = TextView(themedCtx).apply {
                    text = "${computedDelay}s"
                    textSize = 48f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor(badgeColor))
                    gravity = Gravity.CENTER
                }
                val prompt = TextView(themedCtx).apply {
                    text = if (arm == InterventionArm.HARD_STARE_LOCK) {
                        "High-risk impulse detected. Wait out the full stare-down or switch to real work."
                    } else {
                        "Inhale 4s, exhale 6s. Let the reflexive urge collapse."
                    }
                    textSize = 14f
                    setTextColor(Color.parseColor("#C9D1D9"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                }
                challengeHost.addView(bigNum)
                challengeHost.addView(prompt)
                startGateCountdown(computedDelay, bigNum, continueBtn)
            }

            InterventionArm.ARITHMETIC_SHOCK -> {
                // Escalate difficulty if user habituated to simpler math
                val extra = failsOnArm >= 1 || snapshot.cravingCascade
                val a = (if (extra) 19 else 13) + rnd.nextInt(17)
                val b = (if (extra) 9 else 6) + rnd.nextInt(9)
                val c = 14 + rnd.nextInt(37)
                val expected = a * b + c

                challengeHost.addView(TextView(themedCtx).apply {
                    text = "Prefrontal Override:\n($a × $b) + $c = ?"
                    textSize = 18f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, dp(10))
                })
                val input = makeAntiPasteEditText(themedCtx, "Enter exact number", InputType.TYPE_CLASS_NUMBER) {
                    quitAndRedirect(snapshot, targetLabel, arm, risk)
                }
                challengeHost.addView(input)
                autoFocusEdit = input

                continueBtn.isEnabled = true
                continueBtn.text = "Verify & Enter (${prefs.getMaxSessionMinutes()}m max)"
                continueBtn.setTextColor(Color.parseColor("#F0883E"))
                validationFn = {
                    val ok = input.text.toString().trim().toIntOrNull() == expected
                    if (!ok) statusErrorView.text = "Incorrect calculation. Try again."
                    ok
                }
            }

            InterventionArm.INTENTION_MIRROR -> {
                val minChars = if (failsOnArm >= 1 || snapshot.cravingCascade) 40 else 25
                challengeHost.addView(TextView(themedCtx).apply {
                    text = "Type a real, specific reason ($minChars+ chars, 5+ words) why opening $targetLabel right now beats your goals:"
                    textSize = 13f
                    setTextColor(Color.parseColor("#C9D1D9"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, dp(10))
                })
                val input = makeAntiPasteEditText(
                    themedCtx,
                    "Type honest intention (paste disabled)...",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                ) {
                    quitAndRedirect(snapshot, targetLabel, arm, risk)
                }
                challengeHost.addView(input)
                autoFocusEdit = input

                continueBtn.isEnabled = true
                continueBtn.text = "Submit Reason & Enter (${prefs.getMaxSessionMinutes()}m max)"
                continueBtn.setTextColor(Color.parseColor("#F0883E"))
                validationFn = {
                    val txt = input.text.toString().trim()
                    val words = txt.split(Regex("\\s+")).filter { it.length >= 2 }
                    val uniqueChars = txt.lowercase().filter { it.isLetterOrDigit() }.toSet().size
                    val ok = txt.length >= minChars && words.size >= 5 && uniqueChars >= 11
                    if (!ok) statusErrorView.text = "Too short or gibberish ($minChars+ chars, 5+ real words)."
                    ok
                }
            }

            InterventionArm.MEMORY_RECALL -> {
                val len = if (failsOnArm >= 1 || snapshot.cravingCascade) 7 else 6
                val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
                val token = (1..len).map { chars[rnd.nextInt(chars.length)] }.joinToString("")

                val flashView = TextView(themedCtx).apply {
                    text = "MEMORIZE (4s):  $token"
                    textSize = 20f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#58A6FF"))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, dp(10))
                }
                val input = makeAntiPasteEditText(
                    themedCtx,
                    "Wait for hide...",
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                ) {
                    quitAndRedirect(snapshot, targetLabel, arm, risk)
                }.apply { isEnabled = false }

                challengeHost.addView(flashView)
                challengeHost.addView(input)

                gateTimer = object : CountDownTimer(4000L, 1000L) {
                    override fun onTick(ms: Long) {
                        flashView.text = "MEMORIZE (${((ms + 999L) / 1000L).toInt()}s):  $token"
                    }

                    override fun onFinish() {
                        flashView.text = "Type the $len-character sequence from memory:"
                        flashView.setTextColor(Color.parseColor("#C9D1D9"))
                        input.isEnabled = true
                        input.hint = "Enter $len-char sequence"
                        focusAndShowKeyboard(input)
                        continueBtn.isEnabled = true
                        continueBtn.text = "Verify & Enter (${prefs.getMaxSessionMinutes()}m max)"
                        continueBtn.setTextColor(Color.parseColor("#F0883E"))
                    }
                }.start()

                validationFn = {
                    val ok = input.text.toString().trim().uppercase() == token
                    if (!ok) statusErrorView.text = "Incorrect memory sequence."
                    ok
                }
            }
        }

        continueBtn.setOnClickListener {
            if (!validationFn()) return@setOnClickListener
            prefs.incrementOpensToday(targetKey)
            unlockedTargetKey = targetKey
            activeSnapshot = snapshot
            activeArm = arm
            activeRisk = risk
            activeZombieHit = false
            sessionElapsedSec = 0
            unflushedSessionSec = 0
            recentScrollTimestamps.clear()

            val baseMin = prefs.getMaxSessionMinutes()
            val adjustedSec = if (risk >= 0.72 || snapshot.cravingCascade) {
                (baseMin * 60 * 0.60).roundToInt().coerceAtLeast(90)
            } else {
                baseMin * 60
            }
            sessionRemainingSec = adjustedSec

            dismissOverlay()
            handler.removeCallbacks(sessionTicker)
            handler.postDelayed(sessionTicker, 1000L)
        }

        card.addView(closeBtn)
        card.addView(continueBtn)
        card.addView(statusErrorView)

        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply { setMargins(dp(20), dp(20), dp(20), dp(20)) }
        root.addView(card, cardParams)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        try {
            windowManager.addView(root, params)
            overlayView = root
            handler.postDelayed(gateWatchdog, 500L)
            autoFocusEdit?.let { ed ->
                handler.postDelayed({ focusAndShowKeyboard(ed) }, 120L)
            }
        } catch (_: Exception) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    private fun focusAndShowKeyboard(ed: EditText) {
        try {
            ed.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(ed, InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Exception) {
        }
    }

    private fun quitAndRedirect(
        snapshot: ContextSnapshot,
        targetLabel: String,
        arm: InterventionArm,
        risk: Double
    ) {
        ml.observeOutcome(
            snapshot = snapshot,
            targetName = targetLabel,
            arm = arm,
            predictedRisk = risk,
            relapsed = false,
            reward = 1.0,
            sessionSec = 0,
            zombieTriggered = false
        )
        dismissOverlay()
        val repPkg = prefs.getReplacementAppPackage()
        if (!repPkg.isNullOrEmpty()) {
            try {
                val launch = packageManager.getLaunchIntentForPackage(repPkg)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    startActivity(launch)
                    return
                }
            } catch (_: Exception) {
            }
        }
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun startGateCountdown(delaySec: Int, countdownView: TextView, continueBtn: Button) {
        continueBtn.text = "Wait ${delaySec}s..."
        gateTimer = object : CountDownTimer(delaySec * 1000L, 1000L) {
            override fun onTick(ms: Long) {
                val s = ((ms + 999L) / 1000L).toInt()
                countdownView.text = "${s}s"
                continueBtn.text = "Wait ${s}s..."
            }

            override fun onFinish() {
                countdownView.text = "0s"
                countdownView.setTextColor(Color.parseColor("#58A6FF"))
                continueBtn.isEnabled = true
                continueBtn.text = "Continue (${prefs.getMaxSessionMinutes()}m max)"
                continueBtn.setTextColor(Color.parseColor("#F85149"))
            }
        }.start()
    }

    private fun makeAntiPasteEditText(
        ctx: Context,
        hintText: String,
        type: Int,
        onBackPressed: () -> Unit
    ): EditText {
        return EditText(ctx).apply {
            hint = hintText
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8B949E"))
            inputType = type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?) = false
                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false
                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) = false
                override fun onDestroyActionMode(mode: ActionMode?) {}
            }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    onBackPressed()
                    true
                } else {
                    false
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun showBannerAndKickHome(message: String) {
        dismissOverlay()
        performGlobalAction(GLOBAL_ACTION_HOME)
        if (!Settings.canDrawOverlays(this)) return

        val banner = TextView(this).apply {
            text = message
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#DA3633"))
                cornerRadius = dp(14).toFloat()
            }
        }

        val wrapper = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#CC090D12"))
            addView(
                banner,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                ).apply { setMargins(dp(24), dp(24), dp(24), dp(24)) }
            )
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        try {
            windowManager.addView(wrapper, params)
            overlayView = wrapper
            handler.postDelayed({ dismissOverlay() }, 2300L)
        } catch (_: Exception) {
        }
    }

    private fun dismissOverlay() {
        handler.removeCallbacks(gateWatchdog)
        gateTimer?.cancel()
        gateTimer = null
        gateTargetKey = null
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }

    private fun detectShortFormPlayer(): Boolean {
        val root = rootInActiveWindow ?: return false
        return traverseNodes(root, maxNodes = 100) { node ->
            val viewId = node.viewIdResourceName?.lowercase() ?: ""
            shortFormPlayerIds.any { viewId.contains(it) }
        }
    }

    private fun traverseNodes(
        root: AccessibilityNodeInfo,
        maxNodes: Int,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val current = queue.removeFirst()
            visited++
            if (predicate(current)) return true
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun formatTargetLabel(key: String): String {
        return if (key.startsWith("web:")) {
            "Browser: ${key.removePrefix("web:")}"
        } else {
            getAppLabel(key)
        }
    }

    private fun getAppLabel(pkg: String): String {
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun isDefaultIme(pkg: String): Boolean {
        val ime = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        return ime != null && ime.startsWith("$pkg/")
    }

    private fun formatHour(h: Int): String = String.format("%02d:00", h)

    override fun onInterrupt() {
        dismissOverlay()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(systemReceiver)
        } catch (_: Exception) {
        }
        unlockedTargetKey?.let { endUnlockedSession(it, hitHardLimit = false) }
        handler.removeCallbacks(sessionTicker)
        dismissOverlay()
        super.onDestroy()
    }
}
