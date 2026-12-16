package com.locketx.module.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.locketx.module.ModuleEntry
import com.locketx.module.R
import com.locketx.module.ServiceHolder
import com.locketx.module.update.UpdateFileProvider
import com.locketx.module.update.UpdateManager
import com.locketx.module.video.AudioCaptureService
import io.github.libxposed.service.XposedService
import java.io.File

/**
 * Status screen: shows whether a framework is actually present and what it
 * supports. This is the fastest way to tell "module not activated" apart from
 * "module active but hooks did not match".
 */
class MainActivity : Activity(), ServiceHolder.Listener {

    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var scope: TextView
    private lateinit var requestScopeBtn: Button
    private lateinit var hotReloadBtn: Button
    private lateinit var updateStatus: TextView
    private lateinit var checkUpdateBtn: Button

    private var updateCheckStarted = false
    private var pendingInstall: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        details = findViewById(R.id.details)
        scope = findViewById(R.id.scope)
        requestScopeBtn = findViewById(R.id.request_scope)
        hotReloadBtn = findViewById(R.id.hot_reload)
        updateStatus = findViewById(R.id.update_status)
        checkUpdateBtn = findViewById(R.id.check_update)
        checkUpdateBtn.setOnClickListener { checkForUpdate() }
        status.text = getString(R.string.status_checking)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO_PERMISSION)
        }
    }

    override fun onStart() {
        super.onStart()
        ServiceHolder.addListener(this)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startAudioBridge()
        }
        if (!updateCheckStarted) {
            updateCheckStarted = true
            checkForUpdate()
        }
    }

    override fun onStop() {
        ServiceHolder.removeListener(this)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val apk = pendingInstall
        if (apk != null && packageManager.canRequestPackageInstalls()) {
            pendingInstall = null
            installUpdate(apk)
        }
    }

    // Called on a binder thread - always hop to the UI thread.
    override fun onServiceChanged(service: XposedService?) = runOnUiThread {
        if (service == null) render(null) else renderBound(service)
    }

    private fun render(text: String?) {
        status.text = text ?: getString(R.string.status_inactive)
        details.text = getString(R.string.compatibility_profile)
        scope.text = ""
        requestScopeBtn.isEnabled = false
        hotReloadBtn.isEnabled = false
    }

    private fun renderBound(service: XposedService) = try {
        status.text = getString(R.string.status_active)
        val caps = buildList {
            if (service.frameworkProperties and XposedService.PROP_CAP_SYSTEM != 0L) add("SYSTEM")
            if (service.frameworkProperties and XposedService.PROP_CAP_REMOTE != 0L) add("REMOTE")
            if (service.frameworkProperties and XposedService.PROP_RT_API_PROTECTION != 0L) add("API_PROTECTION")
        }
        details.text = buildString {
            appendLine(getString(R.string.compatibility_profile))
            appendLine("Framework: ${service.frameworkName} ${service.frameworkVersion}")
            appendLine("Version code: ${service.frameworkVersionCode}")
            appendLine("API: ${service.apiVersion}")
            append("Capabilities: ${caps.joinToString(", ").ifEmpty { "none" }}")
        }
        scope.text = getString(R.string.scope_fmt, service.scope.joinToString(", ").ifEmpty { "(empty)" })

        requestScopeBtn.isEnabled = true
        requestScopeBtn.setOnClickListener { requestScope(service) }

        // getRunningTargets()/hotReloadModule() are API 102 only, and the
        // service throws rather than silently failing below that.
        hotReloadBtn.isEnabled = service.apiVersion >= XposedService.API_102
        hotReloadBtn.setOnClickListener { hotReload(service) }
    } catch (t: Throwable) {
        render("Error: ${t.message}")
    }

    private fun requestScope(service: XposedService) {
        service.requestScope(listOf(ModuleEntry.TARGET_PACKAGE), object : XposedService.OnScopeEventListener {
            override fun onScopeRequestApproved(approved: List<String>) = runOnUiThread {
                toast("Scope approved: $approved")
                renderBound(service)
            }

            override fun onScopeRequestFailed(message: String) = runOnUiThread {
                toast("Scope request failed: $message")
            }
        })
    }

    private fun hotReload(service: XposedService) = try {
        val targets = service.runningTargets
        if (targets.isEmpty()) {
            toast("No running target process to reload")
        } else {
            targets.forEach { target ->
                service.hotReloadModule(target, null) { t, result ->
                    runOnUiThread { toast("${t.processName}: ${result.status()}") }
                }
            }
        }
    } catch (t: Throwable) {
        toast("Hot reload failed: ${t.message}")
    }

    // ---- Self update -------------------------------------------------------------------

    /**
     * Reads the latest GitHub release off the UI thread. When the release tag is newer
     * than the installed version the APK is downloaded automatically and the system
     * installer is opened. Failures stay in [updateStatus]; they never touch the status
     * screen above.
     */
    private fun checkForUpdate() {
        updateStatus.text = getString(R.string.update_checking)
        checkUpdateBtn.isEnabled = false
        Thread {
            val latest = runCatching { UpdateManager.fetchLatest() }
            val current = currentVersionName()
            runOnUiThread {
                checkUpdateBtn.isEnabled = true
                val release = latest.getOrNull()
                when {
                    release == null ->
                        updateStatus.text = getString(R.string.update_check_failed)
                    !UpdateManager.isNewer(release.version, current) ->
                        updateStatus.text = getString(R.string.update_up_to_date, current)
                    else -> downloadUpdate(release)
                }
            }
        }.start()
    }

    private fun downloadUpdate(release: UpdateManager.Release) {
        updateStatus.text = getString(R.string.update_downloading, release.version)
        checkUpdateBtn.isEnabled = false
        Thread {
            val result = runCatching {
                UpdateManager.download(release, File(cacheDir, UpdateFileProvider.DIRECTORY))
            }
            runOnUiThread {
                checkUpdateBtn.isEnabled = true
                val apk = result.getOrNull()
                if (apk == null) {
                    val reason = result.exceptionOrNull()?.message ?: "unknown"
                    updateStatus.text = getString(R.string.update_download_failed, reason)
                } else {
                    updateStatus.text = getString(R.string.update_ready, release.version)
                    installUpdate(apk)
                }
            }
        }.start()
    }

    private fun installUpdate(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstall = apk
            toast(getString(R.string.update_allow_install))
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(UpdateFileProvider.uriFor(this, apk), UpdateFileProvider.APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (t: Throwable) {
            toast("Install failed: ${t.message}")
        }
    }

    private fun currentVersionName(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
    } catch (_: Throwable) {
        "0"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun startAudioBridge() {
        try {
            startForegroundService(Intent(this, AudioCaptureService::class.java))
        } catch (_: Throwable) {
            // The bridge is optional; video still records without audio if it cannot start.
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO_PERMISSION &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startAudioBridge()
        }
    }

    private companion object {
        const val REQUEST_AUDIO_PERMISSION = 1001
    }
}
