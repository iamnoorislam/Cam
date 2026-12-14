package com.cinecam.app

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.preference.PreferenceManager
import com.cinecam.app.camera.BokehStyle
import com.cinecam.app.camera.CamSettings
import com.cinecam.app.camera.CameraController
import com.cinecam.app.camera.CameraInfo
import com.cinecam.app.camera.FlashMode
import com.cinecam.app.camera.Look
import com.cinecam.app.camera.Mode
import com.cinecam.app.ui.AutoFitTextureView
import com.cinecam.app.ui.OverlayView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), CameraController.Listener {

    private enum class Pro { ISO, SHUTTER, FOCUS, WB, EV }

    private lateinit var controller: CameraController
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()

    private lateinit var texture: AutoFitTextureView
    private lateinit var overlay: OverlayView
    private lateinit var btnFlash: TextView
    private lateinit var btnTimer: TextView
    private lateinit var btnLook: TextView
    private lateinit var btnRaw: TextView
    private lateinit var txtSpec: TextView
    private lateinit var infoText: TextView
    private lateinit var recTime: TextView
    private lateinit var countdown: TextView
    private lateinit var flashCurtain: View
    private lateinit var proPanel: LinearLayout
    private lateinit var proSeek: SeekBar
    private lateinit var proLabel: TextView
    private lateinit var portraitPanel: LinearLayout
    private lateinit var bokehRow: LinearLayout
    private lateinit var bokehSeek: SeekBar
    private lateinit var bokehLabel: TextView
    private lateinit var chips: Map<Pro, TextView>
    private lateinit var lensRow: LinearLayout
    private lateinit var modeViews: Map<Mode, TextView>
    private lateinit var shutter: View
    private lateinit var thumb: ImageView

    private var sound: MediaActionSound? = null
    private var timerSec = 0
    private var countdownLeft = 0
    private var resumed = false
    private var lastUri: Uri? = null
    private var lastIsVideo = false
    private var recStartedAt = 0L

    private var proParam = Pro.ISO
    private var isoStops = listOf<Int>()
    private var shutterStops = listOf<Long>()
    private var wbModes = listOf<Int>()
    private var lensStops = listOf<Float>()

    private lateinit var orientationListener: OrientationEventListener
    private lateinit var sensorManager: SensorManager
    private var gravity: Sensor? = null
    private var smoothedRoll = 0f

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) startCameraIfReady()
            else toast("Camera permission is required")
        }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }

        PreferenceManager.setDefaultValues(this, R.xml.preferences, false)
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        controller = CameraController(this, this)

        bindViews()
        setupControls()
        setupGestures()

        sensorManager = getSystemService(SensorManager::class.java)!!
        gravity = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) controller.deviceOrientation = o
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        controller.settings = CamSettings.load(prefs)
        overlay.showGrid = prefs.getBoolean("grid", true)
        overlay.showLevel = prefs.getBoolean("level", true)
        sound = if (prefs.getBoolean("shutter_sound", true)) MediaActionSound().apply {
            load(MediaActionSound.SHUTTER_CLICK)
        } else null
        btnLook.text = controller.settings.look.label
        controller.bokehStyle = BokehStyle.from(prefs.getString("bokeh_style", BokehStyle.CREAMY.key))
        controller.bokehStrength = prefs.getInt("bokeh_strength", 60) / 100f
        refreshBokeh()
        btnRaw.isSelected = controller.settings.raw
        updateRawButton()
        orientationListener.enable()
        gravity?.let { sensorManager.registerListener(levelListener, it, SensorManager.SENSOR_DELAY_UI) }
        controller.start()

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { granted(it) }) startCameraIfReady() else permissionLauncher.launch(needed)
    }

    override fun onPause() {
        resumed = false
        cancelCountdown()
        controller.stop()
        orientationListener.disable()
        sensorManager.unregisterListener(levelListener)
        sound?.release(); sound = null
        recTime.visibility = View.GONE
        super.onPause()
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun startCameraIfReady() {
        if (!resumed || !granted(Manifest.permission.CAMERA) || !texture.isAvailable) return
        controller.surfaceTexture = texture.surfaceTexture
        controller.open()
    }

    // ------------------------------------------------------------------ views

    private fun bindViews() {
        texture = findViewById(R.id.texture)
        overlay = findViewById(R.id.overlay)
        btnFlash = findViewById(R.id.btnFlash)
        btnTimer = findViewById(R.id.btnTimer)
        btnLook = findViewById(R.id.btnLook)
        btnRaw = findViewById(R.id.btnRaw)
        txtSpec = findViewById(R.id.txtSpec)
        infoText = findViewById(R.id.infoText)
        recTime = findViewById(R.id.recTime)
        countdown = findViewById(R.id.countdown)
        flashCurtain = findViewById(R.id.flashCurtain)
        proPanel = findViewById(R.id.proPanel)
        proSeek = findViewById(R.id.proSeek)
        proLabel = findViewById(R.id.proLabel)
        portraitPanel = findViewById(R.id.portraitPanel)
        bokehRow = findViewById(R.id.bokehRow)
        bokehSeek = findViewById(R.id.bokehSeek)
        bokehLabel = findViewById(R.id.bokehLabel)
        lensRow = findViewById(R.id.lensRow)
        shutter = findViewById(R.id.shutter)
        thumb = findViewById(R.id.thumb)
        chips = mapOf(
            Pro.ISO to findViewById(R.id.chipIso),
            Pro.SHUTTER to findViewById(R.id.chipShutter),
            Pro.FOCUS to findViewById(R.id.chipFocus),
            Pro.WB to findViewById(R.id.chipWb),
            Pro.EV to findViewById(R.id.chipEv),
        )
        modeViews = mapOf(
            Mode.PORTRAIT to findViewById(R.id.modePortrait),
            Mode.PHOTO to findViewById(R.id.modePhoto),
            Mode.PRO to findViewById(R.id.modePro),
            Mode.VIDEO to findViewById(R.id.modeVideo),
        )
        texture.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            overlay.previewRect = RectF(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat())
        }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = startCameraIfReady()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                controller.surfaceTexture = null; return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun setupControls() {
        shutter.setOnClickListener { onShutterPressed() }
        findViewById<View>(R.id.btnSwitch).setOnClickListener {
            if (!controller.isRecording) controller.switchFacing()
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener {
            if (!controller.isRecording) startActivity(Intent(this, SettingsActivity::class.java))
        }
        btnFlash.setOnClickListener {
            val order = if (controller.mode == Mode.VIDEO) listOf(FlashMode.OFF, FlashMode.TORCH)
            else FlashMode.entries.toList()
            val next = order[(order.indexOf(controller.flash) + 1) % order.size]
            controller.setFlashMode(next)
            btnFlash.text = next.label
        }
        btnTimer.setOnClickListener {
            timerSec = when (timerSec) { 0 -> 3; 3 -> 10; else -> 0 }
            btnTimer.text = if (timerSec == 0) "TIMER OFF" else "TIMER ${timerSec}s"
        }
        btnLook.setOnClickListener {
            val next = controller.settings.look.next()
            prefs.edit().putString("look", next.key).apply()
            controller.setLook(next)
            btnLook.text = next.label
            toast(when (next) {
                Look.VIVID -> "Vivid: bright and punchy, highlights protected"
                Look.NATURAL -> "Natural: true-to-life tones"
                Look.CINEMATIC -> "Cinematic: soft roll-off, film-like"
                Look.FLAT -> "Flat: log-style, for grading"
            })
        }
        btnRaw.setOnClickListener {
            if (controller.mode == Mode.VIDEO) return@setOnClickListener
            val on = !controller.settings.raw
            prefs.edit().putBoolean("raw", on).apply()
            controller.setRaw(on)
            updateRawButton(on)
        }
        thumb.setOnClickListener { openLast() }
        setupBokeh()

        modeViews.forEach { (m, v) -> v.setOnClickListener { selectMode(m) } }
        selectMode(Mode.PHOTO, force = true)

        chips.forEach { (p, v) -> v.setOnClickListener { selectPro(p) } }
        findViewById<View>(R.id.chipReset).setOnClickListener {
            controller.resetManual()
            refreshChips(); selectPro(proParam)
        }
        proSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) applyPro(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    // ------------------------------------------------------------------ portrait / bokeh

    private fun setupBokeh() {
        bokehRow.removeAllViews()
        for (style in BokehStyle.entries) {
            val tv = TextView(this, null, 0, R.style.CamChip).apply {
                text = style.label
                tag = style
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    controller.bokehStyle = style
                    prefs.edit().putString("bokeh_style", style.key).apply()
                    refreshBokeh()
                    toast(style.hint)
                }
            }
            bokehRow.addView(tv)
        }
        bokehSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                controller.bokehStrength = progress / 100f
                prefs.edit().putInt("bokeh_strength", progress).apply()
                refreshBokehLabel()
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
    }

    private fun refreshBokeh() {
        val cur = controller.bokehStyle
        for (i in 0 until bokehRow.childCount) {
            val tv = bokehRow.getChildAt(i) as TextView
            val sel = tv.tag == cur
            tv.isSelected = sel
            tv.setTextColor(if (sel) getColor(R.color.accent) else 0xE6FFFFFF.toInt())
        }
        bokehSeek.progress = (controller.bokehStrength * 100).roundToInt()
        refreshBokehLabel()
    }

    private fun refreshBokehLabel() {
        val k = controller.bokehStrength
        bokehLabel.text = when (controller.bokehStyle) {
            BokehStyle.COLOR_POINT -> "B&W ${(k * 100).roundToInt()}%"
            BokehStyle.STUDIO -> "DARK ${(k * 100).roundToInt()}%"
            // f/8 at the left end of the slider, f/1.0 at the right
            else -> String.format(Locale.US, "f/%.1f", 8.0 * Math.pow(1.0 / 8.0, k.toDouble()))
        }
    }

    private fun updateRawButton(on: Boolean = controller.settings.raw) {
        btnRaw.setTextColor(if (on) getColor(R.color.accent) else 0x66FFFFFF)
    }

    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                controller.setZoom(controller.zoom * d.scaleFactor, final = false)
                highlightLens(controller.zoom * d.scaleFactor)
                return true
            }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                controller.setZoom(controller.zoom, final = true)
            }
        })
        var downAt = 0L
        texture.setOnTouchListener { v, e ->
            scale.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downAt = SystemClock.uptimeMillis()
                MotionEvent.ACTION_UP -> if (!scale.isInProgress && e.pointerCount == 1 &&
                    SystemClock.uptimeMillis() - downAt < 350) {
                    controller.focusAt(e.x / v.width, e.y / v.height)
                    overlay.showFocus(v.left + e.x, v.top + e.y)
                    v.performClick()
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------ modes & shutter

    private fun selectMode(m: Mode, force: Boolean = false) {
        if (controller.isRecording) return
        if (!force && m == controller.mode) return
        modeViews.forEach { (k, v) -> v.setTextColor(if (k == m) getColor(R.color.accent) else 0xB3FFFFFF.toInt()) }
        controller.setMode(m)
        proPanel.visibility = if (m == Mode.PRO || m == Mode.VIDEO) View.VISIBLE else View.GONE
        portraitPanel.visibility = if (m == Mode.PORTRAIT) View.VISIBLE else View.GONE
        if (m == Mode.PORTRAIT && !force) toast("Portrait: works on people. The blur is added after you take the shot")
        shutter.setBackgroundResource(if (m == Mode.VIDEO) R.drawable.shutter_video else R.drawable.shutter_photo)
        btnTimer.visibility = if (m == Mode.VIDEO) View.GONE else View.VISIBLE
        btnRaw.visibility = if (m == Mode.VIDEO || m == Mode.PORTRAIT) View.GONE else View.VISIBLE
        if (m == Mode.VIDEO && controller.flash != FlashMode.TORCH) btnFlash.text = FlashMode.OFF.label
        main.post { refreshChips(); selectPro(proParam) }
    }

    private fun onShutterPressed() {
        if (controller.mode == Mode.VIDEO) {
            controller.toggleRecording(); return
        }
        if (countdownLeft > 0) { cancelCountdown(); return }
        if (timerSec == 0) controller.takePicture() else startCountdown(timerSec)
    }

    private fun startCountdown(sec: Int) {
        countdownLeft = sec
        countdown.visibility = View.VISIBLE
        tick()
    }

    private fun tick() {
        if (countdownLeft <= 0) {
            countdown.visibility = View.GONE
            controller.takePicture(); return
        }
        countdown.text = countdownLeft.toString()
        countdownLeft--
        main.postDelayed(tickRunnable, 1000)
    }

    private val tickRunnable = Runnable { tick() }

    private fun cancelCountdown() {
        countdownLeft = 0
        main.removeCallbacks(tickRunnable)
        countdown.visibility = View.GONE
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_CAMERA) && prefs.getBoolean("volume_shutter", true)) {
            if (event.repeatCount == 0) onShutterPressed()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ controller callbacks

    override fun onCameraOpened(info: CameraInfo, spec: String, note: String?) {
        txtSpec.text = spec
        btnFlash.visibility = if (info.hasFlash) View.VISIBLE else View.GONE
        if (note != null) toast(note)
        buildStops(info)
        buildLensRow(info)
        refreshChips()
        selectPro(proParam)
    }

    override fun onPreviewSize(size: Size) {
        // Activity is portrait-only, so the landscape sensor buffer is shown rotated.
        texture.setAspectRatio(size.height, size.width)
    }

    override fun onShutter() {
        sound?.play(MediaActionSound.SHUTTER_CLICK)
        flashCurtain.alpha = 0.85f
        flashCurtain.animate().alpha(0f).setDuration(220).start()
    }

    override fun onPhotoSaved(uri: Uri) { lastUri = uri; lastIsVideo = false; loadThumb(uri) }

    override fun onVideoSaved(uri: Uri) { lastUri = uri; lastIsVideo = true; loadThumb(uri) }

    override fun onRecordingChanged(recording: Boolean) {
        shutter.setBackgroundResource(if (recording) R.drawable.shutter_recording else R.drawable.shutter_video)
        sound?.play(if (recording) MediaActionSound.START_VIDEO_RECORDING else MediaActionSound.STOP_VIDEO_RECORDING)
        if (recording) {
            recStartedAt = SystemClock.elapsedRealtime()
            recTime.visibility = View.VISIBLE
            main.post(recTicker)
        } else {
            main.removeCallbacks(recTicker)
            recTime.visibility = View.GONE
        }
    }

    private val recTicker = object : Runnable {
        override fun run() {
            val s = (SystemClock.elapsedRealtime() - recStartedAt) / 1000
            recTime.text = String.format(Locale.US, "● %02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
            main.postDelayed(this, 500)
        }
    }

    override fun onLiveReadout(iso: Int?, exposureNs: Long?, focusDiopters: Float?) {
        val parts = mutableListOf<String>()
        iso?.let { parts += "ISO $it" }
        exposureNs?.let { parts += formatShutter(it) }
        parts += String.format(Locale.US, "%.1fx", controller.zoom)
        infoText.text = parts.joinToString("   ")
    }

    override fun onMessage(msg: String) = toast(msg)

    // ------------------------------------------------------------------ lenses

    private fun buildLensRow(info: CameraInfo) {
        lensRow.removeAllViews()
        val r = info.zoomRange
        val candidates = mutableListOf<Float>()
        if (r.lower < 0.95f) candidates += r.lower
        candidates += listOf(1f, 2f, 3f, 6f, 10f).filter { it >= r.lower && it <= r.upper }
        lensStops = candidates.distinct().take(5)
        if (lensStops.size <= 1) return
        for (z in lensStops) {
            val tv = TextView(this).apply {
                text = formatZoom(z)
                setTextColor(0xE6FFFFFF.toInt())
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_chip)
                val size = dp(40)
                layoutParams = LinearLayout.LayoutParams(size, size).apply { marginStart = dp(5); marginEnd = dp(5) }
                setOnClickListener { controller.setZoom(z, final = true); highlightLens(z) }
            }
            lensRow.addView(tv)
        }
        highlightLens(controller.zoom)
    }

    private fun highlightLens(z: Float) {
        if (lensStops.isEmpty()) return
        val nearest = lensStops.filter { it <= z + 0.01f }.maxOrNull() ?: lensStops.first()
        for (i in 0 until lensRow.childCount) {
            val tv = lensRow.getChildAt(i) as TextView
            val stop = lensStops[i]
            val sel = stop == nearest
            tv.isSelected = sel
            tv.text = if (sel && abs(z - stop) > 0.05f) formatZoom(z) else formatZoom(stop)
            tv.setTextColor(if (sel) getColor(R.color.accent) else 0xE6FFFFFF.toInt())
        }
    }

    private fun formatZoom(z: Float): String =
        if (z < 1f || abs(z - z.roundToInt()) > 0.05f) String.format(Locale.US, "%.1f", z) + "×"
        else "${z.roundToInt()}×"

    // ------------------------------------------------------------------ pro controls

    private fun buildStops(info: CameraInfo) {
        val iso = info.isoRange
        isoStops = if (iso == null || !info.supportsManualSensor) emptyList() else
            listOf(25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
                2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 25600, 51200)
                .filter { it >= iso.lower && it <= iso.upper }
        val exp = info.exposureRange
        val denoms = listOf(8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320,
            250, 200, 160, 125, 100, 80, 60, 50, 48, 40, 30, 25, 24, 20, 15, 13, 10, 8, 6, 5, 4, 3, 2)
        val longs = listOf(1.0, 2.0, 4.0, 8.0, 15.0, 30.0)
        shutterStops = if (exp == null || !info.supportsManualSensor) emptyList() else
            (denoms.map { 1_000_000_000L / it } + longs.map { (it * 1_000_000_000L).toLong() })
                .filter { it >= exp.lower && it <= exp.upper }
        val wbOrder = listOf(
            CaptureRequest.CONTROL_AWB_MODE_AUTO, CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT, CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT, CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_TWILIGHT, CaptureRequest.CONTROL_AWB_MODE_SHADE,
        )
        wbModes = wbOrder.filter { it in info.awbModes }
        chips[Pro.ISO]?.visibility = if (isoStops.isEmpty()) View.GONE else View.VISIBLE
        chips[Pro.SHUTTER]?.visibility = if (shutterStops.isEmpty()) View.GONE else View.VISIBLE
        chips[Pro.FOCUS]?.visibility = if (info.minFocusDistance > 0f) View.VISIBLE else View.GONE
        chips[Pro.WB]?.visibility = if (wbModes.size > 1) View.VISIBLE else View.GONE
        chips[Pro.EV]?.visibility = if (info.evRange.upper > info.evRange.lower) View.VISIBLE else View.GONE
    }

    private fun wbLabel(m: Int) = when (m) {
        CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT -> "2800K"
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT -> "4000K"
        CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "3200K"
        CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT -> "5500K"
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "6500K"
        CaptureRequest.CONTROL_AWB_MODE_TWILIGHT -> "TWILIGHT"
        CaptureRequest.CONTROL_AWB_MODE_SHADE -> "7500K"
        else -> "AUTO"
    }

    private fun formatShutter(ns: Long): String =
        if (ns >= 500_000_000L) String.format(Locale.US, "%.1fs", ns / 1e9)
        else "1/${(1e9 / ns).roundToInt()}"

    private fun focusLabel(d: Float?): String = when {
        d == null -> "AF"
        d <= 0.01f -> "∞"
        else -> String.format(Locale.US, "%.2fm", 1f / d)
    }

    private fun evLabel(i: Int): String {
        val ev = i * (controller.info?.evStep ?: 0f)
        return String.format(Locale.US, "%+.1f", ev)
    }

    private fun refreshChips() {
        chips[Pro.ISO]?.text = "ISO " + (controller.manualIso?.toString() ?: "A")
        chips[Pro.SHUTTER]?.text = "S " + (controller.manualExposureNs?.let { formatShutter(it) } ?: "A")
        chips[Pro.FOCUS]?.text = "MF " + focusLabel(controller.manualFocus)
        chips[Pro.WB]?.text = "WB " + wbLabel(controller.awbMode)
        chips[Pro.EV]?.text = "EV " + evLabel(controller.evIndex)
    }

    private fun selectPro(p: Pro) {
        proParam = p
        chips.forEach { (k, v) -> v.isSelected = k == p }
        val info = controller.info ?: return
        when (p) {
            Pro.ISO -> {
                proSeek.max = isoStops.size
                proSeek.progress = controller.manualIso?.let { isoStops.indexOf(it) + 1 } ?: 0
            }
            Pro.SHUTTER -> {
                proSeek.max = shutterStops.size
                proSeek.progress = controller.manualExposureNs?.let { shutterStops.indexOf(it) + 1 } ?: 0
            }
            Pro.FOCUS -> {
                proSeek.max = 100
                val mf = controller.manualFocus
                proSeek.progress = if (mf == null || info.minFocusDistance <= 0f) 0
                else 1 + ((mf / info.minFocusDistance) * 99).roundToInt()
            }
            Pro.WB -> {
                proSeek.max = (wbModes.size - 1).coerceAtLeast(0)
                proSeek.progress = wbModes.indexOf(controller.awbMode).coerceAtLeast(0)
            }
            Pro.EV -> {
                proSeek.max = info.evRange.upper - info.evRange.lower
                proSeek.progress = controller.evIndex - info.evRange.lower
            }
        }
        proLabel.text = chips[p]?.text
    }

    private fun applyPro(progress: Int) {
        val info = controller.info ?: return
        when (proParam) {
            Pro.ISO -> controller.manualIso = if (progress == 0) null else isoStops.getOrNull(progress - 1)
            Pro.SHUTTER -> controller.manualExposureNs = if (progress == 0) null else shutterStops.getOrNull(progress - 1)
            Pro.FOCUS -> controller.manualFocus =
                if (progress == 0) null else info.minFocusDistance * (progress - 1) / 99f
            Pro.WB -> controller.awbMode = wbModes.getOrElse(progress) { CaptureRequest.CONTROL_AWB_MODE_AUTO }
            Pro.EV -> controller.evIndex = progress + info.evRange.lower
        }
        controller.refresh()
        refreshChips()
        proLabel.text = chips[proParam]?.text
    }

    // ------------------------------------------------------------------ helpers

    private val levelListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val roll = Math.toDegrees(atan2(e.values[0].toDouble(), e.values[1].toDouble())).toFloat()
            var d = roll - smoothedRoll
            if (d > 180) d -= 360f
            if (d < -180) d += 360f
            smoothedRoll += d * 0.2f
            overlay.rollDeg = smoothedRoll
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    private fun loadThumb(uri: Uri) {
        val px = dp(52)
        bg.execute {
            val bmp = runCatching { contentResolver.loadThumbnail(uri, Size(px * 2, px * 2), null) }.getOrNull()
            main.post { if (bmp != null) thumb.setImageBitmap(bmp) }
        }
    }

    private fun openLast() {
        val uri = lastUri ?: return
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, if (lastIsVideo) "video/mp4" else "image/jpeg")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(i) }.onFailure { toast("No gallery app found") }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
