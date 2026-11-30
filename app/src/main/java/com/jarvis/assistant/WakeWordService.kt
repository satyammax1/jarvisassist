package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

class WakeWordService : Service() {

    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var useEnglish = false

    companion object {
        var isRunning = false
        var isPausedByMain = false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        startForegroundWakeNotification()
        mainHandler.post {
            setupRecognizer()
            scheduleListen(500)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun startForegroundWakeNotification() {
        val channelId = "jarvis_wakeword_channel"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "J.A.R.V.I.S. Hey Jarvis Background",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("J.A.R.V.I.S. Listening in Background")
            .setContentText("Say 'Hey Jarvis' anytime")
            .setSmallIcon(R.drawable.ic_jarvis_launcher)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1002, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1002, notification)
        }
    }

    private fun setupRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val heard = matches?.firstOrNull()?.lowercase(Locale.getDefault()) ?: ""
                if (heard.contains("jarvis") || heard.contains("जार्विस")) {
                    try {
                        ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                            .startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                    } catch (_: Exception) {}

                    val afterWake = heard
                        .replace("hey jarvis", "").replace("jarvis", "")
                        .replace("हे जार्विस", "").replace("जार्विस", "").trim()

                    val launch = Intent(this@WakeWordService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        putExtra("EXTRA_START_LIVE", true)
                        if (afterWake.length > 2) {
                            putExtra("EXTRA_DIRECT_COMMAND", afterWake)
                        }
                    }
                    startActivity(launch)
                    scheduleListen(3500)
                } else {
                    scheduleListen(450)
                }
            }

            override fun onError(error: Int) {
                if (error == 12 || error == 13) {
                    useEnglish = !useEnglish
                }
                scheduleListen(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200 else 650)
            }
        })
    }

    private fun scheduleListen(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (!isRunning) return@postDelayed
            if (isPausedByMain) {
                scheduleListen(1500)
                return@postDelayed
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (useEnglish) "en-IN" else "hi-IN")
            }
            try {
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                setupRecognizer()
                scheduleListen(1500)
            }
        }, delayMs)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep service alive even if user swipes the app away from Recents
        val enabled = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
            .getBoolean("wake_word_enabled", false)
        if (enabled) {
            val restart = Intent(applicationContext, WakeWordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restart)
            } else {
                startService(restart)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
    }
}
