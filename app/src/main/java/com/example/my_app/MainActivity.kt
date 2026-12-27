package com.example.my_app

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    // Use "http://10.0.2.2:8000/command" if testing on the Android Emulator.
    // Use "http://127.0.0.1:8000/command" if testing on a USB phone with `adb reverse tcp:8000 tcp:8000`.
    private val backendUrl = "http://127.0.0.1:8000/command"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private lateinit var speechRecognizer: SpeechRecognizer
    private lateinit var tts: TextToSpeech
    private lateinit var executor: ActionExecutor
    private lateinit var statusText: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) startListening()
        else statusText.text = "Grant mic, contacts, and call permissions to continue."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.tvStatus)
        val speakBtn = findViewById<Button>(R.id.btnSpeak)

        executor = ActionExecutor(this)
        tts = TextToSpeech(this) { if (it == TextToSpeech.SUCCESS) tts.language = Locale.US }
        setupSpeechRecognizer()

        speakBtn.setOnClickListener {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.CALL_PHONE,
                    Manifest.permission.READ_CONTACTS
                )
            )
        }
    }

    private fun setupSpeechRecognizer() {
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull() ?: return
                statusText.text = "You: $spoken"
                sendToPythonBrain(spoken)
            }
            override fun onError(error: Int) { statusText.text = "Speech error: $error" }
            override fun onReadyForSpeech(p: Bundle?) { statusText.text = "Listening..." }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { statusText.text = "Thinking..." }
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(type: Int, p: Bundle?) {}
        })
    }

    private fun startListening() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        speechRecognizer.startListening(intent)
    }

    private fun sendToPythonBrain(text: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val payload = JSONObject().put("text", text).toString()
                val req = Request.Builder()
                    .url(backendUrl)
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()

                val body = httpClient.newCall(req).execute().use { res ->
                    val textBody = res.body?.string() ?: ""
                    if (!res.isSuccessful) throw Exception("HTTP ${res.code}: $textBody")
                    textBody
                }

                val json = JSONObject(body)
                val speech = json.optString("speech", "Done.")
                val action = json.optString("action", "none")
                val params = json.optJSONObject("params") ?: JSONObject()

                withContext(Dispatchers.Main) {
                    val errorMsg = executor.execute(action, params)
                    val finalSpeech = errorMsg ?: speech
                    statusText.text = "Assistant: $finalSpeech"
                    tts.speak(finalSpeech, TextToSpeech.QUEUE_FLUSH, null, null)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { statusText.text = "Network error: ${e.message}" }
            }
        }
    }

    override fun onDestroy() {
        speechRecognizer.destroy()
        tts.shutdown()
        super.onDestroy()
    }
}