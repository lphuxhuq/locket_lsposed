package com.locketx.module.hooks

import android.content.Context
import android.util.Log
import com.locketx.module.ModuleEntry
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.io.File
import java.lang.reflect.Executable
import java.util.Collections

/**
 * Unlocks Locket Gold and the server-gated features on native builds (2.x), where no React
 * Native bundle exists.
 *
 * ## What it hooks, and why that is enough
 *
 * 2.4.1 resolves every feature through one immutable snapshot object built as
 * `(long, Map<String, String>)` and read back with a truthy `(String) -> boolean`
 * accessor. Its gate line is literally:
 *
 * ```
 * boolean gold = override || snapshot.a("android_gold_subscription_override");
 * ```
 *
 * and every other feature is the same shape: one key in that map. So the unlock is a table
 * of entries, not a code path - [OVERRIDES] holds the ones this module touches. The class
 * name is R8-random per release, which is why [DexGateScanner] resolves it from the APK's
 * own dex by shape at process start.
 *
 * Two hooks go on it, because R8 inlining decides which one actually fires:
 *
 *  - the constructor: a copy of the map with the table applied is handed on. This survives
 *    `a()` being inlined into its callers, so it is the primary path.
 *  - the accessor: answers the overridden keys and logs every other key the app asks for.
 *    That log is the proof the resolved class really is the feature snapshot, and it is how
 *    the table was built in the first place.
 *
 * Everything outside the table is passed through untouched - other gates, experiment
 * variants and the upsell configuration keep whatever the server sent.
 */
object NativeGateHook : LocketHook {

    override val id = "native.feature.gold"

    /**
     * Remote Config entries this module rewrites, keyed exactly as the app asks for them.
     *
     * Built from this install's own activated configuration rather than a wish list: every
     * key below is one Locket's server sent here with the opposite value. Feature gates the
     * server left off are switched on, and the history ad slots plus their reporting are
     * switched off - the same stance the React Native module shipped for 1.x.
     *
     * Keys the app never asks for cost nothing: the accessor only answers when called, and
     * the snapshot patch only rewrites entries already present.
     */
    private val OVERRIDES: Map<String, String> = linkedMapOf(
        // Gold itself.
        "android_gold_subscription_override" to "true",
        // Feature gates this build receives as false.
        "beta_features_enabled" to "true",
        "moment_views_enabled" to "true",
        "music_caption_enabled" to "true",
        "overlay_navigator_enabled" to "true",
        "calendar_rewind_enabled" to "true",
        "reply_moment_photo_enabled" to "true",
        "rollcall_memories_streaks_enabled" to "true",
        "rollcall_tap_to_tag_enabled" to "true",
        "share_history_prompt_enabled" to "true",
        "user_data_export_enabled" to "true",
        "android_user_data_export_enabled" to "true",
        "widget_stale_state_enabled" to "true",
        // History ads: slots and reporting both closed.
        "android_history_ads_enabled" to "false",
        "android_history_ads_reporting_enabled" to "false",
    )

    /** Value the accessor's truthy parser accepts. */
    private const val TRUTHY = "true"

    /** Bounded so a hostile or chattery caller cannot flood logcat. */
    private const val MAX_LOGGED_KEYS = 64

    private val loggedKeys: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /**
     * Kill switch, resolved once per process.
     *
     * A native unlock has no second opinion: if the app misbehaves with Gold on, the only
     * way to tell "my hook did this" from "the app always does this" is to run the same
     * screen both ways. `touch files/lx_gate_off` in the target app's data dir, restart
     * it, and every gate read passes through untouched - no rebuild, no reinstall, and
     * the same build produces both sides of the comparison.
     */
    private const val KILL_SWITCH = "lx_gate_off"

    @Volatile
    private var overrideEnabled = true

    override fun resolveAll(ctx: HookContext): List<Executable> {
        overrideEnabled = !File(filesDirHint(ctx), KILL_SWITCH).exists()
        if (!overrideEnabled) {
            ctx.log("native gate: kill switch present - overriding nothing (log-only)")
        }
        val apks = codePaths(ctx)
        val started = System.nanoTime()
        val candidates = try {
            DexGateScanner.findSnapshotClasses(apks)
        } catch (t: Throwable) {
            ctx.warn("native gate: dex scan failed", t)
            emptyList()
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        ctx.log("native gate: scanned ${apks.size} apk(s) in ${elapsedMs}ms, ${candidates.size} candidate(s)")

        if (candidates.isEmpty()) {
            ctx.warn("native gate: no feature snapshot class matched - features left alone")
            return emptyList()
        }
        if (candidates.size > 1) {
            ctx.warn("native gate: ${candidates.size} candidates ${candidates.joinToString()} - hooking all")
        }

        val targets = ArrayList<Executable>()
        for (name in candidates) {
            val clazz = ctx.findClass(name) ?: continue
            val constructor = clazz.declaredConstructors.firstOrNull {
                val types = it.parameterTypes
                types.size == 2 && types[0] == java.lang.Long.TYPE && Map::class.java.isAssignableFrom(types[1])
            }
            val accessor = clazz.declaredMethods.firstOrNull {
                val types = it.parameterTypes
                types.size == 1 && types[0] == String::class.java && it.returnType == java.lang.Boolean.TYPE
            }
            if (constructor == null && accessor == null) {
                ctx.warn("native gate: $name matched the dex shape but not at runtime")
                continue
            }
            if (constructor != null) {
                targets.add(constructor)
                ctx.log("native gate: ctor ${clazz.name}.<init>(long, Map)")
            }
            if (accessor != null) {
                targets.add(accessor)
                ctx.log("native gate: accessor ${clazz.name}.${accessor.name}(String)Z")
            }
        }
        if (targets.isEmpty()) ctx.warn("native gate: nothing hookable - gold left alone")
        return targets
    }

    override fun hooker(module: XposedModule) = Hooker { chain ->
        val args = chain.args
        when {
            // Constructor: (long, Map<String, String>) -> (long, Map with overrides applied)
            args.size == 2 && args[1] is Map<*, *> -> {
                noteConstructor(module, args)
                val original = args[1] as Map<*, *>
                if (!overrideEnabled) {
                    logFields(module, original)
                    chain.proceed()
                } else {
                    // Remote Config ships every key it knows, so most entries are already
                    // present and carry the value the server chose. Overwrite them rather
                    // than adding - this is the layer that still holds if R8 inlined the
                    // accessor into its callers.
                    val patched = LinkedHashMap<Any?, Any?>(original.size + OVERRIDES.size)
                    patched.putAll(original)
                    var changed = 0
                    for ((key, value) in OVERRIDES) {
                        if (original[key] != value) {
                            patched[key] = value
                            changed++
                        }
                    }
                    if (changed == 0) {
                        logFields(module, original)
                        chain.proceed()
                    } else {
                        module.log(
                            Log.INFO, ModuleEntry.TAG,
                            "native gate: snapshot rewritten, $changed/${OVERRIDES.size} overrides (${original.size} keys)",
                        )
                        // proceed takes the whole argument array, not varargs.
                        chain.proceed(arrayOf(args[0], patched))
                    }
                }
            }
            // Accessor: (String) -> boolean
            args.size == 1 && args[0] is String -> {
                val key = args[0] as String
                val forced = if (overrideEnabled) OVERRIDES[key] else null
                if (forced != null) {
                    module.log(Log.INFO, ModuleEntry.TAG, "native gate: forced $key=$forced")
                    forced == TRUTHY
                } else {
                    logOnce(module, key)
                    chain.proceed()
                }
            }
            else -> chain.proceed()
        }
    }

    /** One line per distinct key: the gate map, as the app itself enumerates it. */
    private fun logOnce(module: XposedModule, key: String) {
        if (loggedKeys.size >= MAX_LOGGED_KEYS) return
        if (loggedKeys.add(key)) {
            module.log(Log.INFO, ModuleEntry.TAG, "native gate: read $key")
        }
    }

    @Volatile
    private var constructorHits = 0

    /**
     * Records the constructor being reached at all. If this stays silent while the
     * accessor fires, the snapshots were built before the module was installed (or the
     * constructor was inlined into its callers), and the map patch is dead weight on this
     * build - which is worth knowing rather than assuming.
     */
    private fun noteConstructor(module: XposedModule, args: List<Any?>) {
        if (constructorHits >= 3) return
        constructorHits++
        module.log(Log.INFO, ModuleEntry.TAG, "native gate: ctor hook hit, args=${args.size}")
    }

    @Volatile
    private var loggedFirstSnapshot = false

    /**
     * Says once, in one line, how far the server's own values sit from the table above.
     * That is what tells "my override is the only reason these are on" apart from "the map
     * already said so", which is exactly the reading a silent hook cannot give.
     */
    private fun logFields(module: XposedModule, map: Map<*, *>) {
        if (loggedFirstSnapshot) return
        loggedFirstSnapshot = true
        val differing = OVERRIDES.count { (key, value) -> map[key] != value }
        module.log(
            Log.INFO, ModuleEntry.TAG,
            "native gate: first snapshot ${map.size} keys, $differing/${OVERRIDES.size} would be overridden",
        )
    }

    /**
     * The target app's files dir. The hook runs inside the app's process, so its own
     * Application is reachable through ActivityThread; the literal path is the fallback
     * for the narrow window before that exists.
     */
    private fun filesDirHint(ctx: HookContext): File = try {
        val activityThread = Class.forName("android.app.ActivityThread")
        val app = activityThread.getMethod("currentApplication").invoke(null) as? Context
        app?.filesDir ?: File("/data/data/${ctx.packageName}/files")
    } catch (_: Throwable) {
        File("/data/data/${ctx.packageName}/files")
    }

    /** The app's own APK plus every split - the dex we scan must be the one it runs. */
    private fun codePaths(ctx: HookContext): List<File> {
        val info = ctx.applicationInfo
        val paths = ArrayList<String>(2)
        info.sourceDir?.let { paths.add(it) }
        info.splitSourceDirs?.let { paths.addAll(it) }
        return paths.map(::File)
    }
}
