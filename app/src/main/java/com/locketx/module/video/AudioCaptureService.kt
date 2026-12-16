package com.locketx.module.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.locketx.module.ModuleEntry
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Persistent microphone bridge for the Locket hook.
 *
 * Locket itself does not request RECORD_AUDIO (its camera pipeline was built silent), so
 * this module app holds the permission and captures audio in its own process. The hook in
 * the Locket process talks to this service over a loopback socket because Locket cannot
 * see the module package's exported components under modern package visibility.
 *
 * Protocol (one connection per command, plain ASCII):
 *  - `START` -> `OK` or `ERR <reason>`
 *  - `STOP`  -> `OK <byte-count>` followed by the raw MPEG-4 audio bytes, or `ERR <reason>`
 *
 * The service is started when the module activity runs and stays in the foreground so the
 * hook can always reach it while Locket records.
 */
class AudioCaptureService : Service() {

    private var recorder: MediaRecorder? = null
    private var capturing = false
    private val timeout = Handler(Looper.getMainLooper())

    @Volatile
    private var accepting = false

    private var server: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        stopServer()
        stopCapture()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startForegroundSafely()) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureServer()
        return START_STICKY
    }

    private fun startForegroundSafely(): Boolean = try {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(com.locketx.module.R.string.audio_capture_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("LocketX")
            .setContentText(getString(com.locketx.module.R.string.audio_capture_notification))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (t: Throwable) {
        Log.w(ModuleEntry.TAG, "audio bridge: cannot enter foreground", t)
        false
    }

    private fun ensureServer() {
        if (accepting) return
        accepting = true
        Thread({
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                server = socket
                Log.i(ModuleEntry.TAG, "audio bridge: listening on 127.0.0.1:$PORT")
                while (accepting) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    handleClient(client)
                }
            } catch (t: Throwable) {
                Log.w(ModuleEntry.TAG, "audio bridge: server failed", t)
            } finally {
                accepting = false
            }
        }, "locketx-audio-server").apply { isDaemon = true }.start()
    }

    private fun stopServer() {
        accepting = false
        runCatching { server?.close() }
        server = null
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 3000
            try {
                val input = socket.getInputStream()
                val command = readLine(input) ?: return
                val output = socket.getOutputStream()
                when (command.trim()) {
                    "START" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            // Foreground service type is already set; the permission check
                            // happens when MediaRecorder starts and is reported as ERR.
                        }
                        val started = startCapture()
                        output.write((if (started) "OK\n" else "ERR start\n").toByteArray())
                        output.flush()
                    }
                    "STOP" -> {
                        stopCapture()
                        val file = File(filesDir, AUDIO_NAME)
                        if (!file.isFile || file.length() <= 0L) {
                            output.write("ERR empty\n".toByteArray())
                            output.flush()
                            return
                        }
                        output.write("OK ${file.length()}\n".toByteArray())
                        file.inputStream().use { audio -> audio.copyTo(output) }
                        output.flush()
                        file.delete()
                    }
                    else -> {
                        output.write("ERR unknown\n".toByteArray())
                        output.flush()
                    }
                }
            } catch (t: Throwable) {
                Log.w(ModuleEntry.TAG, "audio bridge: client failed", t)
            }
        }
    }

    private fun readLine(input: java.io.InputStream): String? {
        val line = StringBuilder()
        while (line.length < 64) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return line.toString()
            line.append(b.toChar())
        }
        return null
    }

    @Synchronized
    private fun startCapture(): Boolean {
        if (capturing) return true
        val output = File(filesDir, AUDIO_NAME)
        if (output.exists()) output.delete()
        try {
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(output.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            capturing = true
            Log.i(ModuleEntry.TAG, "audio bridge: recording")
            timeout.removeCallbacksAndMessages(null)
            timeout.postDelayed({
                Log.w(ModuleEntry.TAG, "audio bridge: auto stop after timeout")
                stopCapture()
            }, MAX_CAPTURE_MS)
            return true
        } catch (t: Throwable) {
            Log.w(ModuleEntry.TAG, "audio bridge: cannot start (RECORD_AUDIO?)", t)
            runCatching { recorder?.release() }
            recorder = null
            capturing = false
            return false
        }
    }

    @Synchronized
    private fun stopCapture() {
        val r = recorder ?: return
        recorder = null
        capturing = false
        timeout.removeCallbacksAndMessages(null)
        try {
            r.stop()
            Log.i(ModuleEntry.TAG, "audio bridge: stopped")
        } catch (t: Throwable) {
            Log.w(ModuleEntry.TAG, "audio bridge: stop failed", t)
        } finally {
            runCatching { r.release() }
        }
    }

    companion object {
        const val AUDIO_NAME = "capture-audio.m4a"
        const val PORT = 38913
        private const val CHANNEL_ID = "locketx_audio_capture"
        private const val NOTIFICATION_ID = 0x4c58
        private const val MAX_CAPTURE_MS = 45_000L

        @Volatile
        private var instance: AudioCaptureService? = null
    }
}
