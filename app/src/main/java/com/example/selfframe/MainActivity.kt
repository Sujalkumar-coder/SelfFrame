package com.example.selfframe

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageProxy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.camera.view.video.AudioConfig
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : ComponentActivity(), SensorEventListener {
    private lateinit var camera: LifecycleCameraController
    private lateinit var status: TextView
    private lateinit var recButton: Button
    private lateinit var autoButton: Button
    private val detector = FaceDetection.getClient()
    private val handler = Handler(Looper.getMainLooper())
    private val border = GradientDrawable()

    private var player: MediaPlayer? = null
    private var recording: Recording? = null
    private var started = false
    private var starting = false
    private var auto = false
    private var goodSince = 0L
    private var lastSpoken = 0L
    private var roll = 0f
    private var seconds = 0L

    data class Shot(val name: String, val min: Float, val max: Float, val y: Float)
    data class Problem(val text: String, val clip: Int)

    private val shots = listOf(
        Shot("Close-up", 0.35f, 0.55f, 0.45f),
        Shot("Talking", 0.22f, 0.38f, 0.40f),
        Shot("Half body", 0.12f, 0.22f, 0.30f))
    private var shot = 1
    // Positions as seen in the saved video
    private val places = listOf("Center" to 0.5f, "Left" to 0.33f, "Right" to 0.67f)
    private var place = 0

    private val needed = buildList {
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= 28) add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }.toTypedArray()

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (granted()) startCamera()
        else status.text = "Allow the permissions in phone Settings"
    }

    private fun granted() = needed.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC

        val root = FrameLayout(this)
        val preview = PreviewView(this)
        camera = LifecycleCameraController(this)
        preview.controller = camera
        root.addView(preview)

        status = TextView(this).apply {
            textSize = 28f
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            gravity = Gravity.CENTER
            setPadding(20, 60, 20, 30)
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bar = LinearLayout(this).apply { setPadding(10, 10, 10, 30) }
        fun button(label: String, action: (Button) -> Unit) = Button(this).also { b ->
            b.text = label
            b.textSize = 12f
            b.setOnClickListener { action(b) }
            bar.addView(b, LinearLayout.LayoutParams(0, -2, 1f))
        }
        autoButton = button("Auto: OFF") { setAuto(!auto) }
        recButton = button("REC") {
            when {
                starting -> cancelStart()
                recording != null -> recording?.stop()
                else -> record()
            }
        }
        button("Flip") { flip() }
        button(shots[shot].name) {
            shot = (shot + 1) % shots.size
            it.text = shots[shot].name
            goodSince = 0
        }
        button(places[place].first) {
            place = (place + 1) % places.size
            it.text = places[place].first
            goodSince = 0
        }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        ViewCompat.setOnApplyWindowInsetsListener(status) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(20 + insets.left, 24 + insets.top, 20 + insets.right, 30)
            windowInsets
        }
        ViewCompat.setOnApplyWindowInsetsListener(bar) { v, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(10 + insets.left, 10, 10 + insets.right, 16 + insets.bottom)
            windowInsets
        }

        root.foreground = border
        setContentView(root)
        if (!granted()) permissions.launch(needed)
    }

    private fun startCamera() {
        if (started) return
        started = true
        camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS or CameraController.VIDEO_CAPTURE)
        camera.setImageAnalysisAnalyzer(ContextCompat.getMainExecutor(this)) { analyze(it) }
        camera.initializationFuture.addListener({
            try {
                camera.cameraSelector =
                    if (camera.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA))
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    else CameraSelector.DEFAULT_BACK_CAMERA
                camera.bindToLifecycle(this)
            } catch (e: Exception) {
                status.text = "Camera could not start: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun flip() {
        if (!started || recording != null || starting || !camera.initializationFuture.isDone) return
        val next =
            if (camera.cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA)
                CameraSelector.DEFAULT_BACK_CAMERA
            else CameraSelector.DEFAULT_FRONT_CAMERA
        if (camera.hasCamera(next)) camera.cameraSelector = next
        goodSince = 0
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val matrix = Matrix().apply { setRotate(rotation.toFloat()) }
        val full = RectF(0f, 0f, proxy.width.toFloat(), proxy.height.toFloat())
        val crop = RectF(proxy.cropRect)
        matrix.mapRect(full)
        matrix.mapRect(crop)
        crop.offset(-full.left, -full.top)

        detector.process(InputImage.fromMediaImage(media, rotation))
            .addOnSuccessListener { faces ->
                update(check(faces.maxByOrNull { it.boundingBox.width() }, crop))
            }
            .addOnFailureListener { status.text = "Face detection error" }
            .addOnCompleteListener { proxy.close() }
    }

    private fun check(face: Face?, crop: RectF): Problem? {
        if (abs(roll) > 5) return Problem("Straighten the phone", R.raw.level)
        if (face == null) return Problem("I can't see you", R.raw.unseen)
        val box = face.boundingBox
        val x = (box.exactCenterX() - crop.left) / crop.width()
        val y = (box.exactCenterY() - crop.top) / crop.height()
        val size = box.height() / crop.height()
        val s = shots[shot]
        val target = places[place].second
        return when {
            size < s.min -> Problem("Come closer", R.raw.closer)
            size > s.max -> Problem("Move back", R.raw.back)
            x < target - 0.08f -> Problem("Move to your left", R.raw.left)
            x > target + 0.08f -> Problem("Move to your right", R.raw.right)
            y < s.y - 0.1f -> Problem("Move the camera up", R.raw.up)
            y > s.y + 0.1f -> Problem("Move the camera down", R.raw.down)
            abs(face.headEulerAngleZ) > 10 -> Problem("Keep your head straight", R.raw.head)
            abs(face.headEulerAngleY) > 15 -> Problem("Face the camera", R.raw.face)
            else -> null
        }
    }

    private fun update(problem: Problem?) {
        border.setStroke(20, if (problem == null) Color.GREEN else Color.RED)
        val now = SystemClock.elapsedRealtime()
        if (recording != null) {
            val time = "%d:%02d".format(seconds / 60, seconds % 60)
            status.text = "REC $time  ${problem?.text ?: "Good"}"
            return
        }
        if (starting) return
        status.text = problem?.text ?: "Perfect"
        if (problem != null) {
            goodSince = 0
            if (now - lastSpoken > 3000) {
                lastSpoken = now
                play(problem.clip)
            }
        } else if (goodSince == 0L) {
            goodSince = now
            if (now - lastSpoken > 2000) {
                lastSpoken = now
                play(R.raw.perfect)
            }
        } else if (auto && now - goodSince > 2500) {
            record()
        }
    }

    private fun play(clip: Int) {
        stopVoice()
        player = MediaPlayer.create(this, clip)?.apply { start() }
    }

    private fun stopVoice() {
        player?.release()
        player = null
    }

    private fun setAuto(on: Boolean) {
        auto = on
        goodSince = 0
        autoButton.text = if (on) "Auto: ON" else "Auto: OFF"
    }

    private fun record() {
        if (starting || recording != null || !started ||
            !camera.initializationFuture.isDone || !camera.isVideoCaptureEnabled) return
        starting = true
        setAuto(false)
        stopVoice()
        recButton.text = "CANCEL"
        status.text = "Get ready..."
        handler.postDelayed({ begin() }, 3000)
    }

    private fun cancelStart() {
        handler.removeCallbacksAndMessages(null)
        starting = false
        recButton.text = "REC"
    }

    @SuppressLint("MissingPermission")
    private fun begin() {
        if (!starting) return
        starting = false
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "take_${System.currentTimeMillis()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/SelfFrame")
            }
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()
        seconds = 0
        try {
            recording = camera.startRecording(
                output, AudioConfig.create(true), ContextCompat.getMainExecutor(this)
            ) { e ->
                if (e is VideoRecordEvent.Status) {
                    seconds = e.recordingStats.recordedDurationNanos / 1_000_000_000
                }
                if (e is VideoRecordEvent.Finalize) {
                    recording = null
                    goodSince = 0
                    recButton.text = "REC"
                    val text = if (e.hasError()) "Recording error ${e.error}, check your gallery"
                               else "Video saved to gallery"
                    Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                }
            }
            recButton.text = "STOP"
        } catch (e: Exception) {
            recButton.text = "REC"
            Toast.makeText(this, "Could not record: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (granted()) startCamera()
        val sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        if (starting) cancelStart()
        recording?.stop()
        stopVoice()
        super.onPause()
    }

    override fun onDestroy() {
        detector.close()
        super.onDestroy()
    }

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        if (x * x + y * y < 25) {
            roll = 0f
            return
        }
        var angle = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
        angle -= (angle / 90f).roundToInt() * 90f
        roll = roll * 0.8f + angle * 0.2f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
