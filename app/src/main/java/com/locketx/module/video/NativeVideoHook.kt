package com.locketx.module.video

import android.content.Context
import android.media.MediaFormat
import android.util.Log
import com.locketx.module.ModuleEntry
import com.locketx.module.hooks.HookContext
import com.locketx.module.hooks.LocketHook
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.io.File
import java.lang.reflect.Executable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Locket 2.4.1 native video patches.
 *
 * The capture pipeline hard-codes a 2.5-second recording (`2500L` reaches
 * `FileOutputOptions.Builder.setDurationLimitMillis` through `dd5.c1(long)`) and never
 * enables audio because Locket's manifest does not request RECORD_AUDIO.
 *
 * This hook:
 *  - intercepts the duration-limit builder call and replaces the limit with 30 s;
 *  - around `PendingRecordingImpl.start`, asks [AudioCaptureService] (module app process,
 *    over loopback) to record the microphone;
 *  - on the Finalize event, fetches that audio and muxes it into the recorded MP4 before
 *    Locket's own event handler runs.
 *
 * Class names (`dd5`, `ar`, `l82`, event `q9g`) are the R8 names of Locket 2.4.1. Lookups
 * are by class and signature so a renamed method inside them still binds.
 */
object NativeVideoHook : LocketHook {

    override val id = "native.video.gold"

    private const val BUILDER_CLASS = "dd5"
    private const val PENDING_CLASS = "ar"
    private const val DURATION_METHOD = "c1"
    private const val START_METHOD = "G"
    private const val LISTENER_METHOD = "accept"
    private const val FINALIZE_EVENT_CLASS = "q9g"
    private const val STATE_CLASS = "el2"
    private const val TIMER_CLASS = "di2"
    private const val CONTROLLER_CLASS = "ql2"
    private const val MEDIA_ITEM_CLASS = "dt4"
    private const val PROGRESS_CLASS = "ol2"

    private const val TARGET_DURATION_MS = 30_000L
    private const val AUDIO_PORT = AudioCaptureService.PORT
    private const val MAX_VIDEO_BITRATE = 900_000

    @Volatile
    private var durationClass: Class<*>? = null

    @Volatile
    private var pendingClass: Class<*>? = null

    @Volatile
    private var listenerClass: Class<*>? = null

    @Volatile
    private var timerStateClass: Class<*>? = null

    @Volatile
    private var timerClass: Class<*>? = null

    @Volatile
    private var controllerClass: Class<*>? = null

    @Volatile
    private var mediaItemClass: Class<*>? = null

    @Volatile
    private var progressClass: Class<*>? = null

    private val loggedDuration = AtomicBoolean(false)
    private val loggedBitrate = AtomicBoolean(false)
    private val loggedStopCaller = AtomicBoolean(false)
    private val loggedRemoveAudio = AtomicBoolean(false)
    private val loggedProgress = AtomicBoolean(false)
    private val sessions = ConcurrentHashMap<Any, Session>()

    private data class Session(val videoFile: File, val context: Context)

    override fun resolveAll(ctx: HookContext): List<Executable> {
        val out = ArrayList<Executable>()

        val builder = ctx.findClass(BUILDER_CLASS)
        val durationMethod = builder?.declaredMethods?.firstOrNull {
            it.name == DURATION_METHOD &&
                it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(Long::class.javaPrimitiveType))
        }
        if (builder != null && durationMethod != null) {
            durationClass = builder
            out.add(durationMethod)
            ctx.log("video: duration hook ${builder.name}.$DURATION_METHOD(long)")
        } else {
            ctx.warn("video: duration builder $BUILDER_CLASS.$DURATION_METHOD(long) not found")
        }

        val pending = ctx.findClass(PENDING_CLASS)
        val startMethod = pending?.declaredMethods?.firstOrNull {
            it.name == START_METHOD &&
                it.parameterTypes.size == 2 &&
                Executor::class.java.isAssignableFrom(it.parameterTypes[0])
        }
        if (pending != null && startMethod != null) {
            pendingClass = pending
            out.add(startMethod)
            val listener = startMethod.parameterTypes[1]
            val accept = listener.declaredMethods.firstOrNull {
                it.name == LISTENER_METHOD && it.parameterTypes.size == 1
            }
            if (accept != null) {
                listenerClass = listener
                out.add(accept)
                ctx.log("video: start/event hooks ${pending.name}.$START_METHOD + ${listener.name}.$LISTENER_METHOD")
            } else {
                ctx.warn("video: listener ${listener.name}.$LISTENER_METHOD not found")
            }
            ctx.log("video: duration limit -> $TARGET_DURATION_MS ms, audio mux enabled")
        } else {
            ctx.warn("video: pending-recording start $PENDING_CLASS.$START_METHOD not found")
        }

        if (out.isEmpty()) ctx.warn("video: no video hook installed")

        val setInteger = runCatching {
            MediaFormat::class.java.getDeclaredMethod(
                "setInteger",
                String::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        if (setInteger != null) {
            out.add(setInteger)
            ctx.log("video: bitrate cap -> $MAX_VIDEO_BITRATE bps (keeps 30 s under 6 MiB upload limit)")
        } else {
            ctx.warn("video: MediaFormat.setInteger not found")
        }

        val state = ctx.findClass(STATE_CLASS)
        val stateCtor = state?.declaredConstructors?.firstOrNull {
            it.parameterTypes.size == 9 &&
                it.parameterTypes[7] == Long::class.javaPrimitiveType &&
                it.parameterTypes[8] == Int::class.javaPrimitiveType
        }
        if (state != null && stateCtor != null) {
            timerStateClass = state
            out.add(stateCtor)
            ctx.log("video: capture-state duration hook ${state.name}")
        } else {
            ctx.warn("video: capture-state ${STATE_CLASS} duration constructor not found")
        }

        val timer = ctx.findClass(TIMER_CLASS)
        val timerCtor = timer?.declaredConstructors?.firstOrNull {
            it.parameterTypes.size == 5 && it.parameterTypes[2] == Long::class.javaPrimitiveType
        }
        if (timer != null && timerCtor != null) {
            timerClass = timer
            out.add(timerCtor)
            ctx.log("video: auto-stop timer duration hook ${timer.name}")
        } else {
            ctx.warn("video: auto-stop timer ${TIMER_CLASS} constructor not found")
        }

        val controller = ctx.findClass(CONTROLLER_CLASS)
        val stopMethod = controller?.declaredMethods?.firstOrNull {
            it.name == "n" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == Boolean::class.javaPrimitiveType
        }
        if (controller != null && stopMethod != null) {
            controllerClass = controller
            out.add(stopMethod)
            ctx.log("video: recording control hook ${controller.name}.${stopMethod.name}")
        } else {
            ctx.warn("video: recording control ${CONTROLLER_CLASS}.n not found")
        }

        val mediaItem = ctx.findClass(MEDIA_ITEM_CLASS)
        val mediaItemCtor = mediaItem?.declaredConstructors?.firstOrNull { it.parameterTypes.size == 1 }
        if (mediaItem != null && mediaItemCtor != null) {
            mediaItemClass = mediaItem
            out.add(mediaItemCtor)
            ctx.log("video: keep-audio hook ${mediaItem.name}")
        } else {
            ctx.warn("video: media-item ${MEDIA_ITEM_CLASS} constructor not found")
        }

        val progress = ctx.findClass(PROGRESS_CLASS)
        val progressCtor = progress?.declaredConstructors?.firstOrNull {
            it.parameterTypes.size == 4 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType &&
                it.parameterTypes[2] == Long::class.javaPrimitiveType
        }
        if (progress != null && progressCtor != null) {
            progressClass = progress
            out.add(progressCtor)
            ctx.log("video: camera-progress duration hook ${progress.name}")
        } else {
            ctx.warn("video: camera-progress ${PROGRESS_CLASS} constructor not found")
        }

        return out
    }

    override fun hooker(module: XposedModule) = Hooker { chain ->
        val target = chain.executable
        when {
            target.declaringClass === durationClass && target.name == DURATION_METHOD -> {
                if (loggedDuration.compareAndSet(false, true)) {
                    module.log(Log.INFO, ModuleEntry.TAG, "video: duration limit $TARGET_DURATION_MS ms")
                }
                chain.proceed(arrayOf<Any?>(TARGET_DURATION_MS))
            }
            target.declaringClass === pendingClass && target.name == START_METHOD ->
                onRecordingStart(chain, module)
            target.declaringClass === listenerClass && target.name == LISTENER_METHOD ->
                onVideoEvent(chain, module)
            target.declaringClass === MediaFormat::class.java && target.name == "setInteger" -> {
                val key = chain.args.getOrNull(0) as? String
                val value = chain.args.getOrNull(1) as? Int
                if ((key == "bitrate" || key == "bit-rate") &&
                    value != null &&
                    value > MAX_VIDEO_BITRATE
                ) {
                    if (loggedBitrate.compareAndSet(false, true)) {
                        module.log(
                            Log.INFO, ModuleEntry.TAG,
                            "video: bitrate $value -> $MAX_VIDEO_BITRATE",
                        )
                    }
                    chain.proceed(arrayOf<Any?>(key, MAX_VIDEO_BITRATE))
                } else {
                    chain.proceed()
                }
            }
            target.declaringClass === timerStateClass && target is java.lang.reflect.Constructor<*> -> {
                val args = chain.args.toTypedArray()
                if (args.size >= 9 && args[7] is Long && args[8] is Int) {
                    args[7] = TARGET_DURATION_MS
                    // Clear the synthetic default mask bit for the duration parameter.
                    args[8] = (args[8] as Int) and 65536.inv()
                }
                chain.proceed(args)
            }
            target.declaringClass === timerClass && target is java.lang.reflect.Constructor<*> -> {
                val args = chain.args.toTypedArray()
                if (args.size >= 3 && args[2] is Long) args[2] = TARGET_DURATION_MS
                chain.proceed(args)
            }
            target.declaringClass === controllerClass && target.name == "n" -> {
                val stop = chain.args.getOrNull(0) == true
                if (stop) {
                    val stack = Thread.currentThread().stackTrace
                    val fromDi2 = stack.any { it.className == "di2" || it.className.endsWith(".di2") }
                    if (fromDi2) {
                        if (loggedStopCaller.compareAndSet(false, true)) {
                            module.log(Log.INFO, ModuleEntry.TAG, "video: suppressed di2 auto-stop")
                        }
                        return@Hooker null
                    }
                }
                chain.proceed()
            }
            target.declaringClass === mediaItemClass && target is java.lang.reflect.Constructor<*> -> {
                val source = chain.args.getOrNull(0)
                if (source != null) {
                    val removed = runCatching {
                        val field = source.javaClass.getDeclaredField("b")
                        field.isAccessible = true
                        val was = field.getBoolean(source)
                        if (was) field.setBoolean(source, false)
                        was
                    }.getOrDefault(false)
                    if (removed && loggedRemoveAudio.compareAndSet(false, true)) {
                        module.log(Log.INFO, ModuleEntry.TAG, "video: post-processing removeAudio cleared")
                    }
                }
                chain.proceed()
            }
            target.declaringClass === progressClass && target is java.lang.reflect.Constructor<*> -> {
                val args = chain.args.toTypedArray()
                // ol2(long captureId, ql2 controller, long durationMs, i92 camera)
                // seeds hec.b, the Choreographer-driven progress ring; stock is 2.5 s.
                if (args.size >= 4 && args[2] is Long) {
                    if (loggedProgress.compareAndSet(false, true)) {
                        module.log(
                            Log.INFO, ModuleEntry.TAG,
                            "video: camera progress ${args[2]} -> $TARGET_DURATION_MS ms",
                        )
                    }
                    args[2] = TARGET_DURATION_MS
                }
                chain.proceed(args)
            }
            else -> chain.proceed()
        }
    }

    private fun onRecordingStart(chain: Chain, module: XposedModule): Any? {
        val listener = chain.args.getOrNull(1)
        val pending = chain.thisObject
        if (listener != null && pending != null) {
            val context = findContext(pending) ?: currentApplication()
            val videoFile = findVideoFile(pending)
            if (context != null && videoFile != null) {
                sessions[listener] = Session(videoFile, context)
                module.log(Log.INFO, ModuleEntry.TAG, "video: target ${videoFile.absolutePath}")
                startAudioCapture(module)
            } else {
                module.log(
                    Log.WARN, ModuleEntry.TAG,
                    "video: cannot identify recording target (context=${context != null}, file=${videoFile != null})",
                )
            }
        }
        return chain.proceed()
    }

    private fun onVideoEvent(chain: Chain, module: XposedModule): Any? {
        val listener = chain.thisObject
        val event = chain.args.getOrNull(0)
        if (listener != null && event != null && event.javaClass.name == FINALIZE_EVENT_CLASS) {
            val session = sessions.remove(listener)
            if (session != null) {
                val code = runCatching { event.javaClass.getMethod("a").invoke(event) }.getOrNull()
                module.log(Log.INFO, ModuleEntry.TAG, "video: finalize code=$code")
                finishRecording(session, module)
            }
        }
        return chain.proceed()
    }

    /** START is fire-and-forget on a worker thread so a slow bridge never blocks capture. */
    private fun startAudioCapture(module: XposedModule) {
        Thread({
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", AUDIO_PORT), 800)
                    socket.soTimeout = 1200
                    socket.getOutputStream().write("START\n".toByteArray())
                    socket.getOutputStream().flush()
                    val response = socket.getInputStream().bufferedReader().readLine()
                    module.log(Log.INFO, ModuleEntry.TAG, "video: audio bridge $response")
                }
            } catch (t: Throwable) {
                module.log(Log.WARN, ModuleEntry.TAG, "video: audio bridge unavailable (${t.javaClass.simpleName})")
            }
        }, "locketx-audio-start").apply { isDaemon = true }.start()
    }

    private fun finishRecording(session: Session, module: XposedModule) {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            val audioTemp = File(session.context.cacheDir, "locketx-audio-${System.nanoTime()}.m4a")
            try {
                if (!fetchAudio(audioTemp)) {
                    result.set("no audio captured (bridge unavailable or mic permission)")
                    return@Thread
                }
                val ok = VideoAudioMuxer.merge(session.videoFile, audioTemp)
                result.set(
                    if (ok) "audio mux OK (${session.videoFile.name}, audio=${audioTemp.length()} bytes)"
                    else "audio mux failed (${session.videoFile.name}, audio=${audioTemp.length()} bytes)",
                )
            } catch (t: Throwable) {
                result.set("audio finalize failed: ${t.message}")
            } finally {
                audioTemp.delete()
            }
        }, "locketx-audio-finalize")
        worker.start()
        worker.join(4000)
        val message = result.get()
        if (message == null) {
            module.log(Log.WARN, ModuleEntry.TAG, "video: audio finalize timed out")
        } else {
            val ok = message.startsWith("audio mux OK")
            module.log(if (ok) Log.INFO else Log.WARN, ModuleEntry.TAG, "video: $message")
        }
    }

    /**
     * Sends STOP and receives one file from the bridge. Runs on a worker thread; the
     * header is read byte by byte so the binary body that follows is not buffered away.
     */
    private fun fetchAudio(target: File): Boolean {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", AUDIO_PORT), 800)
            socket.soTimeout = 1500
            socket.getOutputStream().write("STOP\n".toByteArray())
            socket.getOutputStream().flush()
            val input = socket.getInputStream()
            val header = StringBuilder()
            while (header.length < 64) {
                val b = input.read()
                if (b < 0) return false
                if (b == '\n'.code) break
                header.append(b.toChar())
            }
            val parts = header.toString().trim().split(' ')
            if (parts.firstOrNull() != "OK") return false
            val length = parts.getOrNull(1)?.toLongOrNull() ?: return false
            if (length <= 0L || length > 200_000_000L) return false
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0L) {
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read <= 0) return false
                    output.write(buffer, 0, read)
                    remaining -= read
                }
            }
            return target.length() == length
        }
    }

    private fun findContext(obj: Any): Context? {
        for (field in obj.javaClass.declaredFields) {
            if (!Context::class.java.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            val value = runCatching { field.get(obj) }.getOrNull()
            if (value is Context) return value
        }
        return null
    }

    /**
     * `ar.c` is the FileOutputOptions object on Locket 2.4.1. Restricting the walk to
     * that field matters: the Recorder object next to it also holds unrelated older
     * File references, and taking the first File in the whole object picked a stale path.
     */
    private fun findVideoFile(obj: Any): File? {
        val options = runCatching {
            obj.javaClass.getDeclaredField("c").apply { isAccessible = true }.get(obj)
        }.getOrNull()
        return findFile(options, 0, HashSet())
    }

    private fun findFile(value: Any?, depth: Int, seen: MutableSet<Int>): File? {
        if (value == null || depth > 4) return null
        if (value is File) return value
        val cls = value.javaClass
        if (cls.isPrimitive || cls.name.startsWith("java.") || cls.name.startsWith("android.")) return null
        if (!seen.add(System.identityHashCode(value))) return null
        for (field in cls.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val child = runCatching { field.get(value) }.getOrNull() ?: continue
            val found = findFile(child, depth + 1, seen)
            if (found != null) return found
        }
        return null
    }

    private fun currentApplication(): Context? = try {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Throwable) {
        null
    }
}
