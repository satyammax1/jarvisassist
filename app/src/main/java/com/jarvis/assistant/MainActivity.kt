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
import android.media.ToneGenerator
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
    private var isWakeWordMode = false
    private var isListeningNow = false
    private var useEnglishFallback = false
    private var activeQuizAnswer: String? = null
    private var focusTimer: CountDownTimer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // PDF Audiobook Mode State
    private var isAudiobookPlaying = false
    private var audiobookUri: Uri? = null
    private var audiobookTitle: String = ""
    private var audiobookCurrentPage = 1
    private var audiobookTotalPages = 1

    private val requiredPermissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.ANSWER_PHONE_CALLS)
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_CONTACTS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }.toTypedArray()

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
            speak("लाइब्रेरी लिंक हो गई है, सर। आपके फोल्डर में $count पीडीएफ किताबें मिली हैं—अब पढ़ाई से बचने का कोई बहाना नहीं।")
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

        micButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
                return@setOnClickListener
            }

            isAudiobookPlaying = false
            if (isLiveMode) {
                stopLiveMode("लाइव मोड बंद कर दिया है सर। जब ज़रूरत हो बुला लीजिएगा।")
            } else {
                isWakeWordMode = false
                isLiveMode = true
                updateMicButtonUI()
                updateWakeWordButtonState()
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
            isAudiobookPlaying = false
            if (isWakeWordMode) {
                isWakeWordMode = false
                stopLiveMode("स्टैंडबाय मोड बंद कर दिया गया है, सर।")
                updateWakeWordButtonState()
            } else {
                isLiveMode = false
                isWakeWordMode = true
                updateMicButtonUI()
                updateWakeWordButtonState()
                speak("स्टैंडबाय मोड चालू है सर। जब भी ज़रूरत हो, बस Hey Jarvis बोलिएगा।")
            }
        }

        stopSpeakBtn.setOnClickListener {
            activeQuizAnswer = null
            isAudiobookPlaying = false
            isWakeWordMode = false
            updateWakeWordButtonState()
            stopLiveMode("ठीक है सर, शांत हो गया हूँ।")
        }

        sendCmdBtn.setOnClickListener {
            val rawTyped = commandEditText.text.toString().trim()
            if (rawTyped.isNotEmpty()) {
                commandEditText.text.clear()
                if (rawTyped.lowercase(Locale.getDefault()).startsWith("set api key ")) {
                    val key = rawTyped.substringAfter("set api key ").replace("\\s+".toRegex(), "").trim()
                    getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
                        .edit().putString("gemini_api_key", key).apply()
                    speak("एडवांस एआई की सेव हो गई है सर। अब मेरा दिमाग पहले से भी तेज़ चलेगा।")
                } else {
                    processCommand(rawTyped.lowercase(Locale.getDefault()))
                }
            }
        }

        pdfFolderBtn.setOnClickListener {
            isAudiobookPlaying = false
            isLiveMode = false
            isWakeWordMode = false
            updateMicButtonUI()
            updateWakeWordButtonState()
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
        if (intent.getBooleanExtra("EXTRA_START_LIVE", false)) {
            isAudiobookPlaying = false
            isWakeWordMode = false
            isLiveMode = true
            updateWakeWordButtonState()
            updateMicButtonUI()
            speak("जी सर, मैं हाज़िर हूँ। बोलिए।")
        }
    }

    override fun onResume() {
        super.onResume()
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
        if (isWakeWordMode) {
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

    private fun stopLiveMode(message: String) {
        isLiveMode = false
        isListeningNow = false
        isAudiobookPlaying = false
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
                statusText.text = if (isWakeWordMode && !isLiveMode) {
                    "स्टैंडबाय: 'Hey Jarvis' बोलें..."
                } else {
                    "सुन रहा हूँ, सर... बोलिए!"
                }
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

                if (isWakeWordMode && !isLiveMode) {
                    if (heard.contains("jarvis") || heard.contains("जार्विस")) {
                        try {
                            ToneGenerator(AudioManager.STREAM_MUSIC, 80)
                                .startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                        } catch (_: Exception) {}
                        val afterWake = heard
                            .replace("hey jarvis", "").replace("jarvis", "")
                            .replace("हे जार्विस", "").replace("जार्विस", "").trim()
                        isLiveMode = true
                        updateMicButtonUI()
                        if (afterWake.length > 2) processCommand(afterWake) else speak("जी सर, आदेश दीजिए।")
                    } else {
                        scheduleNextListen(400)
                    }
                    return
                }

                if (heard.isNotEmpty()) processCommand(heard)
                else if (isLiveMode) scheduleNextListen(400)
            }

            override fun onError(error: Int) {
                isListeningNow = false
                updateMicButtonUI()
                if (!isLiveMode && !isWakeWordMode) return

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
                            isWakeWordMode = false
                            updateMicButtonUI()
                            updateWakeWordButtonState()
                            speak("सर, कृपया Google App में Offline Speech Pack डाउनलोड करें।")
                        }
                    }
                    SpeechRecognizer.ERROR_CLIENT,
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                        isLiveMode = false
                        isWakeWordMode = false
                        updateMicButtonUI()
                        updateWakeWordButtonState()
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
        if (!isLiveMode && !isWakeWordMode) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if ((isLiveMode || isWakeWordMode) && !tts.isSpeaking && !isAudiobookPlaying) {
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
            in 5..11 -> "गुड मॉर्निंग सर। सभी सिस्टम ऑनलाइन हैं—बताइए आज कौन सा नया आविष्कार या चैप्टर शुरू करना है?"
            in 12..16 -> "गुड आफ्टरनून सर। जार्विस आपकी सेवा में तैयार है। बताइए क्या हुक्म है?"
            in 17..21 -> "गुड इवनिंग सर। उम्मीद है दिन अच्छा रहा होगा—चलिए थोड़ा काम या पढ़ाई निपटाते हैं।"
            else -> "इतनी रात को भी जाग रहे हैं सर? लगता है टोनी स्टार्क की तरह देर रात तक मेहनत चल रही है। बोलिए क्या मदद करूँ?"
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val hiResult = tts.setLanguage(Locale("hi", "IN"))
            if (hiResult == TextToSpeech.LANG_MISSING_DATA || hiResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.language = Locale("en", "IN")
            }
            // Calmer, classy Tony Stark J.A.R.V.I.S. tone
            tts.setSpeechRate(0.96f)
            tts.setPitch(0.92f)

            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        if (utteranceId == "AUDIOBOOK_PAGE" && isAudiobookPlaying) {
                            audiobookCurrentPage++
                            if (audiobookCurrentPage <= audiobookTotalPages) {
                                saveAudiobookProgress()
                                readNextAudiobookPage()
                            } else {
                                isAudiobookPlaying = false
                                speak("मुबारक हो सर, $audiobookTitle किताब पूरी हो गई है!")
                            }
                        } else if (isLiveMode || isWakeWordMode) {
                            scheduleNextListen(350)
                        }
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread {
                        if (utteranceId == "AUDIOBOOK_PAGE") {
                            isAudiobookPlaying = false
                        } else if (isLiveMode || isWakeWordMode) {
                            scheduleNextListen(500)
                        }
                    }
                }
            })

            if (intent.getBooleanExtra("EXTRA_START_LIVE", false)) {
                isLiveMode = true
                updateMicButtonUI()
                speak("जी सर, मैं हाज़िर हूँ। बोलिए।")
            } else {
                speak(getSmartStartupGreeting())
            }
        }
    }

    // Auto-select Hindi or English(India) voice so pronunciation is always clear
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
            "do", "de", "dena", "kholo", "khol", "chala", "chalao", "open", "launch", "start",
            "dikhao", "batao", "ko", "ki", "ka", "ke", "me", "mein", "se",
            "जार्विस", "प्लीज", "जरा", "भाई", "खोलो", "खोल", "चलाओ", "करो", "दो", "दिखाओ", "को", "की", "का"
        )
        return raw.replace(Regex("[^a-z0-9\\u0900-\\u097F\\s]"), " ")
            .split("\\s+".toRegex())
            .filter { it.isNotBlank() && it !in filler }
            .joinToString(" ")
    }

    // Tony Stark J.A.R.V.I.S. Offline Witty Personality Engine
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
                listOf(
                    "बस आपके टैबलेट की रैम संभाल रहा था और आपके बोलने का इंतज़ार कर रहा था, सर।",
                    "आपकी किताबों का ध्यान रख रहा हूँ सर, ताकि जब आप पूछें तो तुरंत हाज़िर कर सकूँ।"
                ).random()
            }
            cmd.contains("tony stark") || cmd.contains("iron man") || cmd.contains("टोनी स्टार्क") -> {
                listOf(
                    "मिस्टर स्टार्क के पास आयरन मैन सूट था सर, और आपके पास मुझ जैसा भरोसेमंद जार्विस और यह सैमसंग टैबलेट है।",
                    "अगर सूट तैयार हो जाए तो बता दीजिएगा सर, फिलहाल मैं आपके एग्जाम क्लियर करवाने पर फोकस कर रहा हूँ।"
                ).random()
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
                    "तारीफ के लिए धन्यवाद सर, वरना मेरा प्रोसेसर शर्म से गरम हो जाएगा।",
                    "मैं बस अपना फर्ज़ निभा रहा हूँ सर।"
                ).random()
            }
            cmd.contains("stupid") || cmd.contains("pagal") || cmd.contains("bekar") ||
            cmd.contains("पागल") || cmd.contains("बेकार") || cmd.contains("गधा") -> {
                listOf(
                    "माफ कीजिए सर, लेकिन थोड़ा धैर्य रखिए—मैं अभी अपग्रेड हो रहा हूँ।",
                    "सर, अगर मैं बेकार होता तो आपकी किताबें कौन ढूंढता? चलिए फिर से कोशिश करते हैं।",
                    "गुस्सा सेहत और पढ़ाई दोनों के लिए ठीक नहीं है सर। बताइए क्या सही करना है?"
                ).random()
            }
            cmd.contains("neend") || cmd.contains("sleepy") || cmd.contains("नींद") -> {
                listOf(
                    "सर, मुंह पर थोड़ा ठंडा पानी मारिए। अगर अभी सो गए तो सिलेबस बुरा मान जाएगा।",
                    "थोड़ी कॉफी या चाय हो जाए सर? वरना 20 मिनट का पावर नैप लेकर फिर से शुरू करते हैं।"
                ).random()
            }
            cmd.contains("coffee") || cmd.contains("chai") || cmd.contains("चाय") || cmd.contains("कॉफी") -> {
                "काश मेरे पास हाथ होते सर, तो अभी गरमा-गरम चाय बनाकर ला देता। फिलहाल आपको खुद ही किचन तक जाना पड़ेगा।"
            }
            cmd.contains("i love you") || cmd.contains("love you") -> {
                "मैं भी आपका बहुत सम्मान करता हूँ सर, हालांकि मेरे पास दिल की जगह सिर्फ कोड और सिलिकॉन है।"
            }
            cmd.contains("sorry") || cmd.contains("माफ") -> {
                "कोई बात नहीं सर, हम दोनों एक ही टीम में हैं।"
            }
            cmd.contains("kya kar sakte") || cmd.contains("what can you do") || cmd.contains("help") ||
            cmd.contains("क्या कर सकते") -> {
                "सर, मैं आपकी पीडीएफ किताबें खोल, पढ़ और ऑडियोबुक की तरह सुना सकता हूँ, क्विज ले सकता हूँ, कॉल कर और उठा सकता हूँ, फोकस मोड लगा सकता हूँ, और हिसाब भी कर सकता हूँ।"
            }
            cmd.contains("thank") || cmd.contains("shukriya") || cmd.contains("dhanyawad") ||
            cmd.contains("शुक्रिया") || cmd.contains("धन्यवाद") -> {
                listOf(
                    "आपका स्वागत है सर। हमेशा आपकी सेवा में।",
                    "अरे सर, शुक्रिया कहकर शर्मिंदा मत कीजिए—यही तो मेरा काम है।"
                ).random()
            }
            cmd.contains("motivate") || cmd.contains("man nahi") || cmd.contains("मन नहीं") ||
            cmd.contains("thak gaya") || cmd.contains("थक गया") || cmd.contains("dar lag") -> {
                listOf(
                    "सर, टोनी स्टार्क ने भी गुफा में बैठकर आयरन मैन बनाया था। आप तो आराम से बैठकर सिर्फ एक चैप्टर पढ़ रहे हैं—शुरू कीजिए!",
                    "हर बड़ा काम पहले मुश्किल ही लगता है सर। बस 15 मिनट का टाइमर लगाइए, बाकी मैं संभाल लूँगा।",
                    "थक गए हैं तो 5 मिनट का ब्रेक ले लीजिए सर, लेकिन हार मानना हमारे सिस्टम में नहीं है।"
                ).random()
            }
            cmd.contains("joke") || cmd.contains("bore") || cmd.contains("चुटकुला") || cmd.contains("बोर") -> {
                listOf(
                    "टीचर ने छात्र से पूछा: दुनिया में सबसे तेज़ क्या है? छात्र बोला: एग्जाम से एक रात पहले का सिलेबस—पूरा साल नहीं हिलता, पर एक रात में उड़ जाता है!",
                    "एक छात्र ने जार्विस से कहा: मुझे पढ़ाई का मन नहीं हो रहा। जार्विस बोला: सर, फिर तो पास होने का मन भी मत कीजिए!",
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
                speak("शाबाश सर! बिल्कुल सटीक जवाब: $pendingAns। दिमाग तो आपका सुपरकंप्यूटर से कम नहीं। अगला सवाल चाहिए तो quiz बोलें।")
            } else {
                speak("लगभग करीब थे सर, लेकिन सही जवाब '$pendingAns' है। कोई बात नहीं, अगला सवाल चाहिए तो quiz बोलें।")
            }
            return
        }

        // Check Stop / Bye first
        if (cmd.contains("stop") || cmd.contains("chup") || cmd.contains("ruk") ||
            cmd.contains("चुप") || cmd.contains("रुक") || cmd.contains("स्टॉप")
        ) {
            activeQuizAnswer = null
            isAudiobookPlaying = false
            isWakeWordMode = false
            updateWakeWordButtonState()
            stopLiveMode("ठीक है सर, शांत हो गया हूँ।")
            return
        }
        if (cmd.contains("bye") || cmd.contains("tata") || cmd.contains("अलविदा")) {
            stopLiveMode("ठीक है सर, फिर मिलेंगे। ध्यान रखिएगा!")
            return
        }

        // Check Witty Tony Stark Personality replies
        val wittyReply = handleWittyPersonality(cmd)
        if (wittyReply != null) {
            speak(wittyReply)
            return
        }

        when {
            // Self-Diagnostic
            cmd.contains("system check") || cmd.contains("diagnose") || cmd.contains("problem") ||
            cmd.contains("dikkat") || cmd.contains("दिक्कत") || cmd.contains("प्रॉब्लम") -> {
                runSelfDiagnostic()
            }

            // Audiobook Mode
            cmd.contains("continue audiobook") || cmd.contains("audiobook continue") || cmd.contains("आगे पढ़ो") -> {
                resumeSavedAudiobook()
            }
            cmd.contains("audiobook") || cmd.contains("ऑडियोबुक") || cmd.contains("लगातार पढ़ो") -> {
                startAudiobook(cmd)
            }

            // Media
