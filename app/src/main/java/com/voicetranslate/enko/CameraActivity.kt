package com.voicetranslate.enko

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Size
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Lens-style camera: finds Korean text in the live camera image (or a gallery photo)
 * and paints the English translation over it. Everything runs on the phone.
 */
class CameraActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var frozenImage: ImageView
    private lateinit var overlay: TranslationOverlayView
    private lateinit var statusText: TextView
    private lateinit var captureButton: MaterialButton
    private lateinit var galleryButton: MaterialButton
    private lateinit var textButton: MaterialButton
    private lateinit var flashButton: MaterialButton

    private val recognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private lateinit var translator: Translator
    private var modelReady = false

    // Translation cache (main thread only)
    private val cache = LinkedHashMap<String, String>()
    private val inFlight = HashSet<String>()

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var camera: Camera? = null
    private var torchOn = false

    @Volatile private var frozen = false
    @Volatile private var busy = false
    private var lastAnalysisAt = 0L

    // The upright frame that produced the current results (used when capturing).
    private var lastFrame: Bitmap? = null
    private var currentBlocks: List<TranslationOverlayView.Block> = emptyList()

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera() else statusText.setText(R.string.camera_no_permission)
        }

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) loadFromGallery(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)

        previewView = findViewById(R.id.previewView)
        frozenImage = findViewById(R.id.frozenImage)
        overlay = findViewById(R.id.overlay)
        statusText = findViewById(R.id.cameraStatus)
        captureButton = findViewById(R.id.captureButton)
        galleryButton = findViewById(R.id.galleryButton)
        textButton = findViewById(R.id.textButton)
        flashButton = findViewById(R.id.flashButton)

        // Keep the bars clear of the status bar and navigation bar.
        val topBar = findViewById<View>(R.id.topBar)
        val bottomBar = findViewById<View>(R.id.bottomBar)
        val topPad = topBar.paddingTop
        val bottomPad = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.cameraRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(topBar.paddingLeft, topPad + bars.top, topBar.paddingRight, topBar.paddingBottom)
            bottomBar.setPadding(bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, bottomPad + bars.bottom)
            insets
        }

        overlay.lookup = { korean -> cache[korean] }
        overlay.setOnClickListener {
            // Tap to compare with the original, like Lens.
            overlay.showTranslations = !overlay.showTranslations
        }

        findViewById<MaterialButton>(R.id.backButton).setOnClickListener { finish() }
        flashButton.setOnClickListener { toggleTorch() }
        captureButton.setOnClickListener { if (frozen) unfreeze() else freeze() }
        galleryButton.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        textButton.setOnClickListener { showTextList() }

        setupTranslator()
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(Locale.US)
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    // ---------------------------------------------------------------- Translation

    private fun setupTranslator() {
        translator = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.KOREAN)
                .setTargetLanguage(TranslateLanguage.ENGLISH)
                .build()
        )
        statusText.setText(R.string.camera_preparing)
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                modelReady = true
                statusText.setText(R.string.camera_hint)
                currentBlocks.forEach { requestTranslation(it.korean) }
            }
            .addOnFailureListener { e ->
                statusText.text = "Couldn't get the Korean pack: ${e.localizedMessage}. Connect to the internet once."
            }
    }

    private fun requestTranslation(korean: String) {
        if (!modelReady || cache.containsKey(korean) || !inFlight.add(korean)) return
        translator.translate(korean)
            .addOnSuccessListener { english ->
                if (cache.size > 400) cache.remove(cache.keys.first())
                cache[korean] = english
                overlay.invalidate()
            }
            .addOnCompleteListener { inFlight.remove(korean) }
    }

    // ---------------------------------------------------------------- Camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

            val ratio43 = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            val preview = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio43).build())
                .build()
            preview.setSurfaceProvider(previewView.surfaceProvider)

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio43)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(1280, 960),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            analysis.setAnalyzer(analysisExecutor) { proxy ->
                val now = SystemClock.elapsedRealtime()
                if (frozen || busy || now - lastAnalysisAt < 500) {
                    proxy.close()
                    return@setAnalyzer
                }
                busy = true
                lastAnalysisAt = now
                val rotation = proxy.imageInfo.rotationDegrees
                val upright = try {
                    rotate(proxy.toBitmap(), rotation)
                } catch (e: Exception) {
                    null
                } finally {
                    proxy.close()
                }
                if (upright == null) {
                    busy = false
                    return@setAnalyzer
                }
                recognizer.process(InputImage.fromBitmap(upright, 0))
                    .addOnSuccessListener { text ->
                        if (!frozen) {
                            lastFrame = upright
                            showResults(text, upright.width, upright.height, fill = true)
                        }
                    }
                    .addOnCompleteListener { busy = false }
            }

            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                statusText.text = "Couldn't open the camera: ${e.localizedMessage}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "No flash on this camera", Toast.LENGTH_SHORT).show()
            return
        }
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        flashButton.text = if (torchOn) "Flash ✓" else getString(R.string.camera_flash)
    }

    // ---------------------------------------------------------------- Results

    private fun showResults(text: Text, width: Int, height: Int, fill: Boolean) {
        val blocks = text.textBlocks.mapNotNull { block ->
            val box = block.boundingBox ?: return@mapNotNull null
            val korean = block.text.replace('\n', ' ').trim()
            if (korean.isEmpty() || !hasHangul(korean)) null
            else TranslationOverlayView.Block(box, korean)
        }
        currentBlocks = blocks
        overlay.fillMode = fill
        overlay.setResults(blocks, width, height)
        blocks.forEach { requestTranslation(it.korean) }
        if (modelReady) {
            statusText.text = if (blocks.isEmpty()) getString(R.string.camera_hint)
            else getString(R.string.camera_found, blocks.size)
        }
    }

    private fun hasHangul(s: String): Boolean = s.any {
        it in '가'..'힣' || it in 'ᄀ'..'ᇿ' || it in '㄰'..'㆏'
    }

    // ---------------------------------------------------------------- Capture / gallery

    private fun freeze() {
        val frame = lastFrame
        if (frame == null) {
            Toast.makeText(this, R.string.camera_no_text, Toast.LENGTH_SHORT).show()
            return
        }
        frozen = true
        frozenImage.scaleType = ImageView.ScaleType.CENTER_CROP // same framing as the live preview
        frozenImage.setImageBitmap(frame)
        frozenImage.visibility = View.VISIBLE
        captureButton.setText(R.string.camera_retake)
    }

    private fun unfreeze() {
        frozen = false
        frozenImage.visibility = View.GONE
        frozenImage.setImageDrawable(null)
        overlay.clear()
        currentBlocks = emptyList()
        captureButton.setText(R.string.camera_capture)
        statusText.setText(R.string.camera_hint)
    }

    private fun loadFromGallery(uri: Uri) {
        frozen = true
        overlay.clear()
        statusText.setText(R.string.camera_reading)
        captureButton.setText(R.string.camera_back_live)
        analysisExecutor.execute {
            val bitmap = try {
                decodeUpright(uri, 2048)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (bitmap == null) {
                    Toast.makeText(this, "Couldn't open that picture", Toast.LENGTH_SHORT).show()
                    unfreeze()
                    return@runOnUiThread
                }
                frozenImage.scaleType = ImageView.ScaleType.FIT_CENTER
                frozenImage.setImageBitmap(bitmap)
                frozenImage.visibility = View.VISIBLE
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { text ->
                        showResults(text, bitmap.width, bitmap.height, fill = false)
                        if (currentBlocks.isEmpty()) statusText.setText(R.string.camera_no_text)
                    }
                    .addOnFailureListener { e -> statusText.text = "Couldn't read text: ${e.localizedMessage}" }
            }
        }
    }

    /** Loads a photo scaled down to about [maxSide] pixels and turned the right way up. */
    private fun decodeUpright(uri: Uri, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide || bounds.outHeight / (sample * 2) >= maxSide) {
            sample *= 2
        }
        val bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val orientation = contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        return rotate(bitmap, degrees)
    }

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
    }

    // ---------------------------------------------------------------- Text list

    private fun showTextList() {
        if (currentBlocks.isEmpty()) {
            Toast.makeText(this, R.string.camera_no_text, Toast.LENGTH_SHORT).show()
            return
        }
        val englishAll = currentBlocks.joinToString("\n") { cache[it.korean] ?: "…" }
        val message = currentBlocks.joinToString("\n\n") { b ->
            "${b.korean}\n→ ${cache[b.korean] ?: "(translating…)"}"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Korean → English")
            .setMessage(message)
            .setPositiveButton("Copy English") { _, _ ->
                val clipboard = getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(ClipData.newPlainText("Translation", englishAll))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Speak") { _, _ ->
                if (ttsReady) tts?.speak(englishAll, TextToSpeech.QUEUE_FLUSH, null, "camera-tts")
                else Toast.makeText(this, R.string.tts_missing_en, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    override fun onDestroy() {
        analysisExecutor.shutdown()
        recognizer.close()
        translator.close()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
