package com.example.my_app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Single source of truth for all assistant permissions, statuses, and exact Android Settings deep links.
 */
object PermissionManager {

    enum class PermissionId {
        RECORD_AUDIO,
        CALL_PHONE,
        OVERLAY,
        READ_CONTACTS,
        POST_NOTIFICATIONS,
        ACCESSIBILITY,
        BATTERY_OPTIMIZATION
    }

    data class PermissionItem(
        val id: PermissionId,
        val title: String,
        val reason: String,
        val status: PermissionStatus,
        val actionLabel: String
    )

    private const val PREFS_NAME = "permission_state"
    private const val KEY_REQUESTED_PREFIX = "requested_"

    fun markRequested(context: Context, permission: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_REQUESTED_PREFIX + permission, true)
            .apply()
    }

    fun wasRequestedBefore(context: Context, permission: String): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_REQUESTED_PREFIX + permission, false)

    fun isPermanentlyDenied(activity: Activity, permission: String): Boolean {
        if (ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return wasRequestedBefore(activity, permission) &&
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
    }

    fun hasRecordAudio(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun hasReadContacts(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun hasCallPhone(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED

    fun hasOverlay(context: Context): Boolean =
        Settings.canDrawOverlays(context)

    fun hasPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    fun hasAccessibility(context: Context): Boolean =
        AssistantAccessibilityService.isEnabled(context)

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isSideloaded(context: Context): Boolean {
        return runCatching {
            val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
            installer != "com.android.vending"
        }.getOrDefault(true)
    }

    fun auditAll(context: Context): List<PermissionItem> {
        val accessibilityStatus = when {
            hasAccessibility(context) -> PermissionStatus.GRANTED
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isSideloaded(context) -> PermissionStatus.RESTRICTED
            else -> PermissionStatus.MISSING
        }
        return listOf(
            PermissionItem(
                id = PermissionId.RECORD_AUDIO,
                title = "Microphone (RECORD_AUDIO)",
                reason = "Needed to capture your spoken commands and voice confirmations.",
                status = if (hasRecordAudio(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (hasRecordAudio(context)) "Granted" else "Grant"
            ),
            PermissionItem(
                id = PermissionId.CALL_PHONE,
                title = "Direct Calling (CALL_PHONE)",
                reason = "Allows calling a single matched contact immediately without opening the dialer.",
                status = if (hasCallPhone(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (hasCallPhone(context)) "Granted" else "Grant"
            ),
            PermissionItem(
                id = PermissionId.OVERLAY,
                title = "Display Over Other Apps",
                reason = "Required for the floating voice bubble trigger on any screen.",
                status = if (hasOverlay(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (hasOverlay(context)) "Open" else "Enable"
            ),
            PermissionItem(
                id = PermissionId.READ_CONTACTS,
                title = "Contacts (READ_CONTACTS)",
                reason = "Resolves names like \"Mom\" or \"Rahul\" to phone numbers with disambiguation.",
                status = if (hasReadContacts(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (hasReadContacts(context)) "Granted" else "Grant"
            ),
            PermissionItem(
                id = PermissionId.POST_NOTIFICATIONS,
                title = "Notifications (Android 13+)",
                reason = "Shows the persistent foreground notification while the voice bubble is active.",
                status = if (hasPostNotifications(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (hasPostNotifications(context)) "Granted" else "Grant"
            ),
            PermissionItem(
                id = PermissionId.ACCESSIBILITY,
                title = "Accessibility Service",
                reason = "Hands-free WhatsApp Send button tap (strictly gated by your spoken confirmation).",
                status = accessibilityStatus,
                actionLabel = if (hasAccessibility(context)) "Open" else "Enable"
            ),
            PermissionItem(
                id = PermissionId.BATTERY_OPTIMIZATION,
                title = "Unrestricted Battery",
                reason = "Prevents OEM battery killers from stopping the floating bubble or Accessibility service.",
                status = if (isIgnoringBatteryOptimizations(context)) PermissionStatus.GRANTED else PermissionStatus.MISSING,
                actionLabel = if (isIgnoringBatteryOptimizations(context)) "Configured" else "Allow"
            )
        )
    }

    fun buildAppDetailsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}")
    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    fun buildOverlayIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}")
    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    fun buildAccessibilityIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

    fun buildBatteryOptimizationIntent(context: Context): Intent {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return if (direct.resolveActivity(context.packageManager) != null) {
            direct
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}
