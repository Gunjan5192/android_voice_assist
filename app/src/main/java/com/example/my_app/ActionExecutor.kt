package com.example.my_app

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import org.json.JSONObject

class ActionExecutor(private val context: Context) {

    fun execute(action: String, params: JSONObject): String? {
        return when (action) {
            "call_contact" -> handleCall(
                name = params.optString("contact_name"),
                number = params.optString("phone_number")
            )
            "open_app" -> handleOpenApp(params.optString("app_name"))
            "set_alarm" -> handleSetAlarm(
                hour = params.optInt("hour", 7),
                minute = params.optInt("minute", 0),
                label = params.optString("label", "Assistant Alarm")
            )
            "toggle_flashlight" -> handleFlashlight(params.optBoolean("enabled", true))
            "toggle_setting" -> handleSetting(params.optString("setting"))
            "open_camera" -> handleOpenCamera(params.optString("lens", "back"))
            else -> null
        }
    }

    private fun handleFlashlight(enabled: Boolean): String? {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val flashCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                        chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "No flashlight found on this phone."

            cameraManager.setTorchMode(flashCameraId, enabled)
            null
        } catch (e: Exception) {
            "I couldn't change the flashlight right now."
        }
    }

    private fun handleSetting(setting: String): String? {
        val primaryIntent = when (setting.lowercase()) {
            "wifi" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_WIFI)
                } else {
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                }
            }
            "mobile_data" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                } else {
                    Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
                }
            }
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            else -> return "I don't know how to open $setting settings yet."
        }.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

        return try {
            context.startActivity(primaryIntent)
            null
        } catch (e: Exception) {
            val fallback = when (setting.lowercase()) {
                "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
                "mobile_data" -> Intent(Settings.ACTION_WIRELESS_SETTINGS)
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                else -> Intent(Settings.ACTION_SETTINGS)
            }.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
            context.startActivity(fallback)
            null
        }
    }

    private fun handleOpenCamera(lens: String): String? {
        val isFront = lens.equals("front", ignoreCase = true)
        val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (isFront) {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                putExtra("com.google.assistant.extra.USE_FRONT_CAMERA", true)
            } else {
                putExtra("android.intent.extras.CAMERA_FACING", 0)
                putExtra("android.intent.extras.LENS_FACING_BACK", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", false)
                putExtra("com.google.assistant.extra.USE_FRONT_CAMERA", false)
            }
        }
        return try {
            context.startActivity(intent)
            null
        } catch (e: Exception) {
            "I couldn't open the camera."
        }
    }

    private fun handleCall(name: String, number: String): String? {
        val targetNumber = number.ifBlank { lookupPhoneNumber(name) }
            ?: return "I couldn't find $name in your contacts."

        val callIntent = Intent(Intent.ACTION_CALL).apply {
            data = Uri.parse("tel:$targetNumber")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(callIntent)
        return null
    }

    private fun lookupPhoneNumber(contactName: String): String? {
        if (contactName.isBlank()) return null
        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$contactName%"),
            null
        )
        cursor?.use {
            if (it.moveToFirst()) return it.getString(0)
        }
        return null
    }

    private fun handleOpenApp(appName: String): String? {
        val pm = context.packageManager
        val launchable = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        val match = launchable.firstOrNull {
            it.loadLabel(pm).toString().contains(appName, ignoreCase = true)
        } ?: return "I couldn't find an app named $appName."

        val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
        intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return null
    }

    private fun handleSetAlarm(hour: Int, minute: Int, label: String): String? {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
        return null
    }
}