package com.locketx.module.hooks

import android.util.Log
import com.locketx.module.ModuleEntry
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable

/**
 * TEMPORARY diagnostic hook. Logs the classes the target app actually loads from the
 * namespaces we care about, so an obfuscated build can be mapped before anything is
 * hooked into it.
 *
 * Why this exists: Locket 2.4.1 ships no React Native runtime and no Hermes bundle
 * (no `com.facebook.react.**` classes, no `.bundle` asset), so [BundlePatchHook] and
 * [FirestoreBadgeHook] resolve nothing and correctly install nothing. Everything left -
 * RevenueCat, Firestore - is R8-renamed, so the only way to learn the real names is to
 * watch them load: `ClassLoader.loadClass` and `Class.forName` are the two chokepoints
 * every one of those classes has to pass through.
 *
 * Logging only. It installs no behaviour change, and removing it from [HookRegistry] is
 * the whole uninstall.
 */
object ClassProbeHook : LocketHook {

    override val id = "probe.classes"

    /** Namespaces whose loaded classes answer the design questions. */
    private val INTEREST = listOf(
        "com.revenuecat",
        "com.google.firebase.firestore",
        "com.google.firebase.auth",
        "com.locket",
    )

    /** Hot path: skip the work unless the prefix matches. */
    private fun interesting(name: String?) =
        name != null && name.isNotEmpty() && INTEREST.any { name.startsWith(it) }

    override fun resolveAll(ctx: HookContext): List<Executable> {
        val targets = ArrayList<Executable>()
        ctx.findMethod(ClassLoader::class.java, "loadClass", String::class.java)?.let { targets.add(it) }
        // Class.forName(String, boolean, ClassLoader) - the app reaches obfuscated firebase
        // classes through Retrofit/Firebase component discovery too, which uses this form.
        try {
            Class.forName("java.lang.Class")
                .getDeclaredMethod("forName", String::class.java, Boolean::class.javaPrimitiveType, ClassLoader::class.java)
                ?.let { targets.add(it) }
        } catch (_: Throwable) {
            ctx.warn("probe: static Class.forName not found")
        }
        if (targets.isEmpty()) ctx.warn("probe: no class-load chokepoint found")
        return targets
    }

    override fun hooker(module: XposedModule) = Hooker { chain ->
        val result = chain.proceed()
        try {
            val name = chain.args.getOrNull(0)
            if (interesting(name as? String)) {
                module.log(Log.INFO, ModuleEntry.TAG, "probe: loaded ${name}")
            }
        } catch (_: Throwable) {
            // A probe must never disturb the app.
        }
        result
    }
}
