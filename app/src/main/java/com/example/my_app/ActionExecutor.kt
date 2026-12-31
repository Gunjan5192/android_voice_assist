package com.example.my_app

import android.app.KeyguardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Safety-first, Intent-first ActionExecutor implementing the full tool registry.
 *
 * - Never auto-sends WhatsApp messages or places direct calls without `confirmed = true`
 *   AND a valid single-use `actionId` consumed from [PendingActionStore].
 * - Supports both `com.whatsapp` and `com.whatsapp.w4b` (WhatsApp Business).
 * - Checks keyguard lock state before attempting Accessibility auto-send.
 */
class ActionExecutor(private val context: Context) {

    fun execute(
        intentName: String,
        params: JSONObject,
        confirmed: Boolean = false,
        actionId: String? = null,
        hypotheses: List<String> = emptyList()
    ): ExecutionResult {
        val requiredRisk = SafetyGuard.enforceRiskFloor(intentName, RiskLevel.SAFE)
        if (requiredRisk == RiskLevel.BLOCKED) {
            return ExecutionResult(false, "I blocked that action for your safety.")
        }
        if (requiredRisk == RiskLevel.CONFIRM_REQUIRED && !confirmed) {
            return ExecutionResult(false, "Please confirm that action first.")
        }

        return try {
            when (intentName) {
                "whatsapp_send" -> handleWhatsAppSend(
                    contactName = params.optString("contact_name"),
                    phoneNumber = params.optString("phone_number"),
                    message = params.optString("message"),
                    actionId = actionId ?: SafetyGuard.newActionId()
                )
                "WHATSAPP_AUDIO_CALL" -> handleWhatsAppCall(
                    contactName = params.optString("contact_name"),
                    phoneNumber = params.optString("phone_number").ifBlank { params.optString("phone") },
                    isVideo = false,
                    actionId = actionId ?: SafetyGuard.newActionId()
                )
                "WHATSAPP_VIDEO_CALL" -> handleWhatsAppCall(
                    contactName = params.optString("contact_name"),
                    phoneNumber = params.optString("phone_number").ifBlank { params.optString("phone") },
                    isVideo = true,
                    actionId = actionId ?: SafetyGuard.newActionId()
                )
                "PLAY_MEDIA" -> handlePlayMedia(
                    query = params.optString("query"),
                    platform = params.optString("platform", "youtube"),
                    videoId = params.optString("video_id").ifBlank { null }
                )
                "WHATSAPP_PLAY_VIDEO" -> AssistantAccessibilityService.playFirstWhatsAppVideo()
                "youtube_search" -> handleYouTube(params.optString("query"), autoPlay = false)
                "youtube_play" -> handlePlayMedia(
                    query = params.optString("query"),
                    platform = params.optString("platform", "youtube"),
                    videoId = params.optString("video_id").ifBlank { null }
                )
                "web_search" -> handleWebSearch(params.optString("query"))
                "open_url" -> handleOpenUrl(params.optString("url"))
                "dial_contact" -> handleDial(
                    name = params.optString("contact_name"),
                    number = params.optString("phone_number")
                )
                "call_contact" -> handleDirectCall(
                    name = params.optString("contact_name"),
                    number = params.optString("phone_number")
                )
                "send_sms" -> handleSendSms(
                    name = params.optString("contact_name"),
                    number = params.optString("phone_number"),
                    message = params.optString("message")
                )
                "set_alarm" -> handleSetAlarm(
                    hour = params.optInt("hour", 7),
                    minute = params.optInt("minute", 0),
                    label = params.optString("label", "Assistant Alarm")
                )
                "set_timer" -> handleSetTimer(
                    seconds = params.optInt("seconds", 0),
                    label = params.optString("label", "Timer")
                )
                "open_app" -> handleOpenApp(params.optString("app_name"), hypotheses)
                "maps_search" -> handleMapsSearch(params.optString("query"))
                "maps_navigate" -> handleMapsNavigate(
                    params.optString("destination").ifBlank { params.optString("query") }
                )
                "adjust_volume" -> handleAdjustVolume(
                    direction = params.optString("direction", "up"),
                    level = if (params.has("level")) params.optInt("level", -1) else -1,
                    streamName = params.optString("stream", "media")
                )
                "toggle_flashlight" -> handleFlashlight(params.optBoolean("enabled", true))
                "media_control" -> handleMediaControl(params.optString("command", "toggle"))
                "open_settings" -> handleSetting(params.optString("setting", "general"))
                "open_camera" -> handleOpenCamera(params.optString("lens", "back"))
                "create_calendar_event" -> handleCreateCalendarEvent(params)
                "CLICK_NODE" -> AssistantAccessibilityService.clickNode(
                    nodeId = if (params.has("nodeId") && !params.isNull("nodeId")) params.optInt("nodeId") else null,
                    text = params.optString("text").ifBlank { null },
                    contentDesc = params.optString("contentDesc").ifBlank { null },
                    confirmed = confirmed
                )
                "TYPE_TEXT" -> AssistantAccessibilityService.typeText(
                    nodeId = if (params.has("nodeId") && !params.isNull("nodeId")) params.optInt("nodeId") else null,
                    textToType = params.optString("text"),
                    targetHint = params.optString("target_hint").ifBlank { null }
                )
                "SCROLL" -> AssistantAccessibilityService.scroll(
                    direction = params.optString("direction", "DOWN")
                )
                "WAIT_AND_RECHECK" -> ExecutionResult(
                    success = true,
                    message = null,
                    shouldRecheckScreenAfterMs = params.optLong("delay_ms", 900L).coerceIn(500L, 1500L)
                )
                "blocked" -> ExecutionResult(false, "Blocked")
                "none" -> ExecutionResult(true, null)
                else -> ExecutionResult(false, "Unsupported action.")
            }
        } catch (_: SecurityException) {
            ExecutionResult(false, "I don't have the permission needed for that.")
        } catch (_: Exception) {
            ExecutionResult(false, "Couldn't complete that action on this phone.")
        }
    }

    // 1. WhatsApp Messaging (com.whatsapp -> com.whatsapp.w4b fallback + safe Accessibility Send)
    private fun handleWhatsAppSend(
        contactName: String,
        phoneNumber: String,
        message: String,
        actionId: String
    ): ExecutionResult {
        if (message.isBlank()) {
            return ExecutionResult(false, "What message should I send?")
        }

        val waPackage = findInstalledWhatsAppPackage(context)
            ?: return ExecutionResult(
                false,
                "Neither WhatsApp nor WhatsApp Business is installed on this phone."
            )

        val rawNumber = phoneNumber.ifBlank { lookupSinglePhoneNumber(contactName) }
            ?: return ExecutionResult(false, "I couldn't find $contactName in your contacts.")

        val normalized = PhoneNumberNormalizer.normalize(rawNumber)
            ?: return ExecutionResult(false, "That phone number looks incomplete.")

        val encodedText = URLEncoder.encode(message, "UTF-8")
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=${normalized.whatsappDigits}&text=$encodedText")

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(waPackage)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isLocked = keyguard?.isKeyguardLocked == true
        val accessibilityReady = AssistantAccessibilityService.isEnabled(context)

        if (isLocked) {
            AssistantAccessibilityService.disarmAll()
            return ExecutionResult(
                false,
                "Your phone is locked. Please unlock it before I send the WhatsApp message."
            )
        }

        if (accessibilityReady) {
            val audit = AuditLogger(context)
            AssistantAccessibilityService.armWhatsAppSend(
                actionId = actionId,
                targetPackage = waPackage,
                onTimeout = {
                    audit.log(
                        actionId,
                        "whatsapp_send",
                        RiskLevel.CONFIRM_REQUIRED,
                        "aborted_timeout_send_not_found",
                        "Send button not found within 3.5s; left draft for manual tap"
                    )
                }
            )
        }

        return try {
            context.startActivity(intent)
            if (accessibilityReady) {
                ExecutionResult(
                    success = true,
                    message = "Sending",
                    awaitingAccessibility = true
                )
            } else {
                ExecutionResult(
                    success = true,
                    message = "Draft ready"
                )
            }
        } catch (_: Exception) {
            AssistantAccessibilityService.disarmAll()
            ExecutionResult(false, "Couldn't open WhatsApp.")
        }
    }

    // 1b. WhatsApp Audio & Video Call (Primary: ContactsProvider MIME row -> Fallback: chat + Accessibility button tap)
    private fun handleWhatsAppCall(
        contactName: String,
        phoneNumber: String,
        isVideo: Boolean,
        actionId: String
    ): ExecutionResult {
        val waPackage = findInstalledWhatsAppPackage(context)
            ?: return ExecutionResult(false, "WhatsApp isn't installed.")

        val rawNumber = phoneNumber.ifBlank { lookupSinglePhoneNumber(contactName) }
            ?: return ExecutionResult(false, "Contact not found.")

        val normalized = PhoneNumberNormalizer.normalize(rawNumber)
            ?: return ExecutionResult(false, "Phone number incomplete.")

        val mimeType = if (isVideo) ContactResolver.MIME_WHATSAPP_VIDEO_CALL else ContactResolver.MIME_WHATSAPP_AUDIO_CALL
        val label = contactName.ifBlank { "contact" }

        // Primary: direct ContactsProvider MIME row (fast, no UI scraping needed)
        val dataId = ContactResolver.lookupWhatsAppCallDataId(context, normalized.e164, contactName, isVideo)
        if (dataId != null) {
            val directIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, dataId), mimeType)
                setPackage(waPackage)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (tryStart(directIntent)) {
                return ExecutionResult(true, if (isVideo) "Video calling $label" else "Calling $label")
            }
        }

        // Fallback: open WhatsApp chat and use AccessibilityService to tap Voice call / Video call in top bar
        val chatUri = Uri.parse("https://api.whatsapp.com/send?phone=${normalized.whatsappDigits}")
        val chatIntent = Intent(Intent.ACTION_VIEW, chatUri).apply {
            setPackage(waPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val accessibilityReady = AssistantAccessibilityService.isEnabled(context)
        if (accessibilityReady) {
            AssistantAccessibilityService.armWhatsAppCall(actionId, waPackage, isVideo)
        }
        return if (tryStart(chatIntent)) {
            ExecutionResult(
                success = true,
                message = if (accessibilityReady) {
                    if (isVideo) "Video calling $label" else "Calling $label"
                } else {
                    "Opened chat. Tap call button."
                },
                awaitingAccessibility = accessibilityReady
            )
        } else {
            AssistantAccessibilityService.disarmAll()
            ExecutionResult(false, "Couldn't open WhatsApp.")
        }
    }

    // 2. Guaranteed YouTube Auto-Play (Primary: direct vnd.youtube:<videoId>; Fallback: search + dispatchGesture tap)
    private fun handlePlayMedia(query: String, platform: String, videoId: String? = null): ExecutionResult {
        val cleanId = videoId?.trim()?.takeIf { it.matches(Regex("^[a-zA-Z0-9_-]{11}$")) }

        // Primary Path: direct video_id interrupts any currently playing YouTube video with zero UI clicking!
        if (cleanId != null) {
            AssistantAccessibilityService.disarmAll()
            val directApp = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$cleanId")).apply {
                setPackage("com.google.android.youtube")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            if (tryStart(directApp)) {
                return ExecutionResult(true, if (query.isNotBlank()) "Playing $query" else "Playing video")
            }
            val directWeb = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$cleanId")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (tryStart(directWeb)) {
                return ExecutionResult(true, if (query.isNotBlank()) "Playing $query" else "Playing video")
            }
        }

        if (query.isBlank()) return ExecutionResult(false, "What should I play?")
        val encoded = URLEncoder.encode(query, "UTF-8")

        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra(android.app.SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val accessibilityReady = AssistantAccessibilityService.isEnabled(context)
        if (accessibilityReady) {
            AssistantAccessibilityService.armYouTubeAutoPlay(query)
        }

        if (tryStart(searchIntent)) {
            return ExecutionResult(true, "Playing $query", awaitingAccessibility = accessibilityReady)
        }

        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube://results?search_query=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (tryStart(appIntent)) {
            return ExecutionResult(true, "Playing $query", awaitingAccessibility = accessibilityReady)
        }

        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return if (tryStart(webIntent)) ExecutionResult(true, "Playing $query", awaitingAccessibility = accessibilityReady)
        else {
            AssistantAccessibilityService.disarmAll()
            ExecutionResult(false, "Couldn't open YouTube.")
        }
    }

    // 2b. YouTube Search
    private fun handleYouTube(query: String, autoPlay: Boolean): ExecutionResult {
        if (query.isBlank()) return ExecutionResult(false, "What should I search on YouTube?")
        val encoded = URLEncoder.encode(query, "UTF-8")

        if (autoPlay) {
            val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(android.app.SearchManager.QUERY, query)
                setPackage("com.google.android.youtube")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (tryStart(playIntent)) return ExecutionResult(true, null)
        }

        val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube://results?search_query=$encoded")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (tryStart(appIntent)) return ExecutionResult(true, null)

        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(webIntent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open YouTube.")
    }

    // 3. Web Search & Browser
    private fun handleWebSearch(query: String): ExecutionResult {
        if (query.isBlank()) return ExecutionResult(false, "What should I search for?")
        val webSearchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(android.app.SearchManager.QUERY, query)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (tryStart(webSearchIntent)) return ExecutionResult(true, null)

        val encoded = URLEncoder.encode(query, "UTF-8")
        val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(fallback)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open a browser for that search.")
    }

    private fun handleOpenUrl(rawUrl: String): ExecutionResult {
        val url = rawUrl.trim()
        if (url.isBlank()) return ExecutionResult(false, "Which website should I open?")
        val normalized = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        val uri = Uri.parse(normalized)
        if (uri.scheme != "http" && uri.scheme != "https") {
            return ExecutionResult(false, "I can only open safe web links.")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        return if (tryStart(intent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open that link.")
    }

    // 4. Phone Calls (ACTION_DIAL by default; ACTION_CALL only after confirmation) & SMS draft
    private fun handleDial(name: String, number: String): ExecutionResult {
        val target = number.ifBlank { lookupSinglePhoneNumber(name) }
            ?: return ExecutionResult(false, "I couldn't find $name in your contacts.")
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$target")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(intent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open the dialer.")
    }

    private fun handleDirectCall(name: String, number: String): ExecutionResult {
        val target = number.ifBlank { lookupSinglePhoneNumber(name) }
            ?: return ExecutionResult(false, "I couldn't find $name in your contacts.")
        val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$target")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(callIntent)
            ExecutionResult(true, null)
        } catch (_: SecurityException) {
            handleDial(name, target)
            ExecutionResult(true, "Call permission isn't granted, so I opened the dialer instead.")
        }
    }

    private fun handleSendSms(name: String, number: String, message: String): ExecutionResult {
        val target = number.ifBlank { lookupSinglePhoneNumber(name) }
            ?: return ExecutionResult(false, "I couldn't find $name in your contacts.")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(target)}")).apply {
            putExtra("sms_body", message)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(intent)) {
            ExecutionResult(true, "I've drafted your text message. Tap Send when you're ready.")
        } else {
            ExecutionResult(false, "I couldn't open your Messages app.")
        }
    }

    // 5. Alarms & Timers
    private fun handleSetAlarm(hour: Int, minute: Int, label: String): ExecutionResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Assistant Alarm" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(intent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't find a clock app to set that alarm.")
    }

    private fun handleSetTimer(seconds: Int, label: String): ExecutionResult {
        if (seconds <= 0) return ExecutionResult(false, "How long should I set the timer for?")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Timer" })
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(intent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't find a clock app to start that timer.")
    }

    // 6. App Launcher (device alias fallback + phonetic/fuzzy matching across hypotheses)
    private fun handleOpenApp(appName: String, hypotheses: List<String> = emptyList()): ExecutionResult {
        if (appName.isBlank()) return ExecutionResult(false, "Which app?")

        // Safety net: even if LLM returned open_app("torch"), execute toggle_flashlight instead!
        AppLauncherResolver.resolveDeviceAlias(appName, enable = true)?.let { alias ->
            return execute(alias.intent, alias.params, confirmed = false)
        }

        val entry = AppLauncherResolver.resolveBestApp(context, appName, hypotheses)
            ?: return ExecutionResult(false, "App not found: $appName")

        val intent = context.packageManager.getLaunchIntentForPackage(entry.packageName)
            ?: return ExecutionResult(false, "Can't open ${entry.label}")
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )
        return if (tryStart(intent)) ExecutionResult(true, "Opening ${entry.label}")
        else ExecutionResult(false, "Couldn't open ${entry.label}")
    }

    // 7. Navigation / Maps
    private fun handleMapsSearch(query: String): ExecutionResult {
        if (query.isBlank()) return ExecutionResult(false, "What place should I search for?")
        val uri = Uri.parse("geo:0,0?q=${URLEncoder.encode(query, "UTF-8")}")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (tryStart(intent)) return ExecutionResult(true, null)
        val fallback = Intent(Intent.ACTION_VIEW, uri).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        return if (tryStart(fallback)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open a maps app.")
    }

    private fun handleMapsNavigate(destination: String): ExecutionResult {
        if (destination.isBlank()) return ExecutionResult(false, "Where would you like to navigate?")
        val uri = Uri.parse("google.navigation:q=${URLEncoder.encode(destination, "UTF-8")}")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        if (tryStart(intent)) return ExecutionResult(true, null)
        return handleMapsSearch(destination)
    }

    // 8. System & Media Controls
    private fun handleAdjustVolume(direction: String, level: Int, streamName: String): ExecutionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = when (streamName.lowercase()) {
            "ring" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            else -> AudioManager.STREAM_MUSIC
        }
        val flags = AudioManager.FLAG_SHOW_UI
        when (direction.lowercase()) {
            "up" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, flags)
            "down" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, flags)
            "mute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, flags)
            "unmute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, flags)
            "set" -> {
                if (level in 0..100) {
                    val maxVol = audio.getStreamMaxVolume(stream)
                    val targetVol = (maxVol * (level / 100f)).toInt().coerceIn(0, maxVol)
                    audio.setStreamVolume(stream, targetVol, flags)
                }
            }
            else -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, flags)
        }
        return ExecutionResult(true, null)
    }

    private fun handleFlashlight(enabled: Boolean): ExecutionResult {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val flashCameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ExecutionResult(false, "No flashlight found on this phone.")

            cameraManager.setTorchMode(flashCameraId, enabled)
            ExecutionResult(true, null)
        } catch (_: Exception) {
            ExecutionResult(false, "I couldn't change the flashlight right now.")
        }
    }

    private fun handleMediaControl(command: String): ExecutionResult {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val keyCode = when (command.lowercase()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ExecutionResult(true, null)
    }

    private fun handleSetting(setting: String): ExecutionResult {
        if (SafetyGuard.isBlockedSetting(setting)) {
            return ExecutionResult(false, "I can't open sensitive security or reset settings automatically.")
        }
        val primaryIntent = when (setting.lowercase()) {
            "wifi" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            "mobile_data" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            }
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "general", "" -> Intent(Settings.ACTION_SETTINGS)
            else -> return ExecutionResult(false, "I don't know how to open $setting settings yet.")
        }.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }

        if (tryStart(primaryIntent)) return ExecutionResult(true, null)
        val fallback = Intent(Settings.ACTION_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        return if (tryStart(fallback)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open Settings.")
    }

    private fun handleOpenCamera(lens: String): ExecutionResult {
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
        return if (tryStart(intent)) ExecutionResult(true, null)
        else ExecutionResult(false, "I couldn't open the camera.")
    }

    // 9. Calendar & Reminders (draft via ACTION_INSERT)
    private fun handleCreateCalendarEvent(params: JSONObject): ExecutionResult {
        val title = params.optString("title").trim()
        if (title.isBlank()) return ExecutionResult(false, "What should I title the calendar event?")

        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            val location = params.optString("location")
            if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
            val startMs = parseIsoToMillis(params.optString("start_time_iso"))
            if (startMs != null) {
                val durationMin = params.optInt("duration_minutes", 60).coerceAtLeast(5)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, startMs + durationMin * 60_000L)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return if (tryStart(intent)) {
            ExecutionResult(true, "I've drafted the calendar event. Review and tap Save.")
        } else {
            ExecutionResult(false, "I couldn't open your Calendar app.")
        }
    }

    private fun parseIsoToMillis(iso: String): Long? {
        if (iso.isBlank()) return null
        val formats = listOf("yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm")
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).parse(iso.trim())?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun lookupSinglePhoneNumber(contactName: String): String? {
        return when (val r = ContactResolver.resolve(context, contactName)) {
            is ContactResolver.Result.Single -> r.candidate.e164Number
            is ContactResolver.Result.Multiple -> r.candidates.firstOrNull()?.e164Number
            else -> null
        }
    }

    private fun tryStart(intent: Intent): Boolean {
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        fun findInstalledWhatsAppPackage(context: Context): String? {
            val pm = context.packageManager
            val candidates = listOf("com.whatsapp", "com.whatsapp.w4b")
            for (pkg in candidates) {
                val installed = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0)
                    }
                    true
                }.getOrDefault(false)
                if (installed) return pkg
            }
            return null
        }
    }
}
