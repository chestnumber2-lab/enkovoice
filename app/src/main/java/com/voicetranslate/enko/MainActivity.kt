package com.voicetranslate.enko

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale

/**
 * Two-way voice translator.
 *  - English → Korean: listens to English, translates on the device, reads Korean aloud.
 *  - Korean → English: listens to Korean, translates on the device, reads English aloud.
 * Translation is done by ML Kit (offline after the one-time Korean pack download);
 * speech uses the phone's own recogniser and text-to-speech engine.
 */
class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private enum class Direction { EN_TO_KO, KO_TO_EN }

    private lateinit var directionGroup: MaterialButtonToggleGroup
    private lateinit var micButton: MaterialButton
    private lateinit var statusText: TextView
    private lateinit var sourceLabel: TextView
    private lateinit var sourceText: TextView
    private lateinit var targetLabel: TextView
    private lateinit var targetText: TextView
    private lateinit var typedInputLayout: TextInputLayout
    private lateinit var typedInput: EditText
    private lateinit var translateTypedButton: MaterialButton
    private lateinit var speakButton: MaterialButton
    private lateinit var copyButton: MaterialButton
    private lateinit var autoSpeakSwitch: MaterialSwitch
    private lateinit var rateSlider: Slider

    private var direction = Direction.EN_TO_KO

    // Speech recognition
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false

    // Translation (both directions share the same Korean language pack)
    private lateinit var enToKo: Translator
    private lateinit var koToEn: Translator
    private var modelReady = false
    private var modelDownloading = false
    private var pendingText: String? = null

    // Text to speech
    private var tts: TextToSpeech? = null
    private var ttsInitialised = false

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening() else setStatus(getString(R.string.status_mic_denied))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Keep content clear of the status bar, navigation bar and keyboard (Android 15+ is edge-to-edge).
        val root = findViewById<android.view.View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        directionGroup = findViewById(R.id.directionGroup)
        micButton = findViewById(R.id.micButton)
        statusText = findViewById(R.id.statusText)
        sourceLabel = findViewById(R.id.sourceLabel)
        sourceText = findViewById(R.id.sourceText)
        targetLabel = findViewById(R.id.targetLabel)
        targetText = findViewById(R.id.targetText)
        typedInputLayout = findViewById(R.id.typedInputLayout)
        typedInput = findViewById(R.id.typedInput)
        translateTypedButton = findViewById(R.id.translateTypedButton)
        speakButton = findViewById(R.id.speakButton)
        copyButton = findViewById(R.id.copyButton)
        autoSpeakSwitch = findViewById(R.id.autoSpeakSwitch)
        rateSlider = findViewById(R.id.rateSlider)

        setupTranslators()
        tts = TextToSpeech(this, this)

        directionGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newDirection = if (checkedId == R.id.modeKoEn) Direction.KO_TO_EN else Direction.EN_TO_KO
            if (newDirection != direction) {
                if (isListening) {
                    recognizer?.cancel()
                    setListeningUi(false)
                }
                tts?.stop()
                direction = newDirection
                sourceText.text = ""
                targetText.text = ""
                typedInput.setText("")
                applyDirectionUi()
            }
        }
        applyDirectionUi()

        findViewById<MaterialButton>(R.id.cameraButton).setOnClickListener {
            startActivity(Intent(this, CameraActivity::class.java))
        }
        micButton.setOnClickListener {
            if (isListening) stopListening() else checkPermissionAndListen()
        }
        translateTypedButton.setOnClickListener {
            val text = typedInput.text.toString().trim()
            if (text.isNotEmpty()) {
                sourceText.text = text
                translate(text)
            }
        }
        speakButton.setOnClickListener { speakTarget(targetText.text.toString()) }
        copyButton.setOnClickListener {
            val text = targetText.text.toString()
            if (text.isNotBlank()) {
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Translation", text))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyDirectionUi() {
        val enKo = direction == Direction.EN_TO_KO
        sourceLabel.setText(if (enKo) R.string.label_english else R.string.label_korean_source)
        targetLabel.setText(if (enKo) R.string.label_korean else R.string.label_english_target)
        sourceText.setHint(if (enKo) R.string.placeholder_english else R.string.placeholder_korean_source)
        targetText.setHint(if (enKo) R.string.placeholder_korean else R.string.placeholder_english_target)
        typedInputLayout.hint = getString(if (enKo) R.string.type_hint else R.string.type_hint_ko)
        setListeningUi(isListening)
    }

    // ---------------------------------------------------------------- Translation

    private fun setupTranslators() {
        enToKo = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.KOREAN)
                .build()
        )
        koToEn = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.KOREAN)
                .setTargetLanguage(TranslateLanguage.ENGLISH)
                .build()
        )
        downloadModel()
    }

    private fun downloadModel() {
        if (modelDownloading) return
        modelDownloading = true
        setStatus(getString(R.string.status_downloading))
        val conditions = DownloadConditions.Builder().build()
        enToKo.downloadModelIfNeeded(conditions)
            .continueWithTask { task ->
                if (!task.isSuccessful) throw task.exception ?: Exception("download failed")
                koToEn.downloadModelIfNeeded(conditions)
            }
            .addOnSuccessListener {
                modelDownloading = false
                modelReady = true
                setStatus(getString(R.string.status_ready))
                pendingText?.let {
                    pendingText = null
                    translate(it)
                }
            }
            .addOnFailureListener { e ->
                modelDownloading = false
                setStatus(getString(R.string.status_download_failed, e.localizedMessage ?: "network error"))
            }
    }

    private fun translate(text: String) {
        if (!modelReady) {
            pendingText = text
            setStatus(getString(R.string.status_waiting_model))
            downloadModel()
            return
        }
        setStatus(getString(R.string.status_translating))
        val translator = if (direction == Direction.EN_TO_KO) enToKo else koToEn
        translator.translate(text)
            .addOnSuccessListener { result ->
                targetText.text = result
                setStatus(getString(R.string.status_ready))
                if (autoSpeakSwitch.isChecked) speakTarget(result)
            }
            .addOnFailureListener { e ->
                setStatus("Translation failed: ${e.localizedMessage}")
            }
    }

    // ---------------------------------------------------------------- Text to speech

    override fun onInit(status: Int) {
        ttsInitialised = status == TextToSpeech.SUCCESS
        if (!ttsInitialised) {
            Toast.makeText(this, "Text-to-speech is not available on this phone.", Toast.LENGTH_LONG).show()
            return
        }
        // Warn early if the Korean voice is missing (English is almost always installed).
        val r = tts?.isLanguageAvailable(Locale.KOREAN) ?: TextToSpeech.LANG_NOT_SUPPORTED
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            offerVoiceInstall(R.string.tts_missing)
        }
    }

    private fun offerVoiceInstall(messageRes: Int) {
        Snackbar.make(micButton, messageRes, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.tts_install) {
                try {
                    startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, "Open Settings → Text-to-speech and add the voice.", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun speakTarget(text: String) {
        if (text.isBlank() || !ttsInitialised) return
        val koreanOut = direction == Direction.EN_TO_KO
        val locale = if (koreanOut) Locale.KOREAN else Locale.US
        val result = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            offerVoiceInstall(if (koreanOut) R.string.tts_missing else R.string.tts_missing_en)
            return
        }
        tts?.setSpeechRate(rateSlider.value)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "translation-utterance")
    }

    // ---------------------------------------------------------------- Speech recognition

    private fun checkPermissionAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startListening()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun listenLanguageTag(): String {
        if (direction == Direction.KO_TO_EN) return "ko-KR"
        // Use the phone's own English variant (e.g. en-IN) when it has one; it copes better with local accents.
        val def = Locale.getDefault()
        return if (def.language == "en") def.toLanguageTag() else "en-US"
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus(getString(R.string.status_no_recognizer))
            return
        }
        tts?.stop()
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(listener)
            }
        }
        val tag = listenLanguageTag()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, tag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        sourceText.text = ""
        recognizer?.startListening(intent)
        setListeningUi(true)
        setStatus(getString(R.string.status_listening))
    }

    private fun stopListening() {
        recognizer?.stopListening()
        setListeningUi(false)
    }

    private fun setListeningUi(listening: Boolean) {
        isListening = listening
        val idleText = if (direction == Direction.EN_TO_KO) R.string.tap_to_speak else R.string.tap_to_speak_ko
        micButton.text = getString(if (listening) R.string.listening else idleText)
        micButton.setIconResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            setListeningUi(false)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (!partial.isNullOrBlank()) sourceText.text = partial
        }

        override fun onResults(results: Bundle?) {
            setListeningUi(false)
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
            if (text.isNullOrEmpty()) {
                setStatus(getString(R.string.status_heard_nothing))
                return
            }
            sourceText.text = text
            translate(text)
        }

        override fun onError(error: Int) {
            setListeningUi(false)
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> setStatus(getString(R.string.status_heard_nothing))
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> setStatus(getString(R.string.status_mic_denied))
                SpeechRecognizer.ERROR_CLIENT -> { /* usually caused by our own cancel(); ignore */ }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    // Reset a stuck recogniser so the next tap works.
                    recognizer?.destroy()
                    recognizer = null
                    setStatus(getString(R.string.status_error, error))
                }
                else -> setStatus(getString(R.string.status_error, error))
            }
        }
    }

    // ---------------------------------------------------------------- Misc

    private fun setStatus(message: String) {
        statusText.text = message
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        enToKo.close()
        koToEn.close()
        super.onDestroy()
    }
}
