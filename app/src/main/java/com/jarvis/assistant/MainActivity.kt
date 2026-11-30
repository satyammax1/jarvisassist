package com.jarvis.assistant

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.DocumentsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.view.KeyEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var statusText: TextView
    private lateinit var micButton: Button
    private lateinit var stopSpeakBtn: Button
    private lateinit var wakeWordBtn: Button
    private lateinit var pdfFolderBtn: Button
    private lateinit var floatingBubbleBtn: Button
    private lateinit var accessibilityBtn: Button
    private lateinit var commandEditText: EditText
    private lateinit var sendCmdBtn: Button
    private lateinit var tts: TextToSpeech

    private var speechRecognizer: SpeechRecognizer? = null
    private var isLiveMode = false
    private var isListeningNow = false
    private var useEnglishFallback = false
    private var activeQuizAnswer: String? = null
    private var focusTimer: CountDownTimer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Continuous Chunked PDF / Guide Reader State
    private var isContinuousReading = false
    private var isSpeakingGuide = false
    private var readingPdfUri: Uri? = null
    private var readingPdfTitle: String = ""
    private var readingCurrentPage = 1
    private var readingTotalPages = 1
    private val speechChunkQueue = mutableListOf<String>()

    private val requiredPermissions: Array<String> by lazy {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        perms.toTypedArray()
    }

    private val popupSpeechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val command = matches?.firstOrNull()?.lowercase(Locale.getDefault()) ?: ""
            if (command.isNotEmpty()) processCommand(command)
        }
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val treeUri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}

            getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("pdf_folder_uri", treeUri.toString())
                .apply()

            updatePdfFolderButtonState()
            val count = getPdfFilesFromLinkedFolder()?.size ?: 0
            speak("लाइब्रेरी लिंक हो गई है, सर। आपके फोल्डर में $count पीडीएफ किताबें मिली हैं।")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        PDFBoxResourceLoader.init(applicationContext)

        statusText = findViewById(R.id.statusText)
        micButton = findViewById(R.id.micButton)
        stopSpeakBtn = findViewById(R.id.stopSpeakBtn)
        wakeWordBtn = findViewById(R.id.wakeWordBtn)
        pdfFolderBtn = findViewById(R.id.pdfFolderBtn)
        floatingBubbleBtn = findViewById(R.id.floatingBubbleBtn)
        accessibilityBtn = findViewById(R.id.accessibilityBtn)
        commandEditText = findViewById(R.id.commandEditText)
        sendCmdBtn = findViewById(R.id.sendCmdBtn)

        tts = TextToSpeech(this, this)
        setupSilentSpeechRecognizer()
        requestNeededPermissions()

        if (isWakeWordSavedEnabled() && !WakeWordService.isRunning &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            startBackgroundWakeWordService()
        }

        micButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                return@setOnClickListener
            }

            stopContinuousReadingOnly()
            if (isLiveMode) {
                stopLiveMode("लाइव मोड बंद कर दिया है सर।")
            } else {
                isLiveMode = true
                updateMicButtonUI()
                val readyLines = listOf(
                    "जी सर, पूरा ध्यान आप पर है। फरमाइए।",
                    "ऑनलाइन और तैयार हूँ सर, बोलिए क्या हुक्म है?",
                    "सुन रहा हूँ सर, आज कौन सा मिशन है?"
                )
                speak(readyLines.random())
            }
        }

        wakeWordBtn.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                return@setOnClickListener
            }
            toggleBackgroundWakeWord()
        }

        stopSpeakBtn.setOnClickListener {
            activeQuizAnswer = null
            stopContinuousReadingOnly()
            stopLiveMode("ठीक है सर, रुक गया हूँ।")
        }

        sendCmdBtn.setOnClickListener {
            val rawTyped = commandEditText.text.toString().trim()
            if (rawTyped.isNotEmpty()) {
                commandEditText.text.clear()
                if (rawTyped.lowercase(Locale.getDefault()).startsWith("set api key ")) {
                    val key = rawTyped.substringAfter("set api key ").replace("\\s+".toRegex(), "").trim()
                    getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
                        .edit().putString("gemini_api_key", key).apply()
                    speak("एडवांस एआई की सेव हो गई है सर।")
                } else {
                    processCommand(rawTyped.lowercase(Locale.getDefault()))
                }
            }
        }

        pdfFolderBtn.setOnClickListener {
            stopContinuousReadingOnly()
            isLiveMode = false
            updateMicButtonUI()
            speak("कृपया वह फोल्डर चुनें जहाँ आपकी किताबें रखी हैं, सर।")
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            folderPickerLauncher.launch(intent)
        }

        floatingBubbleBtn.setOnClickListener { toggleFloatingBubble() }

        accessibilityBtn.setOnClickListener {
            if (JarvisAccessibilityService.instance != null) {
                speak("सिस्टम कंट्रोल पहले से पूरी तरह एक्टिव है, सर।")
            } else {
                speak("एक्सेसिबिलिटी सेटिंग्स खोल रहा हूँ सर। कृपया जार्विस को चालू कर दें।")
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val directCmd = intent.getStringExtra("EXTRA_DIRECT_COMMAND")
        if (!directCmd.isNullOrBlank()) {
            isLiveMode = true
            updateMicButtonUI()
            processCommand(directCmd)
        } else if (intent.getBooleanExtra("EXTRA_START_LIVE", false)) {
            stopContinuousReadingOnly()
            isLiveMode = true
            updateMicButtonUI()
            speak("जी सर, मैं हाज़िर हूँ। बोलिए।")
        }
    }

    override fun onResume() {
        super.onResume()
        WakeWordService.isPausedByMain = true
        updateAccessibilityButtonState()
        updatePdfFolderButtonState()
        updateFloatingBubbleButtonState()
        updateWakeWordButtonState()
        updateMicButtonUI()
    }

    override fun onPause() {
        super.onPause()
        isListeningNow = false
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        WakeWordService.isPausedByMain = false
    }

    private fun isWakeWordSavedEnabled(): Boolean {
        return getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
            .getBoolean("wake_word_enabled", false)
    }

    private fun startBackgroundWakeWordService() {
        val svcIntent = Intent(this, WakeWordService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
    }

    private fun toggleBackgroundWakeWord() {
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        if (isWakeWordSavedEnabled() || WakeWordService.isRunning) {
            prefs.edit().putBoolean("wake_word_enabled", false).apply()
            stopService(Intent(this, WakeWordService::class.java))
            speak("बैकग्राउंड हे जार्विस मोड बंद कर दिया गया है, सर।")
        } else {
            prefs.edit().putBoolean("wake_word_enabled", true).apply()
            startBackgroundWakeWordService()
            speak("बैकग्राउंड हे जार्विस मोड चालू है सर। अब ऐप बंद करने पर भी मैं आपकी आवाज़ सुनूँगा।")
        }
        mainHandler.postDelayed({ updateWakeWordButtonState() }, 300)
    }

    private fun toggleFloatingBubble() {
        if (!Settings.canDrawOverlays(this)) {
            speak("कृपया जार्विस को स्क्रीन के ऊपर दिखने की परमिशन दें, सर।")
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        val serviceIntent = Intent(this, FloatingJarvisService::class.java)
        if (FloatingJarvisService.isRunning) {
            stopService(serviceIntent)
            speak("फ्लोटिंग आइकन छुपा दिया है, सर।")
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            speak("फ्लोटिंग आर्क रिएक्टर स्क्रीन पर तैनात है, सर।")
        }
        mainHandler.postDelayed({ updateFloatingBubbleButtonState() }, 300)
    }

    private fun updateWakeWordButtonState() {
        val active = isWakeWordSavedEnabled() || WakeWordService.isRunning
        if (active) {
            wakeWordBtn.text = "Hey Jarvis: ON"
            wakeWordBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0D4735"))
            wakeWordBtn.setTextColor(Color.parseColor("#69F0AE"))
        } else {
            wakeWordBtn.text = "Hey Jarvis: OFF"
            wakeWordBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10253F"))
            wakeWordBtn.setTextColor(Color.parseColor("#00F0FF"))
        }
    }

    private fun updateFloatingBubbleButtonState() {
        if (FloatingJarvisService.isRunning) {
            floatingBubbleBtn.text = "Bubble: ON"
            floatingBubbleBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0D4735"))
            floatingBubbleBtn.setTextColor(Color.parseColor("#69F0AE"))
        } else {
            floatingBubbleBtn.text = "Bubble: OFF"
            floatingBubbleBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10253F"))
            floatingBubbleBtn.setTextColor(Color.parseColor("#00F0FF"))
        }
    }

    private fun stopContinuousReadingOnly() {
        isContinuousReading = false
        isSpeakingGuide = false
        speechChunkQueue.clear()
    }

    private fun stopLiveMode(message: String) {
        isLiveMode = false
        isListeningNow = false
        stopContinuousReadingOnly()
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        tts.stop()
        updateMicButtonUI()
        statusText.text = message
    }

    private fun updateMicButtonUI() {
        if (isLiveMode) {
            micButton.text = if (isListeningNow) "LISTENING..." else "LIVE: ON"
            micButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10B981"))
            micButton.setTextColor(Color.parseColor("#050B14"))
        } else {
            micButton.text = "SPEAK"
            micButton.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#00B8D4"))
            micButton.setTextColor(Color.parseColor("#050B14"))
        }
    }

    private fun setupSilentSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            statusText.text = "Silent mic unavailable; popup mode ready."
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListeningNow = true
                updateMicButtonUI()
                statusText.text = "सुन रहा हूँ, सर... बोलिए!"
            }

            override fun onBeginningOfSpeech() {
                statusText.text = "आवाज़ मिल रही है..."
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (!partial.isNullOrBlank()) {
                    statusText.text = "सुन रहा हूँ: \"$partial\""
                }
            }

            override fun onResults(results: Bundle?) {
                isListeningNow = false
                updateMicButtonUI()
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val heard = matches?.firstOrNull()?.lowercase(Locale.getDefault()) ?: ""
                if (heard.isNotEmpty()) processCommand(heard)
                else if (isLiveMode) scheduleNextListen(400)
            }

            override fun onError(error: Int) {
                isListeningNow = false
                updateMicButtonUI()
                if (!isLiveMode) return

                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                        statusText.text = "कुछ सुनाई नहीं दिया, फिर से सुन रहा हूँ..."
                        scheduleNextListen(450)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleNextListen(900)
                    12, 13 -> {
                        if (!useEnglishFallback) {
                            useEnglishFallback = true
                            statusText.text = "Switching voice listener to English (India)..."
                            scheduleNextListen(400)
                        } else {
                            isLiveMode = false
                            updateMicButtonUI()
                            speak("सर, कृपया Google App में Offline Speech Pack डाउनलोड करें।")
                        }
                    }
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        isLiveMode = false
                        updateMicButtonUI()
                        launchVoicePopup()
                    }
                    else -> {
                        statusText.text = "Mic error ($error), retrying..."
                        scheduleNextListen(800)
                    }
                }
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                isListeningNow = false
                updateMicButtonUI()
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun scheduleNextListen(delayMs: Long) {
        if (!isLiveMode) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (isLiveMode && !tts.isSpeaking && !isContinuousReading && !isSpeakingGuide) {
                startSilentListening()
            }
        }, delayMs)
    }

    private fun launchVoicePopup() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (useEnglishFallback) "en-IN" else "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "जार्विस को बोलें...")
        }
        try {
            popupSpeechLauncher.launch(intent)
        } catch (_: Exception) {
            speak("वॉइस सर्विस उपलब्ध नहीं है, कृपया नीचे टाइप करें।")
        }
    }

    private fun startSilentListening() {
        if (speechRecognizer == null) {
            launchVoicePopup()
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (useEnglishFallback) "en-IN" else "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        try {
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            launchVoicePopup()
        }
    }

    private fun updatePdfFolderButtonState() {
        val savedUri = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
            .getString("pdf_folder_uri", null)
        if (savedUri != null) {
            pdfFolderBtn.text = "PDF Folder: LINKED (Tap to Change)"
            pdfFolderBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0D4735"))
            pdfFolderBtn.setTextColor(Color.parseColor("#69F0AE"))
        } else {
            pdfFolderBtn.text = "Select PDF Folder"
            pdfFolderBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10253F"))
            pdfFolderBtn.setTextColor(Color.parseColor("#00F0FF"))
        }
    }

    private fun updateAccessibilityButtonState() {
        if (JarvisAccessibilityService.instance != null) {
            accessibilityBtn.text = "System Control: ACTIVE"
            accessibilityBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0D4735"))
            accessibilityBtn.setTextColor(Color.parseColor("#69F0AE"))
        } else {
            accessibilityBtn.text = "Enable System Control (Accessibility)"
            accessibilityBtn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#10253F"))
            accessibilityBtn.setTextColor(Color.parseColor("#00F0FF"))
        }
    }

    private fun requestNeededPermissions() {
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }
    }

    private fun getSmartStartupGreeting(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when (hour) {
            in 5..11 -> "गुड मॉर्निंग सर। सभी सिस्टम ऑनलाइन हैं—बताइए आज कौन सा चैप्टर शुरू करना है?"
            in 12..16 -> "गुड आफ्टरनून सर। जार्विस आपकी सेवा में तैयार है। बताइए क्या हुक्म है?"
            in 17..21 -> "गुड इवनिंग सर। उम्मीद है दिन अच्छा रहा होगा—चलिए थोड़ा काम या पढ़ाई निपटाते हैं।"
            else -> "इतनी रात को भी जाग रहे हैं सर? लगता है टोनी स्टार्क की तरह देर रात तक मेहनत चल रही है।"
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val hiResult = tts.setLanguage(Locale("hi", "IN"))
            if (hiResult == TextToSpeech.LANG_MISSING_DATA || hiResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.language = Locale("en", "IN")
            }
            tts.setSpeechRate(0.96f)
            tts.setPitch(0.92f)

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        if (utteranceId == "GUIDE_CHUNK" && isSpeakingGuide) {
                            if (speechChunkQueue.isNotEmpty()) {
                                speakNextGuideChunk()
                            } else {
                                isSpeakingGuide = false
                                if (isLiveMode) scheduleNextListen(400)
                            }
                        } else if (utteranceId == "PDF_CHUNK" && isContinuousReading) {
                            if (speechChunkQueue.isNotEmpty()) {
                                speakNextQueuedChunk()
                            } else {
                                readingCurrentPage++
                                if (readingCurrentPage <= readingTotalPages) {
                                    saveAudiobookProgress()
                                    loadAndSpeakCurrentPdfPage()
                                } else {
                                    isContinuousReading = false
                                    speak("मुबारक हो सर, $readingPdfTitle किताब पूरी हो गई है!")
                                }
                            }
                        } else if (isLiveMode && !isContinuousReading && !isSpeakingGuide) {
                            scheduleNextListen(350)
                        }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        if (utteranceId == "GUIDE_CHUNK") {
                            isSpeakingGuide = false
                        } else if (utteranceId == "PDF_CHUNK" && isContinuousReading) {
                            if (speechChunkQueue.isNotEmpty()) speakNextQueuedChunk()
                            else isContinuousReading = false
                        } else if (isLiveMode && !isContinuousReading) {
                            scheduleNextListen(500)
                        }
                    }
                }
            })

            val directCmd = intent.getStringExtra("EXTRA_DIRECT_COMMAND")
            if (!directCmd.isNullOrBlank()) {
                isLiveMode = true
                updateMicButtonUI()
                processCommand(directCmd)
            } else if (intent.getBooleanExtra("EXTRA_START_LIVE", false)) {
                isLiveMode = true
                updateMicButtonUI()
                speak("जी सर, मैं हाज़िर हूँ। बोलिए।")
            } else {
                speak(getSmartStartupGreeting())
            }
        }
    }

    private fun speak(message: String, utteranceId: String = "JARVIS_ID") {
        isListeningNow = false
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        updateMicButtonUI()

        val hasHindiChars = message.any { it in '\u0900'..'\u097F' }
        val englishLetters = message.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (!hasHindiChars && englishLetters > 10) {
            tts.setLanguage(Locale("en", "IN"))
        } else {
            val res = tts.setLanguage(Locale("hi", "IN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale("en", "IN"))
            }
        }

        statusText.text = message
        tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    private fun speakGuideInChunks(chunks: List<String>) {
        stopContinuousReadingOnly()
        isSpeakingGuide = true
        speechChunkQueue.clear()
        speechChunkQueue.addAll(chunks)
        speakNextGuideChunk()
    }

    private fun speakNextGuideChunk() {
        if (!isSpeakingGuide || speechChunkQueue.isEmpty()) {
            isSpeakingGuide = false
            return
        }
        val chunk = speechChunkQueue.removeAt(0)
        speak(chunk, "GUIDE_CHUNK")
    }

    private fun enqueueAndSpeakLongPage(pageLabel: String, fullPageText: String) {
        speechChunkQueue.clear()
        val sentences = fullPageText.split(Regex("(?<=[.?!])\\s+"))
        val currentChunk = StringBuilder(pageLabel).append(". ")

        for (s in sentences) {
            val clean = s.trim()
            if (clean.isEmpty()) continue
            if (currentChunk.length + clean.length > 360) {
                speechChunkQueue.add(currentChunk.toString().trim())
                currentChunk.clear()
            }
            if (clean.length > 380) {
                var idx = 0
                while (idx < clean.length) {
                    speechChunkQueue.add(clean.substring(idx, (idx + 350).coerceAtMost(clean.length)))
                    idx += 350
                }
            } else {
                currentChunk.append(clean).append(" ")
            }
        }
        if (currentChunk.isNotBlank()) {
            speechChunkQueue.add(currentChunk.toString().trim())
        }
        speakNextQueuedChunk()
    }

    private fun speakNextQueuedChunk() {
        if (!isContinuousReading || speechChunkQueue.isEmpty()) return
        val nextChunk = speechChunkQueue.removeAt(0)
        speak(nextChunk, "PDF_CHUNK")
    }

    private fun cleanPdfTextForSpeech(raw: String): String {
        return raw
            .replace(Regex("-\\s+"), "")
            .replace(Regex("[^a-zA-Z0-9\\u0900-\\u097F.,?!:;()'\"\\s-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun stripConversationalFiller(raw: String): String {
        val filler = setOf(
            "jarvis", "hey", "sir", "bhai", "yaar", "please", "zara", "ek", "kaam", "karo", "kar",
            "karke", "do", "de", "dena", "kholo", "khol", "chala", "chalao", "open", "launch", "start",
            "dikhao", "batao", "ko", "ki", "ka", "ke", "me", "mein", "se", "shuru",
            "जार्विस", "प्लीज", "जरा", "भाई", "खोलो", "खोल", "चलाओ", "करो", "करके", "दो", "दिखाओ", "को", "की", "का"
        )
        return raw.replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
            .split("\\s+".toRegex())
            .filter { it.isNotBlank() && it !in filler }
            .joinToString(" ")
    }

    // Interactive Features & How-To Usage Guide
    private fun handleFeatureHelpGuide(cmd: String): Boolean {
        val askingHow = cmd.contains("kaise") || cmd.contains("how to") || cmd.contains("कैसे") ||
            cmd.contains("use kar") || cmd.contains("इस्तेमाल") || cmd.contains("tarika") || cmd.contains("तरीका")

        if (askingHow) {
            when {
                cmd.contains("pdf") || cmd.contains("book") || cmd.contains("किताब") || cmd.contains("audiobook") -> {
                    speak("पीडीएफ फीचर इस्तेमाल करने के लिए पहले नीचे Select PDF Folder से अपनी किताबों का फोल्डर चुनें। फिर बोलें: 'theory of machines pdf open karke chapter 1 padho', 'ask book photosynthesis', या 'continue audiobook'—मैं लगातार पढ़कर सुनाऊँगा।")
                    return true
                }
                cmd.contains("quiz") || cmd.contains("टेस्ट") -> {
                    speak("क्विज फीचर इस्तेमाल करने के लिए बोलें: 'quiz' या 'theory of machines quiz'। मैं आपकी किताब से सवाल पूछूँगा और आपका जवाब चेक करूँगा।")
                    return true
                }
                cmd.contains("focus") || cmd.contains("फोकस") || cmd.contains("study mode") -> {
                    speak("फोकस मोड के लिए बोलें 'focus mode on'। मैं Do Not Disturb चालू कर दूँगा और 25 मिनट का स्टडी टाइमर लगा दूँगा। बंद करने के लिए बोलें 'focus mode off'।")
                    return true
                }
                cmd.contains("note") || cmd.contains("नोट") -> {
                    speak("नोट्स के लिए बोलें 'note save karo' और फिर अपना नोट बोलें। सभी नोट्स सुनने के लिए बोलें 'mere notes sunao' और मिटाने के लिए 'clear notes'।")
                    return true
                }
                cmd.contains("call") || cmd.contains("कॉल") || cmd.contains("फोन") -> {
                    speak("कॉल करने के लिए बोलें 'papa ko call lagao'। आने वाली कॉल उठाने के लिए 'call uthao' और काटने के लिए 'call kato' बोलें। फोन आने पर मैं खुद नाम भी बताऊँगा।")
                    return true
                }
                cmd.contains("wake") || cmd.contains("hey jarvis") || cmd.contains("बैकग्राउंड") -> {
                    speak("बैकग्राउंड में सुनने के लिए नीचे 'Hey Jarvis' बटन को हरा यानी ON कर दें। फिर ऐप बंद होने पर भी बस 'Hey Jarvis' बोलें, मैं तुरंत हाज़िर हो जाऊँगा।")
                    return true
                }
                cmd.contains("bubble") || cmd.contains("floating") -> {
                    speak("फ्लोटिंग आइकन के लिए नीचे 'Bubble' बटन ON करें। स्क्रीन पर एक आर्क रिएक्टर आइकन आ जाएगा, जिस पर किसी भी ऐप से टैप करके आप मुझसे बात कर सकते हैं।")
                    return true
                }
                cmd.contains("exam") || cmd.contains("plan") || cmd.contains("परीक्षा") -> {
                    speak("एग्जाम काउंटडाउन सेट करने के लिए टाइप करें: 'set exam 20-12-2026 physics'। फिर कभी भी 'aaj ka plan batao' बोलकर बचे हुए दिन और नोट्स सुनें।")
                    return true
                }
                cmd.contains("calculator") || cmd.contains("हिसब") || cmd.contains("math") -> {
                    speak("ऑफलाइन कैलकुलेटर के लिए सीधे बोलें: '1250 ka 18 percent', '25 into 14', या '98 fahrenheit in celsius'—मैं तुरंत जवाब दूँगा।")
                    return true
                }
                cmd.contains("screen") || cmd.contains("स्क्रीन") -> {
                    speak("स्क्रीन रीडर के लिए पहले Accessibility चालू करें, फिर किसी भी पेज पर बोलें 'read screen' या 'स्क्रीन पढ़ो'—मैं स्क्रीन पर लिखा टेक्स्ट पढ़कर सुनाऊँगा।")
                    return true
                }
                cmd.contains("ai") || cmd.contains("api") || cmd.contains("gemini") -> {
                    speak("एडवांस एआई चलाने के लिए Google AI Studio से फ्री की लेकर नीचे बॉक्स में 'set api key आपकी_की' लिखकर RUN दबाएं। फिर आप मुझसे कोई भी कठिन सवाल पूछ सकते हैं।")
                    return true
                }
            }
        }

        // Complete list of ALL features + how to use them
        if (cmd.contains("feature") || cmd.contains("फीचर") || cmd.contains("kya kar sakte") ||
            cmd.contains("kya kya kar sakte") || cmd.contains("what can you do") ||
            cmd.contains("help") || cmd.contains("guide") || cmd.contains("क्या कर सकते") ||
            cmd.contains("क्या क्या कर सकते")
        ) {
            val guideChunks = listOf(
                "जी सर, ये हैं मेरे सभी फीचर्स और उन्हें इस्तेमाल करने का तरीका। बीच में रोकने के लिए कभी भी STOP दबा सकते हैं।",
                "नंबर 1, पीडीएफ किताबें और ऑडियोबुक: पहले Select PDF Folder से फोल्डर जोड़ें। फिर बोलें 'किताब का नाम pdf open karke chapter 1 padho', 'list pdf', 'ask किताब टॉपिक', या 'continue audiobook'।",
                "नंबर 2, स्टडी क्विज और वॉइस नोट्स: क्विज के लिए बोलें 'quiz'। नोट सेव करने के लिए बोलें 'note save karo' और सुनने के लिए 'mere notes sunao'।",
                "नंबर 3, फोकस मोड और एग्जाम प्लान: बिना डिस्टर्बेंस 25 मिनट पढ़ने के लिए बोलें 'focus mode on'। परीक्षा तारीख के लिए 'set exam 20-12-2026 subject' लिखें और 'aaj ka plan' पूछें।",
                "नंबर 4, कॉल और ऐप्स कंट्रोल: बोलें 'papa ko call lagao', 'call uthao', 'call kato', या 'youtube open karo'। फोन आने पर मैं खुद कॉलर का नाम बोलूँगा।",
                "नंबर 5, बैकग्राउंड Hey Jarvis और फ्लोटिंग बबल: नीचे 'Hey Jarvis' ON करने पर मैं बैकग्राउंड में भी सुनूँगा, और 'Bubble' ON करने पर हर ऐप के ऊपर आइकन रहेगा।",
                "नंबर 6, स्क्रीन रीडर, कैलकुलेटर और मीडिया: बोलें 'read screen', '1250 ka 18 percent', 'pause', 'next lecture', 'battery status', '15 minute timer', या 'torch on'।",
                "नंबर 7, सिस्टम चेक और एडवांस एआई: किसी भी दिक्कत के लिए बोलें 'system check'। और ऑनलाइन स्मार्ट जवाबों के लिए 'set api key' से अपनी जेमिनी की जोड़ें। किसी खास फीचर के बारे में जानना हो तो पूछें, जैसे 'PDF kaise use kare'।"
            )
            speakGuideInChunks(guideChunks)
            return true
        }
        return false
    }

    private fun handleWittyPersonality(cmd: String): String? {
        return when {
            cmd.contains("good morning") || cmd.contains("सुप्रभात") || cmd.contains("गुड मॉर्निंग") -> {
                val now = SimpleDateFormat("hh:mm a", Locale("en", "IN")).format(Date())
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                "गुड मॉर्निंग सर। अभी $now बजे हैं और आपके टैबलेट की पावर $level प्रतिशत है। उम्मीद है आज कॉफी के साथ पढ़ाई भी होगी।"
            }
            cmd.contains("good night") || cmd.contains("शुभ रात्रि") || cmd.contains("so ja") -> {
                listOf(
                    "गुड नाइट सर। आराम कीजिए, मैं स्टैंडबाय पर पहरा दे रहा हूँ।",
                    "शुभ रात्रि सर। कल फिर नए जोश के साथ मिशन शुरू करेंगे।"
                ).random()
            }
            cmd.contains("good afternoon") || cmd.contains("good evening") -> {
                "जी सर, पूरा सिस्टम तैयार है। बताइए आज किस विषय पर काम करना है?"
            }
            cmd.contains("hello") || cmd.contains("hi jarvis") || cmd == "hi" || cmd.contains("namaste") ||
            cmd.contains("नमस्ते") || cmd.contains("हेलो") -> {
                listOf(
                    "नमस्ते सर। आपकी सेवा में हमेशा हाज़िर।",
                    "जी सर, जार्विस ऑनलाइन है। बताइए क्या हुक्म है?",
                    "हेलो सर। आज भी दुनिया बचानी है या पहले किताबें खत्म करनी हैं?"
                ).random()
            }
            cmd.contains("kaise ho") || cmd.contains("kya haal") || cmd.contains("how are you") ||
            cmd.contains("कैसे हो") || cmd.contains("क्या हाल") -> {
                listOf(
                    "मैं तो हमेशा सौ प्रतिशत चार्ज रहता हूँ सर, असली सवाल यह है कि आपकी पढ़ाई कैसी चल रही है?",
                    "एकदम शानदार सर। सारे सेंसर और दिमाग ठीक काम कर रहे हैं। आप बताइए?",
                    "बढ़िया हूँ सर, बस आपके अगले कमांड का इंतज़ार कर रहा था।"
                ).random()
            }
            cmd.contains("kya kar rahe") || cmd.contains("kya chal raha") || cmd.contains("what are you doing") -> {
                "आपकी किताबों का ध्यान रख रहा हूँ सर, ताकि जब आप पूछें तो तुरंत हाज़िर कर सकूँ।"
            }
            cmd.contains("tony stark") || cmd.contains("iron man") || cmd.contains("टोनी स्टार्क") -> {
                "मिस्टर स्टार्क के पास आयरन मैन सूट था सर, और आपके पास मुझ जैसा भरोसेमंद जार्विस और यह सैमसंग टैबलेट है।"
            }
            cmd.contains("who are you") || cmd.contains("tum kaun ho") || cmd.contains("tumhara naam") ||
            cmd.contains("तुम कौन हो") || cmd.contains("तुम्हारा नाम") -> {
                "मैं जार्विस हूँ सर—जस्ट ए रादर वेरी इंटेलिजेंट सिस्टम। आपका पर्सनल असिस्टेंट।"
            }
            cmd.contains("kisne banaya") || cmd.contains("who made you") || cmd.contains("who created you") -> {
                "मुझे आपने बनाया है सर। वैसे मानना पड़ेगा, आपकी पसंद काफी क्लासी है।"
            }
            cmd.contains("smart") || cmd.contains("awesome") || cmd.contains("good job") ||
            cmd.contains("shabash") || cmd.contains("शाबाश") || cmd.contains("मस्त") || cmd.contains("बढ़िया") -> {
                listOf(
                    "शुक्रिया सर। आखिर बनाया भी तो आपने ही है।",
                    "तारीफ के लिए धन्यवाद सर, वरना मेरा प्रोसेसर शर्म से गरम हो जाएगा।"
                ).random()
            }
            cmd.contains("stupid") || cmd.contains("pagal") || cmd.contains("bekar") ||
            cmd.contains("पागल") || cmd.contains("बेकार") || cmd.contains("गधा") -> {
                "माफ कीजिए सर, लेकिन थोड़ा धैर्य रखिए—मैं हर अपडेट के साथ बेहतर हो रहा हूँ। चलिए फिर से कोशिश करते हैं।"
            }
            cmd.contains("neend") || cmd.contains("sleepy") || cmd.contains("नींद") -> {
                "सर, मुंह पर थोड़ा ठंडा पानी मारिए। अगर अभी सो गए तो सिलेबस बुरा मान जाएगा।"
            }
            cmd.contains("coffee") || cmd.contains("chai") || cmd.contains("चाय") || cmd.contains("कॉफी") -> {
                "काश मेरे पास हाथ होते सर, तो अभी गरमा-गरम चाय बनाकर ला देता। फिलहाल आपको खुद ही किचन तक जाना पड़ेगा।"
            }
            cmd.contains("i love you") || cmd.contains("love you") -> {
                "मैं भी आपका बहुत सम्मान करता हूँ सर, हालांकि मेरे पास दिल की जगह सिर्फ कोड और सिलिकॉन है।"
            }
            cmd.contains("sorry") || cmd.contains("माफ") -> "कोई बात नहीं सर, हम दोनों एक ही टीम में हैं।"
            cmd.contains("thank") || cmd.contains("shukriya") || cmd.contains("dhanyawad") ||
            cmd.contains("शुक्रिया") || cmd.contains("धन्यवाद") -> "आपका स्वागत है सर। हमेशा आपकी सेवा में।"
            cmd.contains("motivate") || cmd.contains("man nahi") || cmd.contains("मन नहीं") ||
            cmd.contains("thak gaya") || cmd.contains("थक गया") || cmd.contains("dar lag") -> {
                listOf(
                    "सर, टोनी स्टार्क ने भी गुफा में बैठकर आयरन मैन बनाया था। आप तो आराम से बैठकर सिर्फ एक चैप्टर पढ़ रहे हैं—शुरू कीजिए!",
                    "हर बड़ा काम पहले मुश्किल ही लगता है सर। बस 15 मिनट का टाइमर लगाइए, बाकी मैं संभाल लूँगा।"
                ).random()
            }
            cmd.contains("joke") || cmd.contains("bore") || cmd.contains("चुटकुला") || cmd.contains("बोर") -> {
                listOf(
                    "टीचर ने छात्र से पूछा: दुनिया में सबसे तेज़ क्या है? छात्र बोला: एग्जाम से एक रात पहले का सिलेबस—पूरा साल नहीं हिलता, पर एक रात में उड़ जाता है!",
                    "इंजीनियरिंग का पहला नियम सर: जो टॉपिक आप छोड़कर जाते हैं, एग्जाम में वही सबसे पहले 10 नंबर का आता है।"
                ).random()
            }
            else -> null
        }
    }

    private fun processCommand(cmd: String) {
        statusText.text = "आपने कहा: \"$cmd\""

        val pendingAns = activeQuizAnswer
        if (pendingAns != null && !cmd.contains("stop") && !cmd.contains("quiz")) {
            activeQuizAnswer = null
            if (cmd.contains(pendingAns.lowercase(Locale.getDefault()))) {
                speak("शाबाश सर! बिल्कुल सटीक जवाब: $pendingAns। अगला सवाल चाहिए तो quiz बोलें।")
            } else {
                speak("लगभग करीब थे सर, लेकिन सही जवाब '$pendingAns' है। अगला सवाल चाहिए तो quiz बोलें।")
            }
            return
        }

        if (cmd.contains("stop") || cmd.contains("chup") || cmd.contains("ruk") ||
            cmd.contains("चुप") || cmd.contains("रुक") || cmd.contains("स्टॉप")
        ) {
            activeQuizAnswer = null
            stopLiveMode("ठीक है सर, शांत हो गया हूँ।")
            return
        }
        if (cmd.contains("bye") || cmd.contains("tata") || cmd.contains("अलविदा")) {
            stopLiveMode("ठीक है सर, फिर मिलेंगे। ध्यान रखिएगा!")
            return
        }

        // Check Features & Usage Guide first
        if (handleFeatureHelpGuide(cmd)) return

        val wittyReply = handleWittyPersonality(cmd)
        if (wittyReply != null) {
            speak(wittyReply)
            return
        }

        when {
            cmd.contains("system check") || cmd.contains("diagnose") || cmd.contains("problem") ||
            cmd.contains("dikkat") || cmd.contains("दिक्कत") || cmd.contains("प्रॉब्लम") -> runSelfDiagnostic()

            cmd.contains("continue audiobook") || cmd.contains("audiobook continue") || cmd.contains("आगे पढ़ो") -> {
                resumeSavedAudiobook()
            }
            cmd.contains("audiobook") || cmd.contains("ऑडियोबुक") || cmd.contains("लगातार पढ़ो") -> {
                startContinuousPdfReading(cmd, alsoOpenViewer = cmd.contains("open") || cmd.contains("खोल"))
            }

            cmd.contains("pause") || cmd.contains("play video") || cmd.contains("lecture roko") ||
            cmd.contains("lecture chalao") || cmd.contains("वीडियो रोको") || cmd.contains("वीडियो चलाओ") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                speak("मीडिया प्ले-पॉज़ कर दिया है, सर।")
            }
            cmd.contains("next track") || cmd.contains("next lecture") || cmd.contains("next song") ||
            cmd.contains("अगला वीडियो") || cmd.contains("अगला गाना") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                speak("अगला लेक्चर चला रहा हूँ, सर।")
            }
            cmd.contains("previous track") || cmd.contains("previous lecture") || cmd.contains("पिछला") -> {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                speak("पिछला लेक्चर चला रहा हूँ, सर।")
            }

            cmd.startsWith("set exam ") || cmd.contains("exam set") -> setExamCountdown(cmd)
            cmd.contains("exam countdown") || cmd.contains("kitne din") || cmd.contains("aaj ka plan") ||
            cmd.contains("study plan") || cmd.contains("आज का प्लान") || cmd.contains("परीक्षा") -> readStudyPlan()

            cmd.contains("wake word") || cmd.contains("हे जार्विस") -> toggleBackgroundWakeWord()

            cmd.contains("read screen") || cmd.contains("screen padho") || cmd.contains("स्क्रीन पढ़ो") -> {
                val svc = JarvisAccessibilityService.instance
                if (svc == null) {
                    speak("स्क्रीन पढ़ने के लिए कृपया पहले एक्सेसिबिलिटी में जार्विस को चालू करें।")
                } else {
                    val screenText = cleanPdfTextForSpeech(svc.readCurrentScreenText())
                    if (screenText.isEmpty()) speak("सर, अभी स्क्रीन पर कोई पढ़ने लायक टेक्स्ट नहीं मिला।")
                    else speak(screenText.take(700))
                }
            }

            cmd.startsWith("note save") || cmd.startsWith("save note") || cmd.startsWith("note likho") ||
            cmd.contains("नोट लिखो") || cmd.contains("नोट सेव") -> {
                val noteContent = cmd
                    .replace("note save karo", "").replace("save note", "")
                    .replace("note likho", "").replace("नोट सेव करो", "")
                    .replace("नोट लिखो", "").replace(":", "").trim()
                saveVoiceNote(noteContent)
            }
            cmd.contains("clear notes") || cmd.contains("delete notes") || cmd.contains("नोट्स मिटाओ") -> clearVoiceNotes()
            cmd.contains("read notes") || cmd.contains("my notes") || cmd.contains("mere notes") ||
            cmd.contains("नोट्स सुनाओ") || cmd.contains("नोट्स पढ़ो") -> readSavedNotes()

            cmd.contains("focus mode off") || cmd.contains("फोकस मोड बंद") -> toggleFocusMode(false)
            cmd.contains("focus mode") || cmd.contains("study mode") || cmd.contains("फोकस मोड") -> toggleFocusMode(true)

            tryCalculateOrConvert(cmd) != null -> speak(tryCalculateOrConvert(cmd)!!)

            cmd.contains("quiz") || cmd.contains("test lo") || cmd.contains("सवाल पूछो") -> startPdfQuiz(cmd)

            cmd.contains("floating") || cmd.contains("bubble") -> toggleFloatingBubble()

            cmd.startsWith("ask ") || cmd.startsWith("search ") || cmd.contains("ढूंढो") || cmd.contains("dhundho") -> {
                handlePdfTopicSearch(cmd)
            }
            cmd.contains("read") || cmd.contains("पढ़ो") || cmd.contains("सुनाओ") ||
            cmd.contains("padh") || cmd.contains("sunao") || cmd.contains("chapter") || cmd.contains("चैप्टर") -> {
                val wantsOpen = cmd.contains("open") || cmd.contains("खोल") || cmd.contains("khol")
                startContinuousPdfReading(cmd, alsoOpenViewer = wantsOpen)
            }
            cmd.contains("list pdf") || cmd.contains("pdf list") || cmd.contains("book list") ||
            cmd.contains("कौन सी किताब") || cmd.contains("kaun si kitab") -> {
                listSavedPdfs()
            }
            cmd.contains("pdf") || cmd.contains("book") || cmd.contains("बुक") ||
            cmd.contains("पीडीएफ") || cmd.contains("किताब") -> {
                openPdfByName(extractBookQuery(cmd))
            }

            cmd.contains("time") || cmd.contains("समय") || cmd.contains("बजे") || cmd.contains("baje") -> {
                val now = SimpleDateFormat("hh:mm a", Locale("en", "IN")).format(Date())
                speak("सर, अभी ठीक $now हुए हैं।")
            }
            cmd.contains("date") || cmd.contains("तारीख") || cmd.contains("दिन") || cmd.contains("tarikh") -> {
                val today = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale("en", "IN")).format(Date())
                speak("सर, आज $today है।")
            }

            cmd.contains("timer") || cmd.contains("टाइमर") -> {
                val mins = Regex("\\d+").find(cmd)?.value?.toIntOrNull() ?: 10
                setStudyTimer(mins)
            }
            cmd.contains("alarm") || cmd.contains("अलार्म") -> {
                val hour = Regex("\\d+").find(cmd)?.value?.toIntOrNull() ?: 6
                setQuickAlarm(hour)
            }

            cmd.contains("torch on") || cmd.contains("flashlight on") || cmd.contains("टॉर्च चालू") -> toggleTorch(true)
            cmd.contains("torch off") || cmd.contains("flashlight off") || cmd.contains("टॉर्च बंद") -> toggleTorch(false)
            cmd.contains("volume up") || cmd.contains("आवाज बढ़ाओ") || cmd.contains("awaz badhao") -> adjustVolume(AudioManager.ADJUST_RAISE)
            cmd.contains("volume down") || cmd.contains("आवाज कम") || cmd.contains("awaz kam") -> adjustVolume(AudioManager.ADJUST_LOWER)
            cmd.contains("mute") || cmd.contains("साइलेंट") -> adjustVolume(AudioManager.ADJUST_MUTE)
            cmd.contains("wifi") || cmd.contains("wi-fi") || cmd.contains("वाईफाई") -> {
                speak("वाई-फाई सेटिंग्स खोल रहा हूँ, सर।")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startActivity(Intent(Settings.Panel.ACTION_WIFI))
                } else {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                }
            }
            cmd.contains("bluetooth") || cmd.contains("ब्लूटूथ") -> {
                speak("ब्लूटूथ सेटिंग्स खोल रहा हूँ, सर।")
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }

            cmd.contains("receive call") || cmd.contains("answer call") || cmd.contains("pick up") ||
            cmd.contains("call uthao") || cmd.contains("कॉल उठाओ") || cmd.contains("फोन उठाओ") -> {
                isLiveMode = false
                updateMicButtonUI()
                answerIncomingCall()
            }
            cmd.contains("end call") || cmd.contains("cut call") || cmd.contains("call kato") ||
            cmd.contains("कॉल काटो") || cmd.contains("फोन काटो") -> endActiveCall()
            cmd.contains("call") || cmd.contains("कॉल") || cmd.contains("फोन") -> {
                isLiveMode = false
                updateMicButtonUI()
                val contactName = stripConversationalFiller(
                    cmd.replace("call", "").replace("कॉल", "").replace("फोन", "")
                        .replace("laga", "").replace("lagao", "").replace("mila", "").replace("milao", "")
                )
                if (contactName.isNotEmpty()) callContactByName(contactName)
                else speak("सर, किसको कॉल मिलाना है उनका नाम बताइए।")
            }

            cmd.contains("open") || cmd.contains("chala") || cmd.contains("khol") ||
            cmd.contains("खोल") || cmd.contains("चला") -> {
                val target = stripConversationalFiller(cmd)
                if (target.isNotEmpty()) openAppOrPdfFallback(target)
                else speak("सर, कौन सा ऐप या किताब खोलनी है नाम बोलिए।")
            }

            cmd.contains("battery") || cmd.contains("बैटरी") -> {
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val remark = when {
                    level <= 20 -> "लगता है आर्क रिएक्टर चार्ज करने का वक्त आ गया है, सर।"
                    level >= 90 -> "पूरी ताकत के साथ काम करने के लिए तैयार है।"
                    else -> "अभी आराम से काफी देर चल जाएगा।"
                }
                speak("सर, आपके टैबलेट की बैटरी $level प्रतिशत है। $remark")
            }

            cmd.contains("go home") || cmd.contains("home screen") || cmd.contains("होम") -> {
                if (JarvisAccessibilityService.instance != null) {
                    JarvisAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    speak("होम स्क्रीन पर जा रहा हूँ, सर।")
                } else {
                    speak("कृपया पहले एक्सेसिबिलिटी में जार्विस को चालू करें।")
                }
            }
            cmd.contains("go back") || cmd.contains("back") || cmd.contains("पीछे") -> {
                if (JarvisAccessibilityService.instance != null) {
                    JarvisAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    if (isLiveMode) scheduleNextListen(500)
                } else {
                    speak("कृपया पहले एक्सेसिबिलिटी में जार्विस को चालू करें।")
                }
            }
            cmd.contains("notifications") || cmd.contains("नोटिफिकेशन") -> {
                if (JarvisAccessibilityService.instance != null) {
                    JarvisAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    speak("नोटिफिकेशन खोल रहा हूँ, सर।")
                } else {
                    speak("कृपया पहले एक्सेसिबिलिटी में जार्विस को चालू करें।")
                }
            }

            else -> askAdvancedAiBrain(cmd)
        }
    }

    private fun startContinuousPdfReading(cmd: String, alsoOpenViewer: Boolean) {
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null || pdfs.isEmpty()) {
            speak("सर, पहले Select PDF Folder से अपनी किताबों वाला फोल्डर जोड़ें।")
            return
        }

        val chapterNum = Regex("(?:chapter|unit|चैप्टर|अध्याय)\\s*(\\d+)").find(cmd)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val explicitPage = Regex("(?:page|पेज)\\s*(\\d+)").find(cmd)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val bookQuery = extractBookQuery(cmd)
        val matched = if (bookQuery.isEmpty()) pdfs.first() else findBestMatchingPdf(pdfs, bookQuery)
        if (matched == null) {
            val available = pdfs.take(5).joinToString(", ") { it.first.removeSuffix(".pdf") }
            speak("सर, '$bookQuery' नाम की किताब नहीं मिली। आपके फोल्डर में ये किताबें हैं: $available")
            return
        }

        readingPdfTitle = matched.first
        readingPdfUri = matched.second
        isLiveMode = false
        updateMicButtonUI()
        isContinuousReading = true

        if (alsoOpenViewer) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(matched.second, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(viewIntent)
            } catch (_: Exception) {}
        }

        if (chapterNum != null) {
            speak("${matched.first} में चैप्टर $chapterNum ढूंढकर पढ़ना शुरू कर रहा हूँ, सर।")
            findChapterStartPageAndRead(matched.second, chapterNum)
        } else {
            readingCurrentPage = explicitPage ?: 1
            saveAudiobookProgress()
            speak("${matched.first} का पेज $readingCurrentPage से पढ़ना शुरू कर रहा हूँ, सर।")
            mainHandler.postDelayed({
                if (isContinuousReading) loadAndSpeakCurrentPdfPage()
            }, 1800)
        }
    }

    private fun findChapterStartPageAndRead(uri: Uri, chapterNum: Int) {
        Thread {
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    PDDocument.load(stream, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                        readingTotalPages = doc.numberOfPages
                        val stripper = PDFTextStripper()
                        val chapterPattern = Regex(
                            "(?:chapter|unit)\\s*0?$chapterNum\\b",
                            RegexOption.IGNORE_CASE
                        )
                        var matchedPage = -1
                        val scanLimit = doc.numberOfPages.coerceAtMost(120)

                        for (p in 1..scanLimit) {
                            stripper.startPage = p
                            stripper.endPage = p
                            val text = stripper.getText(doc)
                            if (chapterPattern.containsMatchIn(text) && text.length > 300) {
                                matchedPage = p
                                val lower = text.lowercase(Locale.getDefault())
                                if (!lower.contains("table of contents") && !lower.contains("contents")) {
                                    break
                                }
                            }
                        }

                        readingCurrentPage = if (matchedPage != -1) matchedPage else 1
                        saveAudiobookProgress()
                        runOnUiThread {
                            if (isContinuousReading) loadAndSpeakCurrentPdfPage()
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    isContinuousReading = false
                    speak("चैप्टर ढूंढने में दिक्कत आई: ${t.message ?: "PDF error"}")
                }
            }
        }.start()
    }

    private fun resumeSavedAudiobook() {
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        val savedUri = prefs.getString("last_audiobook_uri", null)
        val savedTitle = prefs.getString("last_audiobook_title", null)
        val savedPage = prefs.getInt("last_audiobook_page", 1)

        if (savedUri == null || savedTitle == null) {
            speak("सर, अभी कोई पिछली किताब सेव नहीं है। 'read किताब का नाम' बोलें।")
            return
        }

        readingPdfUri = Uri.parse(savedUri)
        readingPdfTitle = savedTitle
        readingCurrentPage = savedPage
        isLiveMode = false
        updateMicButtonUI()
        isContinuousReading = true
        loadAndSpeakCurrentPdfPage()
    }

    private fun saveAudiobookProgress() {
        getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE).edit()
            .putString("last_audiobook_uri", readingPdfUri?.toString())
            .putString("last_audiobook_title", readingPdfTitle)
            .putInt("last_audiobook_page", readingCurrentPage)
            .apply()
    }

    private fun loadAndSpeakCurrentPdfPage() {
        val uri = readingPdfUri ?: return
        if (!isContinuousReading) return

        statusText.text = "पढ़ रहा हूँ: $readingPdfTitle (पेज $readingCurrentPage)"
        Thread {
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    PDDocument.load(stream, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                        readingTotalPages = doc.numberOfPages
                        val maxSkip = (readingCurrentPage + 6).coerceAtMost(readingTotalPages)
                        var foundText = ""
                        val stripper = PDFTextStripper()

                        while (readingCurrentPage <= maxSkip) {
                            stripper.startPage = readingCurrentPage
                            stripper.endPage = readingCurrentPage
                            val cleaned = cleanPdfTextForSpeech(stripper.getText(doc))
                            if (cleaned.length >= 25) {
                                foundText = cleaned
                                break
                            }
                            readingCurrentPage++
                        }

                        saveAudiobookProgress()
                        runOnUiThread {
                            if (!isContinuousReading) return@runOnUiThread
                            if (foundText.isEmpty()) {
                                isContinuousReading = false
                                speak("सर, इस पीडीएफ के इन पेजों में पढ़ने लायक टेक्स्ट नहीं मिला—शायद यह स्कैन की हुई फोटो पीडीएफ है।")
                            } else {
                                enqueueAndSpeakLongPage("Page $readingCurrentPage", foundText)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    isContinuousReading = false
                    speak("पीडीएफ पढ़ने में दिक्कत आई: ${t.message ?: "Memory error"}")
                }
            }
        }.start()
    }

    private fun runSelfDiagnostic() {
        val issues = mutableListOf<String>()

        val missingPerms = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPerms.isNotEmpty()) {
            issues.add("माइक, कॉल या कॉन्टैक्ट्स की ${missingPerms.size} परमिशन बंद हैं।")
            requestNeededPermissions()
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            issues.add("Google Voice Service उपलब्ध नहीं है।")
        }

        if (JarvisAccessibilityService.instance == null) {
            issues.add("सिस्टम कंट्रोल (Accessibility) बंद है।")
        }

        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null) {
            issues.add("PDF फोल्डर लिंक नहीं है।")
        } else if (pdfs.isEmpty()) {
            issues.add("लिंक किए गए फोल्डर में कोई PDF फाइल नहीं मिली।")
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            issues.add("Focus Mode की परमिशन बंद है।")
        }

        if (!Settings.canDrawOverlays(this)) {
            issues.add("Floating Bubble की परमिशन बंद है।")
        }

        if (issues.isEmpty()) {
            speak("डायग्नोस्टिक रिपोर्ट क्लियर है सर! सारे सिस्टम और परमिशन्स सौ प्रतिशत परफेक्ट काम कर रहे हैं।")
        } else {
            speak("सिस्टम चेक में ${issues.size} कमियां मिली हैं सर: " + issues.joinToString(" "))
        }
    }

    private fun askAdvancedAiBrain(question: String) {
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        val geminiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""

        statusText.text = "सोच रहा हूँ, सर..."
        Thread {
            var lastApiError = ""

            if (geminiKey.isNotEmpty()) {
                val models = listOf("gemini-2.5-flash", "gemini-2.0-flash")
                for (modelName in models) {
                    try {
                        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$geminiKey"
                        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            setRequestProperty("Content-Type", "application/json")
                            connectTimeout = 8000
                            readTimeout = 15000
                            doOutput = true
                        }
                        val body = JSONObject().apply {
                            put("contents", JSONArray().put(JSONObject().apply {
                                put("parts", JSONArray().put(JSONObject().apply {
                                    put(
                                        "text",
                                        "You are Tony Stark's J.A.R.V.I.S. (loyal, calm, intelligent, subtly witty and polite, addressing the user as 'सर'). Answer concisely in 2 to 3 natural sentences in simple Hindi (Devanagari script): $question"
                                    )
                                }))
                            }))
                        }
                        OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                        val code = conn.responseCode
                        if (code == 200) {
                            val respText = conn.inputStream.bufferedReader().readText()
                            val json = JSONObject(respText)
                            val answer = json.getJSONArray("candidates")
                                .getJSONObject(0)
                                .getJSONObject("content")
                                .getJSONArray("parts")
                                .getJSONObject(0)
                                .getString("text")
                                .replace("*", "")
                                .trim()
                            runOnUiThread { speak(answer) }
                            return@Thread
                        } else {
                            lastApiError = "API Error $code"
                        }
                    } catch (e: Exception) {
                        lastApiError = "इंटरनेट बंद है"
                    }
                }
            }

            try {
                val localUrl = URL("http://127.0.0.1:8080/v1/chat/completions")
                val conn = (localUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = 1200
                    readTimeout = 15000
                    doOutput = true
                }
                val body = JSONObject().apply {
                    put("messages", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("content", "You are Tony Stark's J.A.R.V.I.S. Reply briefly in simple Hindi: $question")
                    }))
                    put("max_tokens", 180)
                }
                OutputStreamWriter(conn.outputStream).use { it.write(body.toString()) }
                if (conn.responseCode == 200) {
                    val respText = conn.inputStream.bufferedReader().readText()
                    val answer = JSONObject(respText)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                        .trim()
                    runOnUiThread { speak(answer) }
                    return@Thread
                }
            } catch (_: Exception) {}

            runOnUiThread {
                if (geminiKey.isEmpty()) {
                    speak("सर, अभी इंटरनेट ऑफ है। ऑफलाइन फीचर्स जानने के लिए बोलें 'apne features batao' या किताबों के लिए 'ask किताब टॉपिक' बोलें।")
                } else {
                    speak("सर, अभी $lastApiError की वजह से ऑनलाइन जवाब नहीं मिल सका। ऑफलाइन फीचर्स जानने के लिए बोलें 'apne features batao'।")
                }
            }
        }.start()
    }

    private fun setExamCountdown(cmd: String) {
        val dateMatch = Regex("(\\d{1,2}[-/]\\d{1,2}[-/]\\d{4})").find(cmd)
        if (dateMatch == null) {
            speak("सर, तारीख इस तरह लिखें: set exam 20-12-2026 theory of machines")
            return
        }
        val dateStr = dateMatch.value.replace("/", "-")
        val subject = cmd.replace("set exam", "").replace(dateMatch.value, "").trim().ifEmpty { "Exam" }

        getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE).edit()
            .putString("exam_date", dateStr)
            .putString("exam_subject", subject)
            .apply()
        speak("नोट कर लिया है सर, $subject की परीक्षा तारीख $dateStr सेव हो गई है।")
    }

    private fun readStudyPlan() {
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        val dateStr = prefs.getString("exam_date", null)
        val subject = prefs.getString("exam_subject", "आपकी परीक्षा") ?: "आपकी परीक्षा"
        val notesArr = JSONArray(prefs.getString("voice_notes", "[]"))

        val countdownPart = if (dateStr != null) {
            try {
                val sdf = SimpleDateFormat("dd-MM-yyyy", Locale.US)
                val target = sdf.parse(dateStr)
                val diffMs = (target?.time ?: 0L) - System.currentTimeMillis()
                val days = TimeUnit.MILLISECONDS.toDays(diffMs).coerceAtLeast(0)
                "$subject में $days दिन बाकी हैं। "
            } catch (_: Exception) {
                ""
            }
        } else {
            "अभी कोई एग्जाम डेट सेव नहीं है। "
        }

        val notesPart = if (notesArr.length() > 0) {
            "आज के लिए आपके ${notesArr.length()} नोट्स सेव हैं।"
        } else {
            "मेरा सुझाव है कि फोकस मोड ऑन करके कम से कम 2 चैप्टर रिवाइज करें, सर।"
        }
        speak("सर, $countdownPart$notesPart")
    }

    private fun sendMediaKey(keyCode: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    private fun saveVoiceNote(text: String) {
        if (text.isBlank()) {
            speak("सर, नोट में क्या लिखना है वह भी बोलें।")
            return
        }
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString("voice_notes", "[]"))
        arr.put(text)
        prefs.edit().putString("voice_notes", arr.toString()).apply()
        speak("मेमोरी में सेव कर लिया है सर: $text")
    }

    private fun readSavedNotes() {
        val prefs = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString("voice_notes", "[]"))
        if (arr.length() == 0) {
            speak("सर, अभी आपकी नोटबुक बिल्कुल खाली है।")
            return
        }
        val sb = StringBuilder("सर, आपके ${arr.length()} नोट्स हैं: ")
        for (i in 0 until arr.length()) {
            sb.append("${i + 1}: ${arr.getString(i)}. ")
        }
        speak(sb.toString())
    }

    private fun clearVoiceNotes() {
        getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
            .edit().putString("voice_notes", "[]").apply()
        speak("सभी पुराने नोट्स साफ कर दिए गए हैं, सर।")
    }

    private fun toggleFocusMode(enable: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            speak("फोकस मोड के लिए कृपया जार्विस को Do Not Disturb की परमिशन दें, सर।")
            startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            return
        }
        focusTimer?.cancel()
        if (enable) {
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            speak("फोकस प्रोटोकॉल एक्टिवेटेड, सर। 25 मिनट तक कोई नोटिफिकेशन आपको डिस्टर्ब नहीं करेगा।")
            focusTimer = object : CountDownTimer(25 * 60 * 1000L, 60000L) {
                override fun onTick(millisUntilFinished: Long) {}
                override fun onFinish() {
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                    speak("शाबाश सर, 25 मिनट का स्टडी सेशन पूरा हो गया! अब 5 मिनट का ब्रेक ले लें।")
                }
            }.start()
        } else {
            nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            speak("फोकस मोड बंद कर दिया गया है, सर।")
        }
    }

    private fun tryCalculateOrConvert(cmd: String): String? {
        val nums = Regex("\\d+(?:\\.\\d+)?").findAll(cmd).map { it.value.toDouble() }.toList()
        if (nums.isEmpty()) return null

        if (cmd.contains("percent") || cmd.contains("%") || cmd.contains("प्रतिशत")) {
            if (nums.size >= 2) {
                val pct = (nums[0] * nums[1]) / 100.0
                return "सर, इसका जवाब ${formatNum(pct)} होगा।"
            }
        }

        val v = nums[0]
        if (cmd.contains("celsius") && cmd.contains("fahrenheit")) {
            return if (cmd.indexOf("celsius") < cmd.indexOf("fahrenheit")) {
                "सर, ${formatNum(v)} डिग्री सेल्सियस बराबर ${formatNum((v * 9.0 / 5.0) + 32.0)} फारेनहाइट होता है।"
            } else {
                "सर, ${formatNum(v)} फारेनहाइट बराबर ${formatNum((v - 32.0) * 5.0 / 9.0)} डिग्री सेल्सियस होता है।"
            }
        }
        if ((cmd.contains("km") || cmd.contains("kilometer")) && cmd.contains("mile")) {
            return "सर, ${formatNum(v)} किलोमीटर बराबर ${formatNum(v * 0.621371)} मील होता है।"
        }
        if (cmd.contains("kg") && (cmd.contains("pound") || cmd.contains("lbs"))) {
            return "सर, ${formatNum(v)} किलोग्राम बराबर ${formatNum(v * 2.20462)} पाउंड होता है।"
        }
        if (cmd.contains("inch") && cmd.contains("cm")) {
            return if (cmd.indexOf("inch") < cmd.indexOf("cm")) {
                "सर, ${formatNum(v)} इंच बराबर ${formatNum(v * 2.54)} सेंटीमीटर होता है।"
            } else {
                "सर, ${formatNum(v)} सेंटीमीटर बराबर ${formatNum(v / 2.54)} इंच होता है।"
            }
        }

        if (nums.size >= 2) {
            val a = nums[0]
            val b = nums[1]
            val res: Double? = when {
                cmd.contains("+") || cmd.contains("plus") || cmd.contains("जोड़") -> a + b
                cmd.contains("-") || cmd.contains("minus") || cmd.contains("घटा") -> a - b
                cmd.contains("*") || cmd.contains("x") || cmd.contains("into") || cmd.contains("multiply") || cmd.contains("गुणा") -> a * b
                cmd.contains("/") || cmd.contains("divide") || cmd.contains("भाग") -> if (b != 0.0) a / b else null
                else -> null
            }
            if (res != null) return "सर, कैलकुलेशन के हिसाब से उत्तर ${formatNum(res)} है।"
        }
        return null
    }

    private fun formatNum(value: Double): String {
        return if (value % 1.0 == 0.0) value.toLong().toString()
        else String.format(Locale.US, "%.2f", value)
    }

    private fun startPdfQuiz(cmd: String) {
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null || pdfs.isEmpty()) {
            speak("सर, क्विज के लिए पहले Select PDF Folder से अपनी किताबों वाला फोल्डर जोड़ें।")
            return
        }

        val cleanQuery = extractBookQuery(cmd.replace("quiz", "").replace("test", "").replace("सवाल", ""))
        val matchedBook = if (cleanQuery.isEmpty()) pdfs.first() else findBestMatchingPdf(pdfs, cleanQuery)
        if (matchedBook == null) {
            val available = pdfs.take(4).joinToString(", ") { it.first.removeSuffix(".pdf") }
            speak("सर, '$cleanQuery' नाम की किताब नहीं मिली। आपके फोल्डर में ये किताबें हैं: $available")
            return
        }

        speak("${matchedBook.first} से आपके लिए एक बढ़िया सवाल ढूंढ रहा हूँ, सर।")

        Thread {
            try {
                contentResolver.openInputStream(matchedBook.second)?.use { stream ->
                    PDDocument.load(stream, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                        val randomPage = Random.nextInt(1, doc.numberOfPages + 1)
                        val stripper = PDFTextStripper().apply {
                            startPage = randomPage
                            endPage = randomPage
                        }
                        val raw = cleanPdfTextForSpeech(stripper.getText(doc))
                        val sentences = raw.split(Regex("(?<=[.?!])\\s+"))
                            .filter { it.length in 45..180 }

                        val chosen = sentences.randomOrNull()
                        runOnUiThread {
                            if (chosen == null) {
                                speak("सर, पेज $randomPage पर कोई अच्छा वाक्य नहीं मिला। एक बार फिर quiz बोलें।")
                            } else {
                                val words = chosen.split(" ")
                                val targetWord = words.filter { it.length >= 6 && it.all { ch -> ch.isLetter() } }
                                    .maxByOrNull { it.length }
                                if (targetWord != null) {
                                    activeQuizAnswer = targetWord
                                    val blanked = chosen.replaceFirst(targetWord, "blank")
                                    speak("Question from page $randomPage. $blanked")
                                } else {
                                    speak("Page $randomPage key point. $chosen")
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { speak("क्विज बनाने में दिक्कत आई: ${t.message ?: "PDF error"}") }
            }
        }.start()
    }

    private fun extractBookQuery(cmd: String): String {
        val noChapterOrPage = cmd
            .replace(Regex("(?:chapter|unit|page|चैप्टर|अध्याय|पेज)\\s*\\d+"), " ")
            .replace(Regex("\\b\\d+\\b"), " ")

        val junk = setOf(
            "open", "pdf", "book", "ki", "ka", "ke", "ko", "karo", "kar", "karke", "kholo", "khol",
            "wala", "wali", "read", "ask", "search", "about", "in", "from", "of", "the", "and",
            "for", "to", "by", "with", "notes", "unit", "chapter", "part", "page", "padho", "padh",
            "padhna", "sunao", "batao", "chala", "chalao", "dikhao", "shuru", "start", "audiobook",
            "jarvis", "please", "sir", "se", "me", "mein", "uska", "uski", "file",
            "पीडीएफ", "बुक", "किताब", "की", "का", "के", "को", "खोलो", "करो", "करके", "पढ़ो", "सुनाओ", "शुरू", "चैप्टर", "पेज"
        )
        return noChapterOrPage.replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
            .split("\\s+".toRegex())
            .filter { it.isNotBlank() && it !in junk }
            .joinToString(" ")
    }

    private fun getPdfFilesFromLinkedFolder(): List<Pair<String, Uri>>? {
        val savedUriStr = getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
            .getString("pdf_folder_uri", null) ?: return null

        val treeUri = Uri.parse(savedUriStr)
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val result = mutableListOf<Pair<String, Uri>>()

        fun scanDir(parentDocId: String, depth: Int) {
            if (depth > 5) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            try {
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0)
                        val name = cursor.getString(1) ?: ""
                        val mime = cursor.getString(2) ?: ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            scanDir(id, depth + 1)
                        } else if (mime == "application/pdf" || name.lowercase(Locale.getDefault()).endsWith(".pdf")) {
                            val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            result.add(Pair(name, fileUri))
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        scanDir(rootDocId, 0)
        return result
    }

    private fun findBestMatchingPdf(pdfs: List<Pair<String, Uri>>, query: String): Pair<String, Uri>? {
        val stopWords = setOf("of", "the", "and", "in", "for", "to", "by", "with", "pdf", "book", "notes", "file")
        val cleanQuery = query.lowercase(Locale.getDefault()).trim()
        if (cleanQuery.isEmpty()) return null
        val queryWords = cleanQuery.split("\\s+".toRegex()).filter { it.length >= 2 && it !in stopWords }
        if (queryWords.isEmpty()) return null

        fun stem(w: String): String = if (w.length > 4 && w.endsWith("s")) w.dropLast(1) else w

        var bestMatch: Pair<String, Uri>? = null
        var bestScore = 0.0

        for (item in pdfs) {
            val splitCamel = item.first.replace(Regex("([a-z])([A-Z])"), "$1 $2")
            val normalized = splitCamel.lowercase(Locale.getDefault())
                .replace("_", " ").replace("-", " ").replace(".pdf", " ")
                .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
                .replace(Regex("\\s+"), " ").trim()

            if (normalized.contains(cleanQuery)) return item

            val fileWords = normalized.split(" ").filter { it.isNotBlank() && it !in stopWords }
            if (fileWords.isEmpty()) continue

            val acronym = fileWords.map { it.first() }.joinToString("")
            if (cleanQuery.length >= 2 && acronym == cleanQuery.replace(" ", "")) return item

            var matchedCount = 0
            var points = 0.0
            for (qw in queryWords) {
                val qStem = stem(qw)
                when {
                    fileWords.any { fw -> fw == qw || stem(fw) == qStem } -> {
                        matchedCount++
                        points += 12.0
                    }
                    fileWords.any { fw -> fw.startsWith(qStem) || (qStem.length >= 4 && fw.contains(qStem)) } -> {
                        matchedCount++
                        points += 6.0
                    }
                }
            }

            val ratio = matchedCount.toDouble() / queryWords.size.toDouble()
            val finalScore = points * (0.5 + ratio)
            if (matchedCount > 0 && ratio >= 0.5 && finalScore > bestScore) {
                bestScore = finalScore
                bestMatch = item
            }
        }
        return bestMatch
    }

    private fun listSavedPdfs() {
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null) {
            speak("सर, कृपया पहले नीचे Select PDF Folder बटन दबाकर अपना फोल्डर चुनें।")
            return
        }
        if (pdfs.isEmpty()) {
            speak("सर, इस फोल्डर में कोई पीडीएफ फाइल नहीं मिली।")
            return
        }
        val names = pdfs.take(6).joinToString(", ") { it.first.removeSuffix(".pdf") }
        speak("सर, इस फोल्डर में ${pdfs.size} पीडीएफ फाइलें हैं, जैसे: $names")
    }

    private fun openPdfByName(query: String) {
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null) {
            speak("सर, कृपया पहले Select PDF Folder बटन दबाकर अपना डाउनलोड फोल्डर चुनें।")
            return
        }
        if (query.isEmpty()) {
            listSavedPdfs()
            return
        }
        val match = findBestMatchingPdf(pdfs, query)
        if (match != null) {
            speak("${match.first} खोल रहा हूँ, सर।")
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(match.second, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(viewIntent)
            } catch (e: ActivityNotFoundException) {
                speak("सर, टैबलेट में पीडीएफ खोलने वाला कोई ऐप नहीं मिला।")
            }
        } else {
            val available = pdfs.take(5).joinToString(", ") { it.first.removeSuffix(".pdf") }
            speak("सर, '$query' नाम की किताब नहीं मिली। आपके फोल्डर में ये किताबें हैं: $available")
        }
    }

    private fun handlePdfTopicSearch(cmd: String) {
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs == null || pdfs.isEmpty()) {
            speak("सर, पहले Select PDF Folder से अपनी किताबों वाला फोल्डर जोड़ें।")
            return
        }

        val matchedBook = findBestMatchingPdf(pdfs, extractBookQuery(cmd)) ?: pdfs.first()
        val stopWords = setOf("ask", "search", "about", "in", "from", "pdf", "book", "me", "mein", "batao", "ढूंढो", "बताओ")
        val bookWords = matchedBook.first.removeSuffix(".pdf").lowercase(Locale.getDefault()).split(" ", "_", "-").toSet()
        val keywords = cmd.split("\\s+".toRegex())
            .filter { it.length > 2 && it !in stopWords && it !in bookWords }

        if (keywords.isEmpty()) {
            speak("सर, कृपया टॉपिक का नाम भी बोलें, जैसे: ask science about photosynthesis.")
            return
        }

        speak("${matchedBook.first} में ${keywords.joinToString(" ")} ढूंढ रहा हूँ, सर।")

        Thread {
            try {
                contentResolver.openInputStream(matchedBook.second)?.use { stream ->
                    PDDocument.load(stream, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                        var bestPage = -1
                        var bestSnippet = ""
                        var bestScore = 0
                        val stripper = PDFTextStripper()

                        for (p in 1..doc.numberOfPages) {
                            stripper.startPage = p
                            stripper.endPage = p
                            val pageText = stripper.getText(doc)
                            val lower = pageText.lowercase(Locale.getDefault())
                            var score = 0
                            keywords.forEach { kw -> if (lower.contains(kw)) score += 1 }
                            if (score > bestScore) {
                                bestScore = score
                                bestPage = p
                                val firstIdx = keywords.mapNotNull { kw ->
                                    val idx = lower.indexOf(kw)
                                    if (idx >= 0) idx else null
                                }.minOrNull() ?: 0
                                val start = (firstIdx - 60).coerceAtLeast(0)
                                val end = (start + 450).coerceAtMost(pageText.length)
                                bestSnippet = cleanPdfTextForSpeech(pageText.substring(start, end))
                            }
                        }

                        runOnUiThread {
                            if (bestPage != -1) {
                                speak("Page $bestPage of ${matchedBook.first}. $bestSnippet")
                            } else {
                                speak("सर, ${matchedBook.first} में यह टॉपिक नहीं मिला।")
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { speak("पीडीएफ स्कैन करने में समस्या आई: ${t.message ?: "Memory error"}") }
            }
        }.start()
    }

    private fun setStudyTimer(minutes: Int) {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
            putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S. Study Timer")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        }
        try {
            startActivity(intent)
            speak("सर, $minutes मिनट का स्टडी टाइमर लगा दिया है।")
        } catch (e: Exception) {
            speak("सर, क्लॉक ऐप में टाइमर सेट नहीं हो पाया।")
        }
    }

    private fun setQuickAlarm(hour: Int) {
        val safeHour = hour.coerceIn(0, 23)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, safeHour)
            putExtra(AlarmClock.EXTRA_MINUTES, 0)
            putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S. Alarm")
        }
        try {
            startActivity(intent)
            speak("सर, $safeHour बजे का अलार्म सेट कर रहा हूँ।")
        } catch (e: Exception) {
            speak("सर, अलार्म सेट नहीं हो पाया।")
        }
    }

    private fun toggleTorch(turnOn: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (cameraId != null) {
                cm.setTorchMode(cameraId, turnOn)
                speak(if (turnOn) "टॉर्च चालू कर दी है, सर।" else "टॉर्च बंद कर दी है, सर।")
            } else {
                speak("सर, इस टैबलेट में फ्लैशलाइट उपलब्ध नहीं है।")
            }
        } catch (e: Exception) {
            speak("टॉर्च कंट्रोल करने में दिक्कत आई, सर।")
        }
    }

    private fun adjustVolume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        speak("वॉल्यूम एडजस्ट कर दिया है, सर।")
    }

    @SuppressLint("MissingPermission")
    private fun answerIncomingCall() {
        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
            tm.acceptRingingCall()
            speak("कॉल रिसीव कर रहा हूँ, सर।")
        } else {
            speak("कृपया कॉल उठाने की परमिशन दें, सर।")
        }
    }

    @SuppressLint("MissingPermission")
    private fun endActiveCall() {
        val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED) {
            tm.endCall()
            speak("कॉल काट दी गई है, सर।")
        }
    }

    private fun callContactByName(targetName: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED
        ) {
            speak("कृपया पहले कॉन्टैक्ट्स और फोन की परमिशन दें।")
            requestNeededPermissions()
            return
        }

        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$targetName%"),
            null
        )

        var phoneNumber: String? = null
        var matchedName: String? = null
        cursor?.use {
            if (it.moveToFirst()) {
                matchedName = it.getString(0)
                phoneNumber = it.getString(1)
            }
        }

        if (phoneNumber != null) {
            speak("$matchedName को कॉल मिला रहा हूँ, सर।")
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$phoneNumber"))
            startActivity(callIntent)
        } else {
            speak("माफ कीजिए सर, कॉन्टैक्ट्स में $targetName नाम नहीं मिला।")
        }
    }

    private fun openAppOrPdfFallback(targetName: String) {
        val pm = packageManager
        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        for (pkg in packages) {
            val label = pm.getApplicationLabel(pkg).toString().lowercase(Locale.getDefault())
            if (label.contains(targetName)) {
                val launchIntent = pm.getLaunchIntentForPackage(pkg.packageName)
                if (launchIntent != null) {
                    val wittyNote = when {
                        label.contains("youtube") -> "यूट्यूब खोल रहा हूँ सर—उम्मीद है पढ़ाई का ही लेक्चर देखेंगे!"
                        label.contains("instagram") -> "इंस्टाग्राम खोल रहा हूँ सर, पर रील्स में ज़्यादा वक्त मत गंवाइएगा।"
                        else -> "$label खोल रहा हूँ, सर।"
                    }
                    speak(wittyNote)
                    startActivity(launchIntent)
                    return
                }
            }
        }
        val pdfs = getPdfFilesFromLinkedFolder()
        if (pdfs != null) {
            val pdfMatch = findBestMatchingPdf(pdfs, extractBookQuery(targetName))
            if (pdfMatch != null) {
                openPdfByName(extractBookQuery(targetName))
                return
            }
        }
        speak("सर, टैबलेट में $targetName नाम का ऐप या किताब नहीं मिली।")
    }

    override fun onDestroy() {
        super.onDestroy()
        stopContinuousReadingOnly()
        focusTimer?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        speechRecognizer?.destroy()
        tts.shutdown()
    }
}
