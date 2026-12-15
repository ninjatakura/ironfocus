package com.personal.ironfocus

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.CountDownTimer
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.security.SecureRandom
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var prefs: PrefsManager
    private lateinit var db: BrainDatabaseHelper
    private lateinit var ml: OnDeviceMlEngine
    private lateinit var rootContainer: LinearLayout
    private var rulesUnlockedForSession = false

    private var activeUnlockDialog: AlertDialog? = null
    private var activeUnlockTimer: CountDownTimer? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PrefsManager(this)
        db = BrainDatabaseHelper(this)
        ml = OnDeviceMlEngine.getInstance(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
            clipToPadding = false
        }

        val baseH = dp(16)
        val baseTop = dp(20)
        val baseBottom = dp(32)

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(baseH, baseTop, baseH, baseBottom)
        }
        scroll.addView(rootContainer)
        setContentView(scroll)

        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            rootContainer.setPadding(
                baseH + bars.left,
                baseTop + bars.top,
                baseH + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        prefs.checkAndRecordClockIntegrity()
        renderDashboard()
    }

    override fun onPause() {
        super.onPause()
        if (activeUnlockTimer != null || activeUnlockDialog?.isShowing == true) {
            activeUnlockTimer?.cancel()
            activeUnlockTimer = null
            activeUnlockDialog?.dismiss()
            activeUnlockDialog = null
            Toast.makeText(this, "Unlock aborted — stay on screen for the full 90s.", Toast.LENGTH_SHORT).show()
        }
        rulesUnlockedForSession = false
    }

    private fun renderDashboard() {
        rootContainer.removeAllViews()

        rootContainer.addView(TextView(this).apply {
            text = "IRONFOCUS APEX v3.0"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        rootContainer.addView(TextView(this).apply {
            text = "On-Device Discounted LinUCB  •  Multi-Window & Browser Guard  •  Zero Internet"
            textSize = 12f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, dp(2), 0, dp(14))
        })

        // 1. Privacy, OS Defense & Device Owner Status
        val statusCard = createCard()
        statusCard.addView(sectionTitle("1. ZERO-LEAK PRIVACY & OS HARDENING"))

        val hasInternetPerm = packageManager.checkPermission(
            android.Manifest.permission.INTERNET, packageName
        ) == PackageManager.PERMISSION_GRANTED
        statusCard.addView(statusRow(
            "Kernel Network Block",
            if (!hasInternetPerm) "0 BYTES / OFFLINE" else "WARNING",
            !hasInternetPerm,
            null
        ))

        val accEnabled = isAccessibilityEnabled()
        statusCard.addView(statusRow(
            "Accessibility ML Engine",
            if (accEnabled) "ACTIVE" else "TAP TO ENABLE",
            accEnabled
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })

        val overlayEnabled = Settings.canDrawOverlays(this)
        statusCard.addView(statusRow(
            "Adaptive Friction Overlay",
            if (overlayEnabled) "GRANTED" else "TAP TO ENABLE",
            overlayEnabled
        ) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })

        val batteryExempt = isBatteryOptimizedExempt()
        statusCard.addView(statusRow(
            "Battery Saver Immunity",
            if (batteryExempt) "UNRESTRICTED" else "TAP TO EXEMPT",
            batteryExempt
        ) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        })

        val adminActive = IronDeviceAdminReceiver.isAdminActive(this)
        statusCard.addView(statusRow(
            "Device Admin Uninstall Lock",
            if (adminActive) "ARMED" else "TAP TO ARM",
            adminActive
        ) {
            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, IronDeviceAdminReceiver.getComponentName(this@MainActivity))
                putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Prevents impulsive uninstallation during Strict Lock Mode.")
            }
            startActivity(intent)
        })

        val isDpc = IronDeviceAdminReceiver.isDeviceOwner(this)
        statusCard.addView(statusRow(
            "ADB Device Owner (Kernel Tier)",
            if (isDpc) "DPC ACTIVE (SAFE MODE LOCKED)" else "OPTIONAL (TAP FOR ADB CMD)",
            isDpc
        ) { showDeviceOwnerInfoDialog() })

        rootContainer.addView(statusCard)

        // 2. Nuclear Deep-Focus Sprint (Inverted Allowlist)
        val sprintCard = createCard()
        sprintCard.addView(sectionTitle("2. NUCLEAR DEEP-FOCUS SPRINT (ALLOWLIST MODE)"))
        val sprintRem = prefs.getNuclearSprintRemainingSec()
        if (sprintRem > 0) {
            sprintCard.addView(TextView(this).apply {
                text = "ACTIVE SPRINT: ${sprintRem / 60}m ${sprintRem % 60}s left\nEvery app outside your essential allowlist is blocked."
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F85149"))
                setPadding(0, dp(4), 0, dp(10))
            })
            if (!prefs.isStrictLockMode() || rulesUnlockedForSession) {
                sprintCard.addView(actionButton("Abort Nuclear Sprint", "#DA3633") {
                    prefs.clearNuclearSprint()
                    renderDashboard()
                })
            } else {
                sprintCard.addView(mutedText("Strict Lock Active: Unlock Rules below (90s + 24-char code) to abort early."))
            }
        } else {
            sprintCard.addView(mutedText("Inverts blocking: locks ALL apps except Phone, Contacts, Calculator, and your chosen work essentials."))
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(4))
            }
            for (mins in listOf(30, 60, 90)) {
                btnRow.addView(Button(this).apply {
                    text = "${mins}m Sprint"
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        prefs.startNuclearSprint(mins)
                        Toast.makeText(this@MainActivity, "Nuclear Sprint started for ${mins}m!", Toast.LENGTH_SHORT).show()
                        renderDashboard()
                    }
                })
            }
            sprintCard.addView(btnRow)
            sprintCard.addView(actionButton(
                "Edit Essential Sprint Allowlist (${prefs.getSprintAllowlistPackages().size} apps)",
                "#21262D"
            ) { openSprintAllowlistDialog() })
        }
        rootContainer.addView(sprintCard)

        // 3. Live On-Device ML Brain Inspector
        val brainCard = createCard()
        brainCard.addView(sectionTitle("3. ON-DEVICE ML BRAIN INSPECTOR"))

        val summary = db.getEpisodeSummary()
        val liveSnap = ml.buildContext(null, 60L, 0, false)
        val liveRiskPct = (ml.predictRelapseRisk(liveSnap) * 100.0).roundToInt()
        val phaseLabel = if (summary.totalEpisodes < 20) {
            "COLD-START LEARNING (${summary.totalEpisodes}/20 episodes)"
        } else {
            "ACTIVE ADAPTIVE MODEL (${summary.totalEpisodes} episodes)"
        }
        val quitRatePct = if (summary.totalEpisodes > 0) {
            ((summary.quitCount * 100.0) / summary.totalEpisodes).roundToInt()
        } else 0

        val tamperRem = prefs.getClockTamperRemainingSec()
        val tamperBanner = if (tamperRem > 0) "\nCLOCK-TAMPER PENALTY: ${tamperRem / 60}m left" else ""

        brainCard.addView(TextView(this).apply {
            text = "$phaseLabel$tamperBanner\n" +
                "Live Relapse Risk Right Now: $liveRiskPct%\n" +
                "Lifetime Quit Rate: $quitRatePct%  •  Brier Loss (lower=better): ${String.format(Locale.US, "%.3f", summary.recentBrier)}\n" +
                "Zombie-Scroll Interrupts Today: ${prefs.getZombieTriggersToday()}  •  Clean-Day Streak: ${prefs.getCleanDayStreak()}/3"
            textSize = 13f
            setTextColor(Color.parseColor("#E6EDF3"))
            setPadding(0, dp(2), 0, dp(10))
        })

        summary.highRiskHour?.let { hr ->
            brainCard.addView(TextView(this).apply {
                text = "Learned Danger Hour: ${String.format("%02d:00", hr)} – ${String.format("%02d:00", (hr + 1) % 24)}"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#F0883E"))
                setPadding(0, 0, 0, dp(8))
            })
        }

        val drivers = ml.getTopLearnedRiskDrivers(3)
        if (drivers.isEmpty()) {
            brainCard.addView(mutedText("Top Relapse Triggers: Collecting first 5 real episodes (zero fake presets)."))
        } else {
            brainCard.addView(TextView(this).apply {
                text = "Top Learned Relapse Triggers (Live SGD Weights):"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#58A6FF"))
                setPadding(0, dp(4), 0, dp(4))
            })
            for ((name, weight) in drivers) {
                brainCard.addView(TextView(this).apply {
                    text = "• $name (+${String.format(Locale.US, "%.2f", weight)})"
                    textSize = 12f
                    setTextColor(Color.parseColor("#C9D1D9"))
                })
            }
        }

        val armStats = db.getArmStats()
        brainCard.addView(TextView(this).apply {
            text = "Discounted LinUCB Cognitive Friction Effectiveness:"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            setPadding(0, dp(10), 0, dp(4))
        })
        for (arm in InterventionArm.values()) {
            val st = armStats[arm.id]
            val line = if (st == null) {
                "• ${arm.label}: untested (queued for exploration)"
            } else {
                "• ${arm.label}: ${(st.second * 100.0).roundToInt()}% win rate (${st.first} trials)"
            }
            brainCard.addView(TextView(this).apply {
                text = line
                textSize = 12f
                setTextColor(Color.parseColor("#C9D1D9"))
                setPadding(0, dp(1), 0, dp(1))
            })
        }
        rootContainer.addView(brainCard)

        // 4. Habit & Urge Breaker
        val habitsCard = createCard()
        habitsCard.addView(sectionTitle("4. HABIT & URGE BREAKER (NON-APP HABITS)"))

        habitsCard.addView(actionButton("EMERGENCY: Break a Bad-Habit Urge Now", "#D29922") {
            launchUrgeBreakerDialog()
        })

        for (h in db.getHabits()) {
            habitsCard.addView(habitRow(h))
        }

        habitsCard.addView(actionButton("+ Add Bad Habit or Replacement Habit", "#21262D") {
            launchAddHabitDialog()
        })
        rootContainer.addView(habitsCard)

        // 5. Strict Enforcement & Anti-Bypass Rules
        val rulesCard = createCard()
        rulesCard.addView(sectionTitle("5. STRICT ENFORCEMENT & ANTI-BYPASS CONTROLS"))

        val locked = prefs.isStrictLockMode() && !rulesUnlockedForSession
        if (locked) {
            rulesCard.addView(TextView(this).apply {
                text = "STRICT LOCK ACTIVE — Stay on screen for 90s unbroken + type a 24-char anti-paste code to edit rules."
                textSize = 13f
                setTextColor(Color.parseColor("#F85149"))
                setPadding(0, dp(4), 0, dp(10))
            })
            rulesCard.addView(actionButton("Unlock Rules (90s + 24-Char Challenge)", "#DA3633") {
                launchUnlockChallengeDialog()
            })
        } else {
            rulesCard.addView(actionButton(
                "Select Blocked Apps (${prefs.getBlockedPackages().size} selected)",
                "#1F6FEB"
            ) { openAppPickerDialog() })

            val repPkg = prefs.getReplacementAppPackage()
            val repLabel = if (repPkg.isNullOrEmpty()) "None (Go Home)" else getAppLabel(repPkg)
            rulesCard.addView(actionButton("Quit Redirect Replacement App: $repLabel", "#238636") {
                openReplacementAppPickerDialog()
            })

            rulesCard.addView(actionButton(
                "Blocked Browser Domains (${prefs.getBlockedDomains().size} domains)",
                "#21262D"
            ) { openBlockedDomainsDialog() })

            rulesCard.addView(stepperRow("Base Wait Delay (Risk-Scaled)", "${prefs.getBaseDelaySeconds()} sec",
                { prefs.setBaseDelaySeconds((prefs.getBaseDelaySeconds() - 5).coerceAtLeast(5)); renderDashboard() },
                { prefs.setBaseDelaySeconds((prefs.getBaseDelaySeconds() + 5).coerceAtMost(60)); renderDashboard() }
            ))
            rulesCard.addView(stepperRow("Max Opens / Day (Per App/Site)", "${prefs.getMaxOpensPerDay()} opens",
                { prefs.setMaxOpensPerDay((prefs.getMaxOpensPerDay() - 1).coerceAtLeast(1)); renderDashboard() },
                { prefs.setMaxOpensPerDay((prefs.getMaxOpensPerDay() + 1).coerceAtMost(15)); renderDashboard() }
            ))
            rulesCard.addView(stepperRow("Max Session Length", "${prefs.getMaxSessionMinutes()} min",
                { prefs.setMaxSessionMinutes((prefs.getMaxSessionMinutes() - 1).coerceAtLeast(1)); renderDashboard() },
                { prefs.setMaxSessionMinutes((prefs.getMaxSessionMinutes() + 1).coerceAtMost(30)); renderDashboard() }
            ))
            rulesCard.addView(stepperRow("Mandatory Monotonic Cooldown", "${prefs.getCooldownMinutes()} min",
                { prefs.setCooldownMinutes((prefs.getCooldownMinutes() - 5).coerceAtLeast(0)); renderDashboard() },
                { prefs.setCooldownMinutes((prefs.getCooldownMinutes() + 5).coerceAtMost(60)); renderDashboard() }
            ))
            rulesCard.addView(stepperRow("Total Daily Screen Budget", "${prefs.getDailyBudgetMinutes()} min",
                { prefs.setDailyBudgetMinutes((prefs.getDailyBudgetMinutes() - 5).coerceAtLeast(5)); renderDashboard() },
                { prefs.setDailyBudgetMinutes((prefs.getDailyBudgetMinutes() + 5).coerceAtMost(120)); renderDashboard() }
            ))

            rulesCard.addView(switchRow("Browser URL Guard (Chrome/Brave/Edge/FF/Samsung)", prefs.isBrowserGuardEnabled()) {
                prefs.setBrowserGuardEnabled(it)
            })
            rulesCard.addView(switchRow("Zombie-Scroll Mid-Session Detector", prefs.isZombieDetectorEnabled()) {
                prefs.setZombieDetectorEnabled(it)
            })
            rulesCard.addView(switchRow("Adaptive Ratchet (-2m cap per 3 clean days)", prefs.isAdaptiveRatchetEnabled()) {
                prefs.setAdaptiveRatchetEnabled(it)
            })
            rulesCard.addView(switchRow("Block Reels/Shorts Players (Best-Effort)", prefs.isBlockShortForm()) {
                prefs.setBlockShortForm(it)
            })
            rulesCard.addView(switchRow("Night Hard Lockout", prefs.isNightLockEnabled()) {
                prefs.setNightLockEnabled(it)
                renderDashboard()
            })

            if (prefs.isNightLockEnabled()) {
                rulesCard.addView(stepperRow("Night Lockout Start", String.format("%02d:00", prefs.getNightStartHour()),
                    { prefs.setNightStartHour(prefs.getNightStartHour() - 1); renderDashboard() },
                    { prefs.setNightStartHour(prefs.getNightStartHour() + 1); renderDashboard() }
                ))
                rulesCard.addView(stepperRow("Night Lockout End", String.format("%02d:00", prefs.getNightEndHour()),
                    { prefs.setNightEndHour(prefs.getNightEndHour() - 1); renderDashboard() },
                    { prefs.setNightEndHour(prefs.getNightEndHour() + 1); renderDashboard() }
                ))
            }

            rulesCard.addView(switchRow("STRICT LOCK MODE (Multi-Window + Clock + Admin Guard)", prefs.isStrictLockMode()) {
                prefs.setStrictLockMode(it)
                if (it) {
                    rulesUnlockedForSession = false
                    Toast.makeText(this, "Strict Lock Mode Enabled", Toast.LENGTH_SHORT).show()
                }
                renderDashboard()
            })
        }
        rootContainer.addView(rulesCard)
    }

    private fun showDeviceOwnerInfoDialog() {
        val msg = "Standard Device Admin already blocks impulsive uninstall.\n\n" +
            "For TRUE kernel-level lockdown (blocks Safe Mode, blocks Clock changes, blocks Guest profiles, and freezes apps at the OS level), you can optionally run this ONE ADB command from your PC (requires temporarily removing accounts on the phone before running, then re-adding them):\n\n" +
            "adb shell dpm set-device-owner com.personal.ironfocus/.IronDeviceAdminReceiver\n\n" +
            "Warning: Only do this if you understand Android Device Owner / ADB management."
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Optional ADB Device Owner (Kernel Tier)")
            .setMessage(msg)
            .setPositiveButton("Got It", null)
            .show()
    }

    private fun openBlockedDomainsDialog() {
        val edit = EditText(this).apply {
            setText(prefs.getBlockedDomains().sorted().joinToString("\n"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Blocked Browser Domains (one per line)")
            .setView(edit)
            .setPositiveButton("Save") { _, _ ->
                val list = edit.text.toString()
                    .lines()
                    .map { it.trim().lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                prefs.setBlockedDomains(list)
                renderDashboard()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openReplacementAppPickerDialog() {
        val apps = getLaunchableApps()
        val labels = (listOf("None (Go Home)") + apps.map { it.second }).toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Auto-Launch Productive App on Quit")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    prefs.setReplacementAppPackage(null)
                } else {
                    prefs.setReplacementAppPackage(apps[which - 1].first)
                }
                renderDashboard()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openSprintAllowlistDialog() {
        val apps = getLaunchableApps()
        val current = prefs.getSprintAllowlistPackages().toMutableSet()
        val labels = apps.map { "${it.second}\n(${it.first})" }.toTypedArray()
        val checked = BooleanArray(apps.size) { i -> current.contains(apps[i].first) }

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Essential Apps Allowed in Nuclear Sprint")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = apps[which].first
                if (isChecked) current.add(pkg) else current.remove(pkg)
            }
            .setPositiveButton("Save") { _, _ ->
                prefs.setSprintAllowlistPackages(current)
                renderDashboard()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openAppPickerDialog() {
        val apps = getLaunchableApps()
        val currentBlocked = prefs.getBlockedPackages().toMutableSet()
        val labels = apps.map { "${it.second}\n(${it.first})" }.toTypedArray()
        val checked = BooleanArray(apps.size) { i -> currentBlocked.contains(apps[i].first) }

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Select Apps to Lock Down")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = apps[which].first
                if (isChecked) currentBlocked.add(pkg) else currentBlocked.remove(pkg)
            }
            .setPositiveButton("Save") { _, _ ->
                prefs.setBlockedPackages(currentBlocked)
                renderDashboard()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getLaunchableApps(): List<Pair<String, String>> {
        val launchIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        return packageManager.queryIntentActivities(launchIntent, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .distinct()
            .filter { it != packageName }
            .map { pkg -> pkg to getAppLabel(pkg) }
            .sortedBy { it.second.lowercase() }
    }

    private fun habitRow(h: HabitItem): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            if (h.isBadHabit) {
                addView(TextView(this@MainActivity).apply {
                    text = "[QUIT] ${h.name}\nResisted: ${h.urgesResisted}  •  Relapses: ${h.relapses}"
                    textSize = 13f
                    setTextColor(Color.parseColor("#E6EDF3"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
            } else {
                addView(CheckBox(this@MainActivity).apply {
                    text = "[BUILD] ${h.name}"
                    isChecked = h.completedToday
                    textSize = 13f
                    setTextColor(if (h.completedToday) Color.parseColor("#3FB950") else Color.parseColor("#E6EDF3"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        db.toggleGoodHabitToday(h.id, h.completedToday)
                        renderDashboard()
                    }
                })
            }
            addView(Button(this@MainActivity).apply {
                text = "Del"
                textSize = 11f
                setOnClickListener {
                    db.deleteHabit(h.id)
                    renderDashboard()
                }
            })
        }
    }

    private fun launchAddHabitDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        val nameInput = EditText(this).apply {
            hint = "e.g. Late-night snacking OR 30m workout"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8B949E"))
        }
        val isBadSwitch = Switch(this).apply {
            text = "Bad Habit to Quit (Off = Good Habit to Build)"
            isChecked = true
            setTextColor(Color.parseColor("#E6EDF3"))
            setPadding(0, dp(10), 0, 0)
        }
        layout.addView(nameInput)
        layout.addView(isBadSwitch)

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Add Habit")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val txt = nameInput.text.toString().trim()
                if (txt.isNotEmpty()) {
                    db.addHabit(txt, isBadSwitch.isChecked)
                    renderDashboard()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchUrgeBreakerDialog() {
        val badHabits = db.getHabits().filter { it.isBadHabit }
        if (badHabits.isEmpty()) {
            Toast.makeText(this, "Add a bad habit first.", Toast.LENGTH_SHORT).show()
            return
        }
        val names = badHabits.map { it.name }.toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Which urge hit right now?")
            .setItems(names) { _, which -> runUrgeCountdownModal(badHabits[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runUrgeCountdownModal(habit: HabitItem) {
        val snap = ml.buildContext(null, 15L, 2, false)
        val risk = ml.predictRelapseRisk(snap)
        val arm = ml.selectInterventionArm(snap, risk)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }
        val msgView = TextView(this).apply {
            text = "ML Risk: ${(risk * 100).roundToInt()}%  •  Protocol: ${arm.label}\n\n" +
                "Surf this urge for 60 seconds without acting. Cravings peak and subside rapidly when observed."
            textSize = 14f
            setTextColor(Color.parseColor("#E6EDF3"))
            setPadding(0, 0, 0, dp(12))
        }
        val timerView = TextView(this).apply {
            text = "60s"
            textSize = 42f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0883E"))
            gravity = Gravity.CENTER
        }
        layout.addView(msgView)
        layout.addView(timerView)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Urge Breaker: ${habit.name}")
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton("I Beat the Urge", null)
            .setNegativeButton("I Gave In (Log Relapse)", null)
            .create()

        var ct: CountDownTimer? = null
        dialog.setOnShowListener {
            val beatBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val failBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            beatBtn.isEnabled = false

            ct = object : CountDownTimer(60_000L, 1000L) {
                override fun onTick(ms: Long) {
                    timerView.text = "${((ms + 999L) / 1000L).toInt()}s"
                }

                override fun onFinish() {
                    timerView.text = "DONE"
                    timerView.setTextColor(Color.parseColor("#3FB950"))
                    beatBtn.isEnabled = true
                }
            }.start()

            beatBtn.setOnClickListener {
                db.recordBadHabitOutcome(habit.id, resisted = true)
                ml.observeOutcome(snap, habit.name, arm, risk, relapsed = false, reward = 1.0, sessionSec = 0, zombieTriggered = false)
                dialog.dismiss()
                renderDashboard()
            }
            failBtn.setOnClickListener {
                db.recordBadHabitOutcome(habit.id, resisted = false)
                ml.observeOutcome(snap, habit.name, arm, risk, relapsed = true, reward = 0.0, sessionSec = 0, zombieTriggered = false)
                dialog.dismiss()
                renderDashboard()
            }
        }
        dialog.setOnDismissListener { ct?.cancel() }
        dialog.show()
    }

    private fun launchUnlockChallengeDialog() {
        val code = generateRandomCode(24)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
        }

        val timerText = TextView(this).apply {
            text = "Step 1: Unbroken Wait — 90s remaining"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0883E"))
            setPadding(0, 0, 0, dp(10))
        }

        val canvasView = NonSelectableCodeView(this, code).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(84))
            visibility = View.GONE
        }

        val input = EditText(this).apply {
            hint = "Step 2 unlocks after 90s..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8B949E"))
            isEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?) = false
                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false
                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) = false
                override fun onDestroyActionMode(mode: ActionMode?) {}
            }
        }

        layout.addView(timerText)
        layout.addView(canvasView)
        layout.addView(input)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Strict Anti-Tamper Unlock")
            .setView(layout)
            .setCancelable(false)
            .setPositiveButton("Verify Code", null)
            .setNegativeButton("Abort", null)
            .create()

        activeUnlockDialog = dialog

        dialog.setOnShowListener {
            val verifyBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            verifyBtn.isEnabled = false

            activeUnlockTimer = object : CountDownTimer(90_000L, 1000L) {
                override fun onTick(ms: Long) {
                    timerText.text = "Step 1: Unbroken Wait — ${((ms + 999L) / 1000L).toInt()}s remaining"
                }

                override fun onFinish() {
                    activeUnlockTimer = null
                    timerText.text = "Step 2: Type this exact 24-character code:"
                    timerText.setTextColor(Color.parseColor("#58A6FF"))
                    canvasView.visibility = View.VISIBLE
                    input.isEnabled = true
                    input.hint = "Type 24-char code manually"
                    verifyBtn.isEnabled = true
                }
            }.start()

            verifyBtn.setOnClickListener {
                if (input.text.toString().trim().uppercase() == code) {
                    rulesUnlockedForSession = true
                    dialog.dismiss()
                    renderDashboard()
                } else {
                    Toast.makeText(this, "Incorrect code. Check characters.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        dialog.setOnDismissListener {
            activeUnlockTimer?.cancel()
            activeUnlockTimer = null
            if (activeUnlockDialog === dialog) activeUnlockDialog = null
        }
        dialog.show()
    }

    private fun generateRandomCode(length: Int): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        return (1..length).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }

    private fun isAccessibilityEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == packageName }
    }

    private fun isBatteryOptimizedExempt(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun getAppLabel(pkg: String): String {
        return try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun createCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#161B22"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#30363D"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(14)) }
        }
    }

    private fun sectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            setPadding(0, 0, 0, dp(8))
        }
    }

    private fun mutedText(msg: String): TextView {
        return TextView(this).apply {
            text = msg
            textSize = 12f
            setTextColor(Color.parseColor("#8B949E"))
        }
    }

    private fun statusRow(label: String, badge: String, ok: Boolean, onClick: (() -> Unit)?): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor("#E6EDF3"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = badge
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (ok) Color.parseColor("#3FB950") else Color.parseColor("#F85149"))
            })
            if (onClick != null) setOnClickListener { onClick() }
        }
    }

    private fun stepperRow(label: String, valueText: String, onMinus: () -> Unit, onPlus: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(TextView(this@MainActivity).apply {
                text = "$label\n$valueText"
                textSize = 13f
                setTextColor(Color.parseColor("#E6EDF3"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(Button(this@MainActivity).apply {
                text = "−"; minWidth = dp(44); minimumWidth = dp(44); setOnClickListener { onMinus() }
            })
            addView(Button(this@MainActivity).apply {
                text = "+"; minWidth = dp(44); minimumWidth = dp(44); setOnClickListener { onPlus() }
            })
        }
    }

    private fun switchRow(label: String, initial: Boolean, onToggle: (Boolean) -> Unit): Switch {
        return Switch(this).apply {
            text = label
            isChecked = initial
            textSize = 13f
            setTextColor(Color.parseColor("#E6EDF3"))
            setPadding(0, dp(9), 0, dp(9))
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
    }

    private fun actionButton(label: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(hexColor))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(8)) }
            setOnClickListener { onClick() }
        }
    }

    private class NonSelectableCodeView(context: Context, private val code: String) : View(context) {
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#58A6FF")
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, context.resources.displayMetrics)
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#30363D")
            strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1.5f, context.resources.displayMetrics)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.parseColor("#0D1117"))
            canvas.drawLine(0f, height * 0.25f, width.toFloat(), height * 0.75f, linePaint)
            canvas.drawLine(0f, height * 0.78f, width.toFloat(), height * 0.22f, linePaint)
            canvas.drawText(code.substring(0, 12), width / 2f, height * 0.42f, textPaint)
            canvas.drawText(code.substring(12, 24), width / 2f, height * 0.80f, textPaint)
        }
    }
}
