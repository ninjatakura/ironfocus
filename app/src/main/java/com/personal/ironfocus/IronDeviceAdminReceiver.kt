package com.personal.ironfocus

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager

/**
 * Provides two tiers of Android OS-level anti-bypass hardening:
 * Tier 1 (Standard Device Admin): Greys out Uninstall button at the OS level.
 * Tier 2 (Optional ADB Device Owner / DPC): Unlocks OS-kernel Safe Mode blocking,
 *         Date/Time tampering lock, Guest User blocking, and Kernel App Suspension.
 *         ADB command (once from PC, requires removing Google accounts temporarily or fresh profile):
 *         adb shell dpm set-device-owner com.personal.ironfocus/.IronDeviceAdminReceiver
 */
class IronDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val prefs = PrefsManager(context)
        return if (prefs.isStrictLockMode()) {
            "Strict Lock Mode is active. Disabling Device Admin removes uninstall protection."
        } else {
            "Disable IronFocus Apex uninstall protection?"
        }
    }

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, IronDeviceAdminReceiver::class.java)
        }

        fun isAdminActive(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            return dpm.isAdminActive(getComponentName(context))
        }

        fun isDeviceOwner(context: Context): Boolean {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            return dpm.isDeviceOwnerApp(context.packageName)
        }

        /**
         * Applies or clears OS-kernel Device Owner restrictions (no-op if not Device Owner).
         */
        fun syncDeviceOwnerHardening(context: Context, enforceStrict: Boolean) {
            if (!isDeviceOwner(context)) return
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = getComponentName(context)
            try {
                dpm.setUninstallBlocked(admin, context.packageName, enforceStrict)
                if (enforceStrict) {
                    dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
                    dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                    }
                } else {
                    dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
                    dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
                    }
                }
            } catch (_: Exception) {
            }
        }

        /**
         * Uses Device Owner kernel suspension to freeze blocked packages during Nuclear Sprint / Night Lock.
         */
        fun setBlockedPackagesSuspended(context: Context, packages: Set<String>, suspended: Boolean) {
            if (!isDeviceOwner(context) || packages.isEmpty()) return
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val admin = getComponentName(context)
            try {
                dpm.setPackagesSuspended(admin, packages.toTypedArray(), suspended)
            } catch (_: Exception) {
            }
        }
    }
}
