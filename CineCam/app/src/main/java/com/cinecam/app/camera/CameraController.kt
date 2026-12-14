package com.cinecam.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class Mode { PORTRAIT, PHOTO, PRO, VIDEO }
enum class FlashMode(val label: String) { OFF("FLASH OFF"), AUTO("FLASH AUTO"), ON("FLASH ON"), TORCH("TORCH") }

/**
 * All Camera2 work happens on one background thread. Public methods just post to it.
 * Listener callbacks are always delivered on the main thread.
 */
class CameraController(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onCameraOpened(info: CameraInfo, spec: String, note: String?)
        fun onPreviewSize(size: Size)
        fun onShutter()
        fun onPhotoSaved(uri: Uri)
        fun onVideoSaved(uri: Uri)
        fun onRecordingChanged(recording: Boolean)
        fun onLiveReadout(iso: Int?, exposureNs: Long?, focusDiopters: Float?)
        fun onMessage(msg: String)
    }

    companion object { private const val TAG = "CineCam" }

    private val manager: CameraManager = context.getSystemService(CameraManager::class.java)!!
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private val executor = Executor { r -> handler?.post(r) }

    @Volatile var surfaceTexture: SurfaceTexture? = null
    @Volatile var settings = CamSettings()
    @Volatile var mode = Mode.PHOTO; private set
    @Volatile var facing = CameraCharacteristics.LENS_FACING_BACK; private set
    @Volatile var flash = FlashMode.OFF
    @Volatile var zoom = 1f; private set
    @Volatile var deviceOrientation = 0
    @Volatile var isRecording = false; private set
    @Volatile var info: CameraInfo? = null; private set
    @Volatile var videoConfig: VideoConfig? = null; private set
    @Volatile var photoTarget: PhotoTarget? = null; private set

    // Manual controls (null = automatic)
    @Volatile var manualIso: Int? = null
    @Volatile var manualExposureNs: Long? = null
    @Volatile var manualFocus: Float? = null
    @Volatile var evIndex = 0
    @Volatile var awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO

    // Portrait
    @Volatile var bokehStyle = BokehStyle.CREAMY
    @Volatile var bokehStrength = 0.6f

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var recorderSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var pendingVideo: PendingVideo? = null
    private var lastResult: TotalCaptureResult? = null
    private var curve: TonemapCurve? = null
    private var afRegions: Array<MeteringRectangle>? = null
    private var maxResActive = false
    private var forceNoMaxRes = false
    private var forceNoRaw = false
    private var lastReadout = 0L

    // still-capture state machine
    private enum class St { IDLE, WAIT_AF, WAIT_PRECAPTURE, WAIT_NON_PRECAPTURE }
    private var st = St.IDLE
    private var stDeadline = 0L
    private var needPrecapture = false
    private var stillName = ""
    private var rawImage: Image? = null
    private var rawResult: TotalCaptureResult? = null

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        if (thread != null) return
        thread = HandlerThread("CameraThread").also { it.start() }
        handler = Handler(thread!!.looper)
    }

    fun stop() {
        val t = thread ?: return
        handler?.post { runCatching { closeInternal() } }
        t.quitSafely()
        runCatching { t.join(1500) }
        thread = null; handler = null
    }

    private fun post(block: () -> Unit) {
        handler?.post {
            try { block() } catch (e: Exception) {
                Log.e(TAG, "camera op failed", e); msg("Camera error: ${e.message}")
            }
        }
    }

    /** For code running directly in Camera2 callbacks (not via post). */
    private fun guarded(block: () -> Unit) {
        try { block() } catch (e: Exception) {
            Log.e(TAG, "camera callback failed", e); msg("Camera error: ${e.message}")
        }
    }

    private fun ui(block: () -> Unit) { main.post(block) }
    private fun msg(m: String) = ui { listener.onMessage(m) }

    // ------------------------------------------------------------------ open / session

    @SuppressLint("MissingPermission")
    fun open() = post {
        closeInternal()
        forceNoMaxRes = false; forceNoRaw = false
        val id = chooseCameraId() ?: run { msg("No camera found"); return@post }
        val inf = CameraCaps.load(manager, id)
        info = inf
        if (zoom !in inf.zoomRange) zoom = 1f.coerceIn(inf.zoomRange.lower, inf.zoomRange.upper)
        curve = if (inf.supportsCurve) LookCurves.build(settings.look, inf.maxCurvePoints) else null
        photoTarget = CameraCaps.choosePhotoTarget(inf, settings.want50mp, false)
        videoConfig = CameraCaps.chooseVideo(inf, settings)
        manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                guarded { announce(); createSession() }
            }
            override fun onDisconnected(d: CameraDevice) { d.close(); if (device == d) device = null }
            override fun onError(d: CameraDevice, error: Int) {
                d.close(); if (device == d) device = null
                msg("Camera unavailable (error $error). Close other camera apps and retry.")
            }
        })
    }

    private fun chooseCameraId(): String? {
        val ids = manager.cameraIdList
        val override = settings.cameraOverride
        if (facing == CameraCharacteristics.LENS_FACING_BACK && override.isNotBlank() && override in ids) return override
        return ids.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: ids.firstOrNull()
    }

    private fun announce() {
        val inf = info ?: return
        val spec: String
        val note: String?
        if (mode == Mode.VIDEO) {
            val vc = videoConfig!!
            spec = vc.label; note = vc.note
        } else {
            val t = photoTarget!!
            if (mode == Mode.PORTRAIT) {
                spec = "PORTRAIT " + t.defaultSize.mpLabel(); note = null
            } else {
                spec = t.size.mpLabel() + if (settings.raw && inf.supportsRaw && !forceNoRaw) " +RAW" else ""
                note = t.note
            }
        }
        ui { listener.onCameraOpened(inf, spec, note) }
    }

    private fun closeInternal() {
        if (isRecording) stopRecordingInternal()
        st = St.IDLE
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        releaseOutputs()
        runCatching { previewSurface?.release() }; previewSurface = null
    }

    private fun releaseOutputs() {
        runCatching { jpegReader?.close() }; jpegReader = null
        runCatching { rawReader?.close() }; rawReader = null
        rawImage?.close(); rawImage = null; rawResult = null
        runCatching { recorderSurface?.release() }; recorderSurface = null
    }

    private fun createSession() {
        val d = device ?: return
        val inf = info ?: return
        val stex = surfaceTexture ?: return
        runCatching { session?.close() }; session = null
        releaseOutputs()

        val pSize = if (mode == Mode.VIDEO) CameraCaps.choosePreviewSize(inf, 16, 9)
        else CameraCaps.choosePreviewSize(inf, 4, 3)
        stex.setDefaultBufferSize(pSize.width, pSize.height)
        previewSurface?.release()
        val ps = Surface(stex).also { previewSurface = it }
        ui { listener.onPreviewSize(pSize) }

        val outputs = mutableListOf(OutputConfiguration(ps))
        if (mode == Mode.VIDEO) {
            val s = MediaCodec.createPersistentInputSurface()
            // If the encoder rejects the chosen mode (e.g. 8K), step down a tier and try again.
            var prepared = false
            for (tier in listOf(settings.videoRes, "4k", "1080p")) {
                val vc = if (tier == settings.videoRes) videoConfig!!
                else CameraCaps.chooseVideo(inf, settings.copy(videoRes = tier))
                try {
                    prepareDummyRecorder(s, vc); videoConfig = vc; prepared = true; break
                } catch (e: Exception) {
                    Log.w(TAG, "encoder refused ${vc.label}", e)
                }
            }
            if (!prepared) { s.release(); msg("Video encoder unavailable"); return }
            announce()
            recorderSurface = s
            outputs += OutputConfiguration(s)
        } else {
            val t = photoTarget!!
            maxResActive = t.maxRes && !forceNoMaxRes && abs(zoom - 1f) < 0.02f && mode != Mode.PORTRAIT
            val jSize = if (maxResActive) t.size else t.defaultSize
            val jr = ImageReader.newInstance(jSize.width, jSize.height, ImageFormat.JPEG, 2)
            jr.setOnImageAvailableListener({ onJpeg(it) }, handler)
            jpegReader = jr
            outputs += OutputConfiguration(jr.surface).apply {
                if (maxResActive) addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            if (settings.raw && !forceNoRaw && mode != Mode.PORTRAIT) {
                val rSize = if (maxResActive) inf.maxResRawSize ?: inf.rawSize else inf.rawSize
                if (rSize != null) {
                    val rr = ImageReader.newInstance(rSize.width, rSize.height, ImageFormat.RAW_SENSOR, 2)
                    rr.setOnImageAvailableListener({ onRaw(it) }, handler)
                    rawReader = rr
                    outputs += OutputConfiguration(rr.surface).apply {
                        if (maxResActive && inf.maxResRawSize != null) {
                            addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                        }
                    }
                }
            }
        }

        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device != d) { s.close(); return }
                    session = s
                    guarded { startPreview() }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) = guarded {
                    // Fall back step by step: drop RAW, then drop the 50MP remosaic mode.
                    when {
                        rawReader != null && !forceNoRaw -> {
                            forceNoRaw = true; msg("RAW can't run alongside this mode - RAW turned off")
                            announce(); createSession()
                        }
                        maxResActive && !forceNoMaxRes -> {
                            forceNoMaxRes = true
                            photoTarget = CameraCaps.choosePhotoTarget(inf, settings.want50mp, true)
                            msg("Full 50MP mode refused by the camera driver - using ${photoTarget!!.size.mpLabel()}")
                            announce(); createSession()
                        }
                        else -> msg("Couldn't start the camera with these settings")
                    }
                }
            })
        d.createCaptureSession(cfg)
    }

    private fun startPreview() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        val b = d.createCaptureRequest(if (mode == Mode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(ps)
        if (mode == Mode.VIDEO && isRecording) recorderSurface?.let { b.addTarget(it) }
        applyCommon(b, still = false)
        s.setRepeatingRequest(b.build(), previewCallback, handler)
    }

    // ------------------------------------------------------------------ request settings

    private fun pick(modes: IntArray, vararg prefs: Int): Int? = prefs.firstOrNull { it in modes }

    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean) {
        val inf = info ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)

        // ---- exposure
        val manualExp = (manualIso != null || manualExposureNs != null) && inf.supportsManualSensor
        if (manualExp) {
            val iso = manualIso ?: lastResult?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
            val exp = manualExposureNs ?: lastResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
            val frame = if (mode == Mode.VIDEO) 1_000_000_000L / (videoConfig?.fps ?: 30) else 33_333_333L
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(exp, frame))
        } else {
            val ae = if (inf.hasFlash && mode != Mode.VIDEO) when (flash) {
                FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            } else CameraMetadata.CONTROL_AE_MODE_ON
            b.set(CaptureRequest.CONTROL_AE_MODE, ae)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (evIndex + evBiasSteps(inf)).coerceIn(inf.evRange.lower, inf.evRange.upper))
        }
        if (inf.hasFlash && flash == FlashMode.TORCH) {
            if (!manualExp) b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        } else {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
        }
        if (mode == Mode.VIDEO) videoConfig?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it.fpsRange) }

        // ---- focus
        val mf = manualFocus
        when {
            mf != null && inf.minFocusDistance > 0f -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf)
            }
            afRegions != null && inf.hasAutofocus && !(still && maxResActive) -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                if (inf.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions)
                if (inf.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, afRegions)
            }
            inf.hasAutofocus -> {
                val cont = if (mode == Mode.VIDEO) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                b.set(CaptureRequest.CONTROL_AF_MODE, pick(inf.afModes, cont, CameraMetadata.CONTROL_AF_MODE_AUTO) ?: cont)
            }
        }

        // ---- white balance
        if (awbMode in inf.awbModes) b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)

        // ---- processing: this is where we take over from the manufacturer's defaults
        // Video doesn't get the phone's heavy still-photo processing, so ask the ISP for its best
        // real-time noise reduction and sharpening (high quality at up to 30 fps, fast above that).
        val videoHq = mode == Mode.VIDEO && (videoConfig?.fps ?: 30) <= 30
        val nr = if (mode == Mode.VIDEO) {
            if (videoHq) pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            else pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        } else when (settings.noiseReduction) {
            "off" -> pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            "fast" -> pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            "hq" -> pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
            else -> pick(inf.nrModes, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }
        nr?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        val edge = if (mode == Mode.VIDEO) {
            if (videoHq) pick(inf.edgeModes, CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)
            else pick(inf.edgeModes, CameraMetadata.EDGE_MODE_FAST)
        } else when (settings.sharpening) {
            "off" -> pick(inf.edgeModes, CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST)
            "hq" -> pick(inf.edgeModes, CameraMetadata.EDGE_MODE_HIGH_QUALITY, CameraMetadata.EDGE_MODE_FAST)
            else -> pick(inf.edgeModes, CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        }
        edge?.let { b.set(CaptureRequest.EDGE_MODE, it) }
        val c = curve
        if (c != null) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, c)
        } else if (CameraMetadata.TONEMAP_MODE_PRESET_CURVE in inf.tonemapModes) {
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
            b.set(CaptureRequest.TONEMAP_PRESET_CURVE,
                if (settings.look == Look.NATURAL) CameraMetadata.TONEMAP_PRESET_CURVE_SRGB
                else CameraMetadata.TONEMAP_PRESET_CURVE_REC709)
        }

        // ---- stabilisation
        val wantOis = settings.stabilization != "off"
        if (inf.oisModes.isNotEmpty()) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (wantOis && CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in inf.oisModes)
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
        val wantEis = mode == Mode.VIDEO && settings.stabilization == "ois_eis" &&
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in inf.eisModes
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (wantEis) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
    }

    /** The look's highlight-headroom bias, converted to the camera's EV steps. */
    private fun evBiasSteps(inf: CameraInfo): Int {
        if (inf.evStep <= 0f) return 0
        return Math.round(LookCurves.evBiasStops(settings.look) / inf.evStep).toInt()
    }

    // ------------------------------------------------------------------ preview results / 3A

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
            guarded { processState(result) }
            val now = SystemClock.uptimeMillis()
            if (now - lastReadout > 250) {
                lastReadout = now
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val fd = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                ui { listener.onLiveReadout(iso, exp, fd) }
            }
        }
    }

    private fun processState(r: CaptureResult) {
        val timedOut = SystemClock.uptimeMillis() > stDeadline
        when (st) {
            St.IDLE -> Unit
            St.WAIT_AF -> {
                val af = r.get(CaptureResult.CONTROL_AF_STATE)
                if (af == null || timedOut ||
                    af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                    if (needPrecapture) runPrecapture() else { st = St.IDLE; captureStill() }
                }
            }
            St.WAIT_PRECAPTURE -> {
                val ae = r.get(CaptureResult.CONTROL_AE_STATE)
                if (ae == null || timedOut || ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    ae == CaptureResult.CONTROL_AE_STATE_CONVERGED) {
                    st = St.WAIT_NON_PRECAPTURE; stDeadline = SystemClock.uptimeMillis() + 1500
                }
            }
            St.WAIT_NON_PRECAPTURE -> {
                val ae = r.get(CaptureResult.CONTROL_AE_STATE)
                if (ae == null || timedOut || ae != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                    st = St.IDLE; captureStill()
                }
            }
        }
    }

    private fun oneShot(configure: (CaptureRequest.Builder) -> Unit) {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        val b = d.createCaptureRequest(if (mode == Mode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(ps)
        if (mode == Mode.VIDEO && isRecording) recorderSurface?.let { b.addTarget(it) }
        applyCommon(b, still = false)
        configure(b)
        s.capture(b.build(), previewCallback, handler)
    }

    private fun runPrecapture() {
        oneShot { it.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START) }
        st = St.WAIT_PRECAPTURE
        stDeadline = SystemClock.uptimeMillis() + 1500
    }

    // ------------------------------------------------------------------ photo

    fun takePicture() = post {
        if (session == null || st != St.IDLE || mode == Mode.VIDEO || jpegReader == null) return@post
        val inf = info ?: return@post
        val manualExp = (manualIso != null || manualExposureNs != null) && inf.supportsManualSensor
        needPrecapture = !manualExp && inf.hasFlash && (flash == FlashMode.AUTO || flash == FlashMode.ON)
        val needAf = manualFocus == null && inf.hasAutofocus
        when {
            needAf -> {
                oneShot { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START) }
                st = St.WAIT_AF; stDeadline = SystemClock.uptimeMillis() + 1200
            }
            needPrecapture -> runPrecapture()
            else -> captureStill()
        }
    }

    private fun jpegOrientation(): Int {
        val inf = info ?: return 0
        var d = ((deviceOrientation + 45) / 90 * 90) % 360
        if (inf.facing == CameraCharacteristics.LENS_FACING_FRONT) d = -d
        return (inf.sensorOrientation + d + 360) % 360
    }

    private fun exifOrientation(): Int = when (jpegOrientation()) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun captureStill() {
        val d = device ?: return
        val s = session ?: return
        val jr = jpegReader ?: return
        val inf = info ?: return
        ui { listener.onShutter() }
        stillName = MediaSaver.baseName("IMG")

        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(jr.surface)
        rawReader?.let { b.addTarget(it.surface) }
        applyCommon(b, still = true)
        b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
        b.set(CaptureRequest.JPEG_QUALITY, settings.jpegQuality.coerceIn(1, 100).toByte())

        if (maxResActive) {
            // 50MP quad-Bayer remosaic capture. 3A may not run in this sensor mode, so we freeze the
            // exposure / focus / white balance the preview just converged on.
            b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            val flashWanted = inf.hasFlash && (flash == FlashMode.ON || flash == FlashMode.AUTO)
            lastResult?.let { r -> if (!flashWanted) freeze3A(b, r, inf) }
        }

        s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                if (rawReader != null) { rawResult = result; tryWriteRaw() }
                guarded { unlockFocus() }
            }
            override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                msg("Capture failed (reason ${f.reason})")
                rawImage?.close(); rawImage = null; rawResult = null
                guarded { unlockFocus() }
            }
        }, handler)
    }

    private fun freeze3A(b: CaptureRequest.Builder, r: TotalCaptureResult, inf: CameraInfo) {
        if (inf.supportsManualSensor) {
            val e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY)
            if (e != null && iso != null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, r.get(CaptureResult.SENSOR_FRAME_DURATION) ?: e)
            }
            val fd = r.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (fd != null && inf.minFocusDistance > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fd)
            }
        } else {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true)
        }
        if (inf.supportsManualPost) {
            val g = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val t = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            if (g != null && t != null) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, g)
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, t)
            }
        } else {
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
    }

    private fun unlockFocus() {
        if (afRegions == null && manualFocus == null && info?.hasAutofocus == true) {
            oneShot { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL) }
        }
        startPreview()
    }

    private fun onJpeg(reader: ImageReader) {
        val img = reader.acquireNextImage() ?: return
        val bytes = try {
            val buf = img.planes[0].buffer
            ByteArray(buf.remaining()).also { buf.get(it) }
        } finally { img.close() }
        val name = stillName.ifEmpty { MediaSaver.baseName("IMG") }
        val portrait = mode == Mode.PORTRAIT
        val style = bokehStyle
        val strength = bokehStrength
        val quality = settings.jpegQuality.coerceIn(1, 100)
        io.execute {
            var out = bytes
            if (portrait) {
                ui { listener.onMessage("Processing portrait…") }
                val res = runCatching { PortraitProcessor.process(bytes, style, strength, quality) }
                    .onFailure { Log.e(TAG, "portrait failed", it) }
                    .getOrNull()
                when {
                    res == null -> ui { listener.onMessage("Portrait effect failed - saved a normal photo") }
                    !res.personFound -> ui { listener.onMessage("No person found - saved a normal photo") }
                    else -> out = res.jpeg
                }
            }
            val uri = MediaSaver.saveJpeg(context, if (portrait) name.replace("IMG", "PORTRAIT") else name, out)
            ui { if (uri != null) listener.onPhotoSaved(uri) else listener.onMessage("Couldn't save photo") }
        }
    }

    private fun onRaw(reader: ImageReader) {
        val img = reader.acquireNextImage() ?: return
        rawImage?.close()
        rawImage = img
        tryWriteRaw()
    }

    private fun tryWriteRaw() {
        val img = rawImage ?: return
        val res = rawResult ?: return
        val inf = info ?: return
        rawImage = null; rawResult = null
        val name = stillName.ifEmpty { MediaSaver.baseName("IMG") }
        val orient = exifOrientation()
        io.execute {
            try {
                if (MediaSaver.saveDng(context, name, inf.chars, res, img, orient) == null) {
                    ui { listener.onMessage("Couldn't save RAW") }
                }
            } finally { img.close() }
        }
    }

    // ------------------------------------------------------------------ video

    private fun configureRecorder(r: MediaRecorder, vc: VideoConfig, out: Any, audio: Boolean, surface: Surface) {
        if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        when (out) {
            is String -> r.setOutputFile(out)
            is FileDescriptor -> r.setOutputFile(out)
        }
        r.setVideoEncodingBitRate(vc.bitrate)
        r.setVideoFrameRate(vc.fps)
        r.setVideoSize(vc.size.width, vc.size.height)
        r.setVideoEncoder(if (vc.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        if (audio) {
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48_000)
            r.setAudioEncodingBitRate(320_000)
            r.setAudioChannels(2)
        }
        r.setInputSurface(surface)
        r.setOrientationHint(jpegOrientation())
    }

    /** A persistent surface needs one prepare() so the camera knows its buffer size. */
    private fun prepareDummyRecorder(surface: Surface, vc: VideoConfig) {
        val r = MediaRecorder(context)
        try {
            configureRecorder(r, vc, File(context.cacheDir, "warmup.mp4").absolutePath, audio = false, surface = surface)
            r.prepare()
        } finally { r.release() }
    }

    fun toggleRecording() = post { if (isRecording) stopRecordingInternal() else startRecordingInternal() }

    private fun startRecordingInternal() {
        if (mode != Mode.VIDEO || session == null) return
        val vc = videoConfig ?: return
        val surface = recorderSurface ?: return
        val pending = MediaSaver.createVideo(context) ?: run { msg("Can't create video file"); return }
        val audio = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val r = MediaRecorder(context)
        try {
            configureRecorder(r, vc, pending.pfd.fileDescriptor, audio, surface)
            r.prepare()
            isRecording = true
            startPreview()
            r.start()
        } catch (e: Exception) {
            Log.e(TAG, "record start failed", e)
            isRecording = false
            r.release()
            MediaSaver.finishVideo(context, pending, ok = false)
            startPreview()
            msg("Couldn't start recording: ${e.message}")
            return
        }
        recorder = r
        pendingVideo = pending
        if (!audio) msg("Recording without sound (microphone permission not granted)")
        ui { listener.onRecordingChanged(true) }
    }

    private fun stopRecordingInternal() {
        val r = recorder ?: return
        isRecording = false
        runCatching { startPreview() }
        val ok = try { r.stop(); true } catch (e: RuntimeException) { false }
        r.release()
        recorder = null
        val p = pendingVideo
        pendingVideo = null
        ui { listener.onRecordingChanged(false) }
        if (p != null) io.execute {
            val uri = MediaSaver.finishVideo(context, p, ok)
            ui { if (uri != null) listener.onVideoSaved(uri) else listener.onMessage("Clip too short - discarded") }
        }
    }

    // ------------------------------------------------------------------ controls

    fun setMode(m: Mode) = post {
        if (isRecording || m == mode) return@post
        val sessionChange = (m == Mode.VIDEO) != (mode == Mode.VIDEO) ||
            (m == Mode.PORTRAIT) != (mode == Mode.PORTRAIT)
        mode = m
        if (m == Mode.PHOTO || m == Mode.PORTRAIT) clearManual()
        if (m == Mode.VIDEO && flash != FlashMode.TORCH) flash = FlashMode.OFF
        announce()
        if (sessionChange) createSession() else startPreview()
    }

    fun switchFacing() = post {
        if (isRecording) return@post
        facing = if (facing == CameraCharacteristics.LENS_FACING_BACK) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        zoom = 1f; afRegions = null; manualFocus = null
        open()
    }

    /** @param final true when the gesture ends / a lens button is pressed (allows a session rebuild). */
    fun setZoom(z: Float, final: Boolean) = post {
        val inf = info ?: return@post
        zoom = z.coerceIn(inf.zoomRange.lower, inf.zoomRange.upper)
        if (abs(zoom - 1f) < 0.02f) zoom = 1f
        val t = photoTarget
        val wantMax = mode != Mode.VIDEO && mode != Mode.PORTRAIT && t != null && t.maxRes && !forceNoMaxRes && zoom == 1f
        if (mode != Mode.VIDEO && wantMax != maxResActive && final) {
            createSession()
            val s = if (wantMax) t!!.size else t!!.defaultSize
            ui { listener.onMessage(if (wantMax) "Full ${s.mpLabel()}" else "${s.mpLabel()} (zoomed - full 50MP only at 1x)") }
        } else startPreview()
    }

    fun setLook(l: Look) = post {
        settings = settings.copy(look = l)
        info?.let { curve = if (it.supportsCurve) LookCurves.build(l, it.maxCurvePoints) else null }
        startPreview()
    }

    fun setRaw(on: Boolean) = post {
        settings = settings.copy(raw = on); forceNoRaw = false
        announce()
        if (mode != Mode.VIDEO) createSession()
    }

    fun setFlashMode(f: FlashMode) = post { flash = f; startPreview() }

    fun refresh() = post { startPreview() }

    fun focusAt(nx: Float, ny: Float) = post {
        val inf = info ?: return@post
        if (!inf.hasAutofocus && inf.maxAeRegions <= 0) return@post
        var x = nx; var y = ny
        if (inf.facing == CameraCharacteristics.LENS_FACING_FRONT) x = 1f - x
        val (sx, sy) = when (inf.sensorOrientation) {
            90 -> y to 1f - x
            180 -> 1f - x to 1f - y
            270 -> 1f - y to x
            else -> x to y
        }
        val w = inf.activeArray.width(); val h = inf.activeArray.height()
        val half = (min(w, h) * 0.06f).toInt()
        val cx = (sx * w).toInt().coerceIn(half, w - half)
        val cy = (sy * h).toInt().coerceIn(half, h - half)
        afRegions = arrayOf(MeteringRectangle(cx - half, cy - half, half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        manualFocus = null
        startPreview()
        if (inf.hasAutofocus) oneShot { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START) }
        handler?.removeCallbacks(resetFocusRunnable)
        if (mode != Mode.VIDEO) handler?.postDelayed(resetFocusRunnable, 6000)
    }

    private val resetFocusRunnable = Runnable {
        if (afRegions != null && st == St.IDLE) guarded {
            afRegions = null
            oneShot { it.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL) }
            startPreview()
        }
    }

    private fun clearManual() {
        manualIso = null; manualExposureNs = null; manualFocus = null
        evIndex = 0; awbMode = CaptureRequest.CONTROL_AWB_MODE_AUTO
    }

    fun resetManual() = post { clearManual(); afRegions = null; startPreview() }
}
