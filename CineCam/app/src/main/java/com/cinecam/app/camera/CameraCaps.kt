package com.cinecam.app.camera

import android.content.SharedPreferences
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs

/** User settings, read from SharedPreferences every time the camera opens. */
data class CamSettings(
    val want50mp: Boolean = true,
    val raw: Boolean = false,
    val jpegQuality: Int = 97,
    val look: Look = Look.CINEMATIC,
    val sharpening: String = "fast",
    val noiseReduction: String = "minimal",
    val videoRes: String = "8k",
    val videoFps: Int = 30,
    val videoBitrateMbps: Int = 0,
    val videoCodec: String = "hevc",
    val stabilization: String = "ois",
    val cameraOverride: String = "",
) {
    companion object {
        fun load(p: SharedPreferences) = CamSettings(
            want50mp = p.getString("photo_res", "50") == "50",
            raw = p.getBoolean("raw", false),
            jpegQuality = p.getString("jpeg_quality", "97")?.toIntOrNull() ?: 97,
            look = Look.from(p.getString("look", "cinematic")),
            sharpening = p.getString("sharpening", "fast") ?: "fast",
            noiseReduction = p.getString("noise_reduction", "minimal") ?: "minimal",
            videoRes = p.getString("video_res", "8k") ?: "8k",
            videoFps = p.getString("video_fps", "30")?.toIntOrNull() ?: 30,
            videoBitrateMbps = p.getString("video_bitrate", "0")?.toIntOrNull() ?: 0,
            videoCodec = p.getString("video_codec", "hevc") ?: "hevc",
            stabilization = p.getString("stabilization", "ois") ?: "ois",
            cameraOverride = p.getString("camera_override", "") ?: "",
        )
    }
}

data class PhotoTarget(
    /** Size used when the full-resolution path is active. */
    val size: Size,
    /** Size used in the normal (binned) sensor mode, e.g. when zoomed. */
    val defaultSize: Size,
    /** True if 50MP needs Android's "maximum resolution" sensor pixel mode (quad-Bayer remosaic). */
    val maxRes: Boolean,
    val note: String?,
)

data class VideoConfig(
    val size: Size,
    val fps: Int,
    val mime: String,
    val bitrate: Int,
    val fpsRange: Range<Int>,
    val label: String,
    val note: String?,
)

class CameraInfo(val id: String, val chars: CameraCharacteristics) {
    private val caps: IntArray = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
    private val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    private val maxMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)

    val facing: Int = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
    val sensorOrientation: Int = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

    val defaultJpegSizes: List<Size> = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
    val ultraHighRes: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in caps
    val maxResJpegSize: Size? = maxMap?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.area }
    val supportsRaw: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
    val rawSize: Size? = if (supportsRaw) map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.area } else null
    val maxResRawSize: Size? = if (supportsRaw) maxMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.area } else null
    val previewSizes: List<Size> = map.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
    val videoSizes: List<Size> = map.getOutputSizes(MediaRecorder::class.java)?.toList() ?: emptyList()

    val zoomRange: Range<Float> = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: Range(1f, 1f)
    val supportsManualSensor: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
    val supportsManualPost: Boolean = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps
    val isoRange: Range<Int>? = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val exposureRange: Range<Long>? = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val minFocusDistance: Float = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val evRange: Range<Int> = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    val hasFlash: Boolean = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val afModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
    val awbModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
    val nrModes: IntArray = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
    val edgeModes: IntArray = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
    val tonemapModes: IntArray = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
    val maxCurvePoints: Int = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
    val oisModes: IntArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
    val eisModes: IntArray = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
    val fpsRanges: Array<Range<Int>> = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
    val maxAfRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
    val maxAeRegions: Int = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
    val focalLengths: FloatArray = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: FloatArray(0)
    val physicalIds: Set<String> = runCatching { chars.physicalCameraIds }.getOrDefault(emptySet())

    val hasAutofocus: Boolean get() = minFocusDistance > 0f &&
        afModes.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
    val supportsCurve: Boolean get() =
        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in tonemapModes && maxCurvePoints >= 2

    fun minFrameDurationNs(size: Size): Long =
        runCatching { map.getOutputMinFrameDuration(MediaRecorder::class.java, size) }.getOrDefault(0L)
}

val Size.area: Long get() = width.toLong() * height
val Size.mp: Double get() = area / 1_000_000.0
fun Size.mpLabel(): String {
    val v = mp
    return if (v >= 20) String.format(Locale.US, "%.0fMP", v) else String.format(Locale.US, "%.1fMP", v)
}

object CameraCaps {

    fun load(manager: CameraManager, id: String) = CameraInfo(id, manager.getCameraCharacteristics(id))

    fun choosePreviewSize(info: CameraInfo, aw: Int, ah: Int): Size {
        val target = aw.toDouble() / ah
        val ok = info.previewSizes.filter { it.width <= 1920 && it.height <= 1440 }
        return ok.filter { abs(it.width.toDouble() / it.height - target) < 0.02 }.maxByOrNull { it.area }
            ?: ok.maxByOrNull { it.area }
            ?: Size(1280, 720)
    }

    fun choosePhotoTarget(info: CameraInfo, want50: Boolean, forceNoMaxRes: Boolean): PhotoTarget {
        val sizes = info.defaultJpegSizes
        val largest = sizes.maxByOrNull { it.area } ?: Size(4000, 3000)
        val binned = sizes.filter { it.mp <= 14.0 && abs(it.width.toDouble() / it.height - 4.0 / 3) < 0.02 }
            .maxByOrNull { it.area } ?: largest
        if (!want50) return PhotoTarget(binned, binned, false, null)
        if (largest.mp >= 40) return PhotoTarget(largest, largest, false, null)
        val mr = info.maxResJpegSize
        if (mr != null && info.ultraHighRes && !forceNoMaxRes && mr.area > largest.area) {
            return PhotoTarget(mr, largest, true, null)
        }
        return PhotoTarget(
            largest, largest, false,
            "This lens only gives apps ${largest.mpLabel()} - 50MP isn't available here",
        )
    }

    private val VIDEO_TIERS = listOf(
        "8k" to Size(7680, 4320),
        "4k" to Size(3840, 2160),
        "1080p" to Size(1920, 1080),
    )

    fun encoderSupports(mime: String, w: Int, h: Int, fps: Int): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                runCatching {
                    ci.getCapabilitiesForType(mime).videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) == true
                }.getOrDefault(false)
        }

    fun videoSupported(info: CameraInfo, size: Size, fps: Int, mime: String): Boolean {
        if (info.videoSizes.none { it == size }) return false
        val minDur = info.minFrameDurationNs(size)
        if (minDur > 0 && minDur > 1_000_000_000L / fps + 200_000L) return false
        return encoderSupports(mime, size.width, size.height, fps)
    }

    private fun tierLabel(size: Size) = when {
        size.width >= 7680 -> "8K"
        size.width >= 3840 -> "4K"
        else -> "${size.height}p"
    }

    fun chooseVideo(info: CameraInfo, s: CamSettings): VideoConfig {
        val wantMime = if (s.videoCodec == "h264") MediaFormat.MIMETYPE_VIDEO_AVC else MediaFormat.MIMETYPE_VIDEO_HEVC
        val start = VIDEO_TIERS.indexOfFirst { it.first == s.videoRes }.coerceAtLeast(0)
        val fpsOptions = if (s.videoFps == 30) listOf(30) else listOf(s.videoFps, 30)
        val mimes = listOf(wantMime, MediaFormat.MIMETYPE_VIDEO_AVC).distinct()

        var chosen: Triple<Size, Int, String>? = null
        loop@ for (fps in fpsOptions) for (i in start until VIDEO_TIERS.size) for (m in mimes) {
            if (videoSupported(info, VIDEO_TIERS[i].second, fps, m)) {
                chosen = Triple(VIDEO_TIERS[i].second, fps, m); break@loop
            }
        }
        val (size, fps, mime) = chosen ?: Triple(Size(1920, 1080), 30, MediaFormat.MIMETYPE_VIDEO_AVC)

        val autoMbps = when {
            size.width >= 7680 -> 160
            size.width >= 3840 -> if (fps > 30) 150 else 100
            else -> if (fps > 30) 60 else 40
        }
        val mbps = if (s.videoBitrateMbps > 0) s.videoBitrateMbps else autoMbps
        val range = info.fpsRanges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: info.fpsRanges.filter { it.upper == fps }.maxByOrNull { it.lower }
            ?: Range(fps, fps)

        val wanted = VIDEO_TIERS[start].second
        val label = "${tierLabel(size)} $fps"
        val note = if (size != wanted || fps != s.videoFps) {
            "${tierLabel(wanted)} ${s.videoFps}fps isn't offered to apps on this phone - using $label"
        } else null
        return VideoConfig(size, fps, mime, mbps * 1_000_000, range, label, note)
    }

    /** Human-readable dump of what the phone exposes to third-party apps. */
    fun report(manager: CameraManager): String = buildString {
        val ids = manager.cameraIdList
        appendLine("Camera IDs visible to apps: ${ids.joinToString()}")
        appendLine()
        for (id in ids) {
            val i = runCatching { load(manager, id) }.getOrNull() ?: continue
            val facing = when (i.facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                else -> "external"
            }
            appendLine("ID $id ($facing)")
            appendLine("  focal lengths: ${i.focalLengths.joinToString { String.format(Locale.US, "%.2fmm", it) }}")
            if (i.physicalIds.isNotEmpty()) appendLine("  logical camera of: ${i.physicalIds.joinToString()}")
            appendLine("  zoom ratio: ${i.zoomRange.lower}x - ${i.zoomRange.upper}x")
            val largest = i.defaultJpegSizes.maxByOrNull { it.area }
            appendLine("  max JPEG (normal mode): ${largest?.let { "${it.width}x${it.height} (${it.mpLabel()})" }}")
            appendLine("  ultra-high-res sensor mode: ${if (i.ultraHighRes) "yes" else "no"}" +
                (i.maxResJpegSize?.let { " -> ${it.width}x${it.height} (${it.mpLabel()})" } ?: ""))
            appendLine("  RAW/DNG: ${i.rawSize?.let { "${it.width}x${it.height}" } ?: "no"}")
            appendLine("  manual ISO/shutter: ${i.supportsManualSensor}, manual focus: ${i.minFocusDistance > 0}")
            appendLine("  custom tone curve: ${i.supportsCurve} (${i.maxCurvePoints} points)")
            for ((name, sz) in VIDEO_TIERS) {
                val fpsOk = listOf(24, 30, 60).filter { f ->
                    videoSupported(i, sz, f, MediaFormat.MIMETYPE_VIDEO_HEVC) ||
                        videoSupported(i, sz, f, MediaFormat.MIMETYPE_VIDEO_AVC)
                }
                appendLine("  video $name: ${if (fpsOk.isEmpty()) "not offered" else fpsOk.joinToString("/") + " fps"}")
            }
            appendLine()
        }
        appendLine("HEVC encoder 8K30 on this chip: ${encoderSupports(MediaFormat.MIMETYPE_VIDEO_HEVC, 7680, 4320, 30)}")
    }
}
