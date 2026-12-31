package com.example.my_app

import android.Manifest
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated Readiness & Diagnostics screen showing:
 * - Live status of all 6 required permissions with one-tap deep links
 * - Permanent denial detection -> App Details Settings
 * - Android 13+ sideloaded APK Restricted Settings guidance
 * - OEM battery optimization warning
 * - Live backend /health indicator + configurable backend URL (no rebuild required)
 */
class ReadinessActivity : AppCompatActivity() {

    private lateinit var tvHealthPill: TextView
    private lateinit var tvHealthDetail: TextView
    private lateinit var etBackendUrl: EditText
    private lateinit var cardRestrictedHelper: MaterialCardView
    private lateinit var cardBatteryWarning: MaterialCardView
    private lateinit var layoutPermissionsList: LinearLayout

    private val runtimePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        renderPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_readiness)

        tvHealthPill = findViewById(R.id.tvHealthPill)
        tvHealthDetail = findViewById(R.id.tvHealthDetail)
        etBackendUrl = findViewById(R.id.etBackendUrl)
        cardRestrictedHelper = findViewById(R.id.cardRestrictedHelper)
        cardBatteryWarning = findViewById(R.id.cardBatteryWarning)
        layoutPermissionsList = findViewById(R.id.layoutPermissionsList)

        etBackendUrl.setText(AssistantConfig.getBackendBaseUrl(this))

        findViewById<Button>(R.id.btnPresetAdb).setOnClickListener {
            etBackendUrl.setText(AssistantConfig.DEFAULT_BACKEND_URL)
        }
        findViewById<Button>(R.id.btnPresetEmulator).setOnClickListener {
            etBackendUrl.setText(AssistantConfig.EMULATOR_BACKEND_URL)
        }
        findViewById<Button>(R.id.btnSaveAndPing).setOnClickListener {
            val saved = AssistantConfig.setBackendBaseUrl(this, etBackendUrl.text.toString())
            if (saved == null) {
                Toast.makeText(this, "Enter a valid http:// or https:// URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            etBackendUrl.setText(saved)
            pingBackend(saved)
        }
        findViewById<Button>(R.id.btnOpenAppInfo).setOnClickListener {
            runCatching { startActivity(PermissionManager.buildAppDetailsIntent(this)) }
        }
    }

    override fun onResume() {
        super.onResume()
        renderPermissions()
        pingBackend(AssistantConfig.getBackendBaseUrl(this))
    }

    private fun renderPermissions() {
        val items = PermissionManager.auditAll(this)
        val hasRestrictedAccessibility = items.any {
            it.id == PermissionManager.PermissionId.ACCESSIBILITY && it.status == PermissionStatus.RESTRICTED
        }
        cardRestrictedHelper.visibility = if (hasRestrictedAccessibility) View.VISIBLE else View.GONE
        cardBatteryWarning.visibility =
            if (!PermissionManager.isIgnoringBatteryOptimizations(this)) View.VISIBLE else View.GONE

        layoutPermissionsList.removeAllViews()
        val density = resources.displayMetrics.density
        for (item in items) {
            val card = MaterialCardView(this).apply {
                radius = 12f * density
                strokeWidth = (1f * density).toInt()
                strokeColor = when (item.status) {
                    PermissionStatus.GRANTED -> Color.parseColor("#10B981")
                    PermissionStatus.RESTRICTED -> Color.parseColor("#F59E0B")
                    PermissionStatus.MISSING -> Color.parseColor("#D1D5DB")
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10f * density).toInt() }
                layoutParams = lp
            }

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val p = (12f * density).toInt()
                setPadding(p, p, p, p)
            }

            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val titleTv = TextView(this).apply {
                text = item.title
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val (pillBg, pillFg, pillText) = when (item.status) {
                PermissionStatus.GRANTED -> Triple("#D1FAE5", "#065F46", "GRANTED")
                PermissionStatus.RESTRICTED -> Triple("#FEF3C7", "#92400E", "RESTRICTED")
                PermissionStatus.MISSING -> Triple("#FEE2E2", "#991B1B", "MISSING")
            }

            val pillTv = TextView(this).apply {
                text = pillText
                textSize = 10.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor(pillFg))
                setPadding((8f * density).toInt(), (3f * density).toInt(), (8f * density).toInt(), (3f * density).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 8f * density
                    setColor(Color.parseColor(pillBg))
                }
            }

            header.addView(titleTv)
            header.addView(pillTv)

            val reasonTv = TextView(this).apply {
                text = item.reason
                textSize = 12f
                setPadding(0, (4f * density).toInt(), 0, (6f * density).toInt())
            }

            val btn = Button(this).apply {
                text = item.actionLabel
                isEnabled = item.status != PermissionStatus.GRANTED ||
                    item.id == PermissionManager.PermissionId.ACCESSIBILITY ||
                    item.id == PermissionManager.PermissionId.OVERLAY
                setOnClickListener { handlePermissionAction(item.id) }
            }

            inner.addView(header)
            inner.addView(reasonTv)
            inner.addView(btn)
            card.addView(inner)
            layoutPermissionsList.addView(card)
        }
    }

    private fun handlePermissionAction(id: PermissionManager.PermissionId) {
        when (id) {
            PermissionManager.PermissionId.RECORD_AUDIO -> requestRuntimeOrOpenSettings(Manifest.permission.RECORD_AUDIO)
            PermissionManager.PermissionId.CALL_PHONE -> requestRuntimeOrOpenSettings(Manifest.permission.CALL_PHONE)
            PermissionManager.PermissionId.READ_CONTACTS -> requestRuntimeOrOpenSettings(Manifest.permission.READ_CONTACTS)
            PermissionManager.PermissionId.POST_NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    requestRuntimeOrOpenSettings(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            PermissionManager.PermissionId.OVERLAY -> {
                runCatching { startActivity(PermissionManager.buildOverlayIntent(this)) }
            }
            PermissionManager.PermissionId.ACCESSIBILITY -> {
                runCatching { startActivity(PermissionManager.buildAccessibilityIntent()) }
            }
            PermissionManager.PermissionId.BATTERY_OPTIMIZATION -> {
                runCatching { startActivity(PermissionManager.buildBatteryOptimizationIntent(this)) }
            }
        }
    }

    private fun requestRuntimeOrOpenSettings(permission: String) {
        if (PermissionManager.isPermanentlyDenied(this, permission)) {
            Toast.makeText(this, "Permission denied permanently. Enable it in App Info.", Toast.LENGTH_LONG).show()
            runCatching { startActivity(PermissionManager.buildAppDetailsIntent(this)) }
            return
        }
        PermissionManager.markRequested(this, permission)
        runtimePermLauncher.launch(permission)
    }

    private fun pingBackend(baseUrl: String) {
        tvHealthPill.text = "CHECKING"
        tvHealthPill.setTextColor(Color.parseColor("#92400E"))
        tvHealthPill.setBackgroundColor(Color.parseColor("#FEF3C7"))
        tvHealthDetail.text = "Pinging $baseUrl/health ..."

        lifecycleScope.launch(Dispatchers.IO) {
            val health = BackendClient.checkHealth(baseUrl)
            withContext(Dispatchers.Main) {
                AssistantRuntimeBus.setBackendOffline(!health.reachable)
                if (health.reachable) {
                    val keyNote = if (health.apiKeyLoaded) "API key loaded" else "API key missing (fast-path only)"
                    val providerLabel = health.provider.ifBlank { "unknown" }
                    tvHealthPill.text = if (health.apiKeyLoaded) "ONLINE" else "NO API KEY"
                    tvHealthPill.setTextColor(Color.parseColor(if (health.apiKeyLoaded) "#065F46" else "#92400E"))
                    tvHealthPill.setBackgroundColor(Color.parseColor(if (health.apiKeyLoaded) "#D1FAE5" else "#FEF3C7"))
                    tvHealthDetail.text = "Connected in ${health.latencyMs}ms • Provider: $providerLabel • Model: ${health.model} • $keyNote"
                } else {
                    tvHealthPill.text = "OFFLINE"
                    tvHealthPill.setTextColor(Color.parseColor("#991B1B"))
                    tvHealthPill.setBackgroundColor(Color.parseColor("#FEE2E2"))
                    tvHealthDetail.text = "Unreachable (${health.error ?: "timeout"}). Check ADB reverse or LAN IP."
                }
            }
        }
    }
}
