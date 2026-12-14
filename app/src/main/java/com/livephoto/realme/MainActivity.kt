package com.livephoto.realme

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.*
import android.os.*
import android.provider.MediaStore
import android.view.Surface
import android.view.SurfaceHolder
import android.view.TextureView
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.atan
import kotlin.math.roundToInt

data class Frame(val data: ByteArray, val pts: Long, val flags: Int)

class MainActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private lateinit var textureView: TextureView
    private lateinit var txtInfo: TextView
    private var camManager: CameraManager? = null
    private var backCams = mutableListOf<Pair<String, Float>>()
    private var camIndex = 0
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var jpegBytes: ByteArray? = null
    private var trackFormat: MediaFormat? = null
    private val frames = ArrayDeque<Frame>()
    private var capturing = false
    private var hasFlash = false
    private val ht = HandlerThread("cam").apply { start() }
    private val handler = Handler(ht.looper)

    private val albumDir: File get() = File(getExternalFilesDir(null), "LivePhoto")

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        setContentView(R.layout.activity_main)
        textureView = findViewById(R.id.textureView)
        txtInfo = findViewById(R.id.txtInfo)
        textureView.surfaceTextureListener = this
        camManager = getSystemService(CAMERA_SERVICE) as CameraManager
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO), 1)
        } else enumCameras()
        findViewById<Button>(R.id.btnShot).setOnClickListener { takeLivePhoto() }
        findViewById<Button>(R.id.btnCam).setOnClickListener { switchCamera() }
        findViewById<Button>(R.id.btnAlbum).setOnClickListener { startActivity(Intent(this, ViewerActivity::class.java)) }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (r.isNotEmpty() && r[0] == PackageManager.PERMISSION_GRANTED) enumCameras()
    }

    private fun computeFov(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.get(0) ?: return 0f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        return Math.toDegrees(2.0 * atan(sensor.width / (2.0 * focal))).toFloat()
    }

    private fun enumCameras() {
        try {
            for (id in camManager!!.cameraIdList) {
                val c = camManager!!.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK)
                    backCams.add(id to computeFov(c))
            }
            backCams.sortByDescending { it.second }
            if (backCams.isEmpty()) { toast("Tidak ada kamera belakang"); return }
            camIndex = backCams.indexOfFirst { it.second >= 100f }.takeIf { it >= 0 } ?: 0
            updateLabel()
            if (textureView.isAvailable) startCamera()
        } catch (e: Exception) { toast("Gagal enumerasi kamera: ${e.message}") }
    }

    private fun updateLabel() {
        val (id, fov) = backCams[camIndex]
        val ultra = fov >= 100f
        findViewById<Button>(R.id.btnCam).text = if (ultra) "0.6x" else String.format("%.1fx", 70f / fov)
        txtInfo.text = "ID $id | FOV ${fov.roundToInt()}° ${if (ultra) "ULTRAWIDE" else "WIDE"} | Live Photo 3s siap"
    }

    private fun switchCamera() {
        camIndex = (camIndex + 1) % backCams.size
        updateLabel()
        stopCamera(); if (textureView.isAvailable) startCamera()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { if (backCams.isNotEmpty()) startCamera() }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { stopCamera(); return true }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    private fun startCamera() {
        try {
            createEncoder()
            val (id, _) = backCams[camIndex]
            val ch = camManager!!.getCameraCharacteristics(id)
            hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val previewSize = sizes.getOutputSizes(SurfaceHolder::class.java).firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes.getOutputSizes(SurfaceHolder::class.java)[0]
            val jpegSize = sizes.getOutputSizes(ImageFormat.JPEG).maxByOrNull { it.width * it.height }!!
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
            jpegReader!!.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                val buf = img.planes[0].buffer
                jpegBytes = ByteArray(buf.remaining()).also { buf.get(it) }
                img.close()
            }, handler)
            textureView.setDefaultBufferSize(previewSize.width, previewSize.height)
            camManager!!.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    val previewSurface = Surface(textureView.surfaceTexture)
                    d.createCaptureSession(listOf(previewSurface, encoderSurface!!, jpegReader!!.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            req.addTarget(previewSurface); req.addTarget(encoderSurface!!)
                            req.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            s.setRepeatingRequest(req.build(), null, handler)
                            drainEncoder()
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) { toast("Sesi gagal") }
                    }, handler)
                }
                override fun onDisconnected(d: CameraDevice) { d.close() }
                override fun onError(d: CameraDevice, e: Int) { d.close(); toast("Kamera error $e") }
            }, handler)
        } catch (e: SecurityException) { toast("Izin kamera ditolak") }
          catch (e: Exception) { toast("startCamera: ${e.message}") }
    }

    private fun createEncoder() {
        if (encoder != null) return
        encoder = MediaCodec.createEncoderByType("video/avc").apply {
            val f = MediaFormat.createVideoFormat("video/avc", 1280, 720)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, 10_000_000)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = createInputSurface()
            start()
        }
    }

    private fun drainEncoder() {
        handler.post(object : Runnable {
            override fun run() {
                val enc = encoder ?: return
                val info = MediaCodec.BufferInfo()
                val idx = enc.dequeueOutputBuffer(info, 5_000)
                if (idx >= 0) {
                    val buf = enc.getOutputBuffer(idx)!!
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val out = ByteArray(info.size); buf.position(info.offset); buf.get(out)
                        synchronized(frames) {
                            if (!capturing) while (frames.size >= 45) frames.pollFirst()
                            if (frames.size < 91) frames.addLast(Frame(out, info.presentationTimeUs, info.flags))
                        }
                    }
                    enc.releaseOutputBuffer(idx, false)
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackFormat = enc.outputFormat
                }
                handler.post(this)
            }
        })
    }

    private fun setTorch(on: Boolean) {
        if (!hasFlash || session == null) return
        try {
            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            req.addTarget(Surface(textureView.surfaceTexture)); req.addTarget(encoderSurface!!)
            req.set(CaptureRequest.FLASH_MODE, if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            session!!.setRepeatingRequest(req.build(), null, handler)
        } catch (_: Exception) {}
    }

    private fun takeLivePhoto() {
        if (capturing || device == null || session == null) return
        jpegBytes = null
        capturing = true
        setTorch(true)
        try {
            val req = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            req.addTarget(jpegReader!!.surface)
            session!!.capture(req.build(), null, handler)
        } catch (e: Exception) { toast("capture: ${e.message}") }
        handler.postDelayed({
            setTorch(false)
            finishLivePhoto()
        }, 1500)
    }

    private fun finishLivePhoto() {
        val framesCopy: List<Frame>; val fmt: MediaFormat; val jpeg: ByteArray?
        synchronized(frames) { framesCopy = ArrayList(frames); frames.clear() }
        fmt = trackFormat ?: run { capturing = false; toast("Format encoder belum siap"); return }
        jpeg = jpegBytes
        capturing = false
        if (jpeg == null) { toast("Foto utama gagal"); return }
        if (framesCopy.size < 10) { toast("Frame motion terlalu sedikit"); return }
        try {
            albumDir.mkdirs()
            val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = File(albumDir, "$name.lplive"); dir.mkdirs()
            File(dir, "photo.jpg").writeBytes(jpeg)
            muxFrames(File(dir, "motion.mp4"), framesCopy, fmt)
            File(dir, "meta.json").writeText(JSONObject()
                .put("type", "livephoto-android").put("version", 1)
                .put("durationMs", 3000).put("fps", 30)
                .put("flashCaptured", hasFlash).toString(2))
            copyJpegToGallery(jpeg, name)
            runOnUiThread { toast("Live Photo 3s tersimpan ✔") }
        } catch (e: Exception) { toast("Simpan gagal: ${e.message}") }
    }

    private fun muxFrames(mp4: File, list: List<Frame>, fmt: MediaFormat) {
        val muxer = MediaMuxer(mp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val track = muxer.addTrack(fmt)
        muxer.start()
        val base = list.first().pts
        val info = MediaCodec.BufferInfo()
        for (f in list) {
            info.set(0, f.data.size, f.pts - base, f.flags)
            muxer.writeSampleData(track, ByteBuffer.wrap(f.data), info)
        }
        muxer.stop(); muxer.release()
    }

    private fun copyJpegToGallery(jpeg: ByteArray, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "LIVE_$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/RealmeLivePhoto")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { it.write(jpeg) }
    }

    private fun stopCamera() {
        try { session?.close(); session = null } catch (_: Exception) {}
        try { device?.close(); device = null } catch (_: Exception) {}
    }

    override fun onDestroy() {
        super.onDestroy(); stopCamera()
        try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
        ht.quitSafely()
    }

    private fun toast(msg: String) { runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } }
}
