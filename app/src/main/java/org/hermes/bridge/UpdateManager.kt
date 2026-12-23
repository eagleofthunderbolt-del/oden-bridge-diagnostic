package org.hermes.bridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import java.io.File
import java.io.FileInputStream
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/**
 * Conservative self-updater.
 *
 * Checks a public GitHub Release manifest, downloads only a newer matching
 * Odin package, verifies its SHA-256 and APK metadata, then stages it through
 * Android PackageInstaller. Android still owns the final confirmation screen.
 */
object UpdateManager {
    private const val REPOSITORY = "eagleofthunderbolt-del/hermes-bridge-diagnostic"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$REPOSITORY/releases/latest"
    private const val MANIFEST_ASSET_NAME = "odin-update.json"
    private const val PREFS = ChatGptAccessibilityService.PREFS_NAME
    private const val APK_FILE = "odin-update.apk"
    private const val APK_PART_FILE = "odin-update.apk.part"

    data class CheckResult(val message: String, val updateReady: Boolean = false)

    fun checkForUpdate(context: Context, callback: (CheckResult) -> Unit) {
        val appContext = context.applicationContext
        Thread {
            val result = try {
                // Resolve the manifest through the latest-release API rather than
                // GitHub's /releases/latest/download shortcut, which can return 404
                // even while the latest release and its named asset exist.
                val release = JSONObject(readHttpsText(LATEST_RELEASE_API))
                require(!release.optBoolean("draft", true) &&
                    !release.optBoolean("prerelease", true)) {
                    "Latest GitHub release is not a published stable release."
                }
                val assets = release.optJSONArray("assets")
                    ?: throw IllegalStateException("Latest release has no assets list.")
                var manifestUrl: String? = null
                for (index in 0 until assets.length()) {
                    val asset = assets.optJSONObject(index) ?: continue
                    if (asset.optString("name") == MANIFEST_ASSET_NAME &&
                        asset.optString("state") == "uploaded") {
                        manifestUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                require(!manifestUrl.isNullOrBlank() &&
                    manifestUrl!!.startsWith("https://github.com/$REPOSITORY/releases/download/")) {
                    "Latest release does not contain the official $MANIFEST_ASSET_NAME asset."
                }
                val manifest = JSONObject(readHttpsText(manifestUrl!!))
                val targetPackage = manifest.getString("packageName")
                require(targetPackage == appContext.packageName) {
                    "Update rejected: package name does not match this installation."
                }
                val targetCode = manifest.getLong("versionCode")
                val targetName = manifest.getString("versionName")
                val expectedHash = manifest.getString("sha256")
                    .removePrefix("sha256:").lowercase(Locale.ROOT)
                require(expectedHash.matches(Regex("[0-9a-f]{64}"))) {
                    "Update rejected: release checksum is invalid."
                }
                val installedCode = installedVersionCode(appContext)
                val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                prefs.edit().putLong("updater_last_check_time", System.currentTimeMillis()).apply()

                if (targetCode <= installedCode) {
                    CheckResult("Odin is up to date (installed $installedCode, latest $targetCode).")
                } else {
                    val apkUrl = manifest.getString("apkUrl")
                    require(apkUrl.startsWith("https://github.com/$REPOSITORY/releases/download/")) {
                        "Update rejected: APK is not hosted in the official Odin release."
                    }
                    val staged = File(appContext.filesDir, APK_FILE)
                    val alreadyStaged = prefs.getLong("updater_staged_version_code", -1L) == targetCode &&
                        staged.isFile && sha256(staged) == expectedHash
                    if (!alreadyStaged) {
                        val part = File(appContext.filesDir, APK_PART_FILE)
                        if (part.exists()) part.delete()
                        downloadHttps(apkUrl, part)
                        val actualHash = sha256(part)
                        require(actualHash == expectedHash) {
                            "Update rejected: downloaded APK checksum does not match the release manifest."
                        }
                        val archive = packageInfoFromArchive(appContext, part)
                        require(archive.packageName == appContext.packageName) {
                            "Update rejected: APK package name does not match."
                        }
                        require(packageVersionCode(archive) == targetCode) {
                            "Update rejected: APK version does not match the release manifest."
                        }
                        if (staged.exists()) staged.delete()
                        require(part.renameTo(staged)) { "Could not stage the verified APK." }
                    }
                    prefs.edit()
                        .putLong("updater_staged_version_code", targetCode)
                        .putString("updater_staged_version_name", targetName)
                        .putString("updater_staged_sha256", expectedHash)
                        .putString("updater_staged_apk_path", staged.absolutePath)
                        .putString("updater_phase", "DOWNLOADED_AND_VERIFIED")
                        .apply()
                    CheckResult("Verified Odin $targetName is downloaded and ready to install.", true)
                }
            } catch (error: Exception) {
                CheckResult("Update check failed safely: " +
                    (error.message ?: error.javaClass.simpleName))
            }
            val state = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            state.edit()
                .putString("updater_status", result.message)
                .putString("updater_phase", if (result.updateReady) "DOWNLOADED_AND_VERIFIED" else
                    if (result.message.contains("up to date", true)) "UP_TO_DATE" else
                        if (result.message.startsWith("Update check failed")) "CHECK_FAILED" else
                            state.getString("updater_phase", "IDLE"))
                .apply()
            callback(result)
        }.start()
    }

    fun installDownloadedUpdate(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val apk = File(prefs.getString("updater_staged_apk_path", "").orEmpty())
        val targetCode = prefs.getLong("updater_staged_version_code", -1L)
        if (!apk.isFile || targetCode <= installedVersionCode(context)) {
            return "No verified newer update is ready."
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            prefs.edit().putString("updater_phase", "WAITING_UNKNOWN_SOURCES_PERMISSION").apply()
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            try {
                context.startActivity(permissionIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (error: Exception) {
                return "Open Odin and tap Update Odin to finish installation: ${error.message ?: error.javaClass.simpleName}"
            }
            return "Allow Odin to install apps from this source. Installation will resume when you return."
        }

        return try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(context.packageName)
            val installer = context.packageManager.packageInstaller
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                FileInputStream(apk).use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                prefs.edit()
                    .putLong("updater_previous_version_code", installedVersionCode(context))
                    .putLong("updater_target_version_code", targetCode)
                    .putString("updater_target_version_name",
                        prefs.getString("updater_staged_version_name", "").orEmpty())
                    .putString("updater_phase", "INSTALL_CONFIRMATION_PENDING")
                    .putBoolean("updater_resume_state_preserved", true)
                    .putLong("updater_install_requested_time", System.currentTimeMillis())
                    .apply()

                val callbackIntent = Intent(context, HermesInstallStatusReceiver::class.java)
                    .setAction("org.hermes.bridge.UPDATE_INSTALL_STATUS")
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
            } finally {
                session.close()
            }
            "Android's installer is opening. Confirm the update there; Odin will verify the new version when it starts again."
        } catch (error: Exception) {
            prefs.edit().putString("updater_phase", "INSTALL_STAGING_FAILED").apply()
            "Could not start installation: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    fun resumeWaitingInstall(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("updater_phase", "") != "WAITING_UNKNOWN_SOURCES_PERMISSION") return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()) return null
        prefs.edit().putString("updater_phase", "DOWNLOADED_AND_VERIFIED").apply()
        return installDownloadedUpdate(context)
    }

    fun recoverAfterUpdate(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val phase = prefs.getString("updater_phase", "").orEmpty()
        if (phase.isBlank()) return "No update check has been requested. Use the explicit Update Odin action."
        val currentCode = installedVersionCode(context)
        val targetCode = prefs.getLong("updater_target_version_code", -1L)
        val targetName = prefs.getString("updater_target_version_name", "").orEmpty()

        if ((phase == "INSTALL_CONFIRMATION_PENDING" || phase == "INSTALL_SUCCESS_RESTARTING") &&
            targetCode > 0L) {
            if (currentCode >= targetCode) {
                val pendingAction = prefs.getString("pending_action_id", null)
                val message = "Update verified: Odin $targetName (version code $currentCode) is running. " +
                    "Saved Odin state remains in app storage." +
                    if (pendingAction != null) " A pending action ($pendingAction) was preserved for recovery." else
                    " The existing ChatGPT conversation is separate and remains open."
                prefs.edit()
                    .putString("updater_status", message)
                    .putString("updater_phase", "POST_UPDATE_VERIFIED")
                    .putLong("updater_completed_time", System.currentTimeMillis())
                    .putBoolean("updater_resume_state_preserved", true)
                    .apply()
                stagePostUpdateReport(prefs, message)
                return message
            }
            return "Installation has not completed. Current Odin version code: $currentCode."
        }
        if (phase == "POST_UPDATE_VERIFIED") {
            val message = "Last update verified. Odin state-preservation checkpoint is retained."
            prefs.edit().putString("updater_status", message).apply()
            return message
        }
        if (phase in setOf("INSTALL_DECLINED_OR_FAILED", "INSTALL_STAGING_FAILED",
                "INSTALL_CONFIRMATION_UNAVAILABLE")) {
            val detail = prefs.getString("updater_last_install_error", "").orEmpty()
            val message = "Update installation did not complete (phase: $phase)." +
                if (detail.isNotBlank()) " Android reported: $detail" else
                    " The previously installed Odin version remains available."
            stagePostUpdateReport(prefs, message)
            return message
        }
        return when (phase) {
            "DOWNLOADED_AND_VERIFIED" -> "A verified update is ready to install."
            "WAITING_UNKNOWN_SOURCES_PERMISSION" -> "Return after allowing Odin to install updates from this source."
            else -> "Updater state: $phase"
        }
    }

    internal fun stagePostUpdateReport(prefs: android.content.SharedPreferences, message: String) {
        if (prefs.getBoolean("updater_post_update_report_pending", false) ||
            prefs.getBoolean("updater_post_update_report_queued_once", false)) return
        val parentId = prefs.getString("updater_request_id", "odin-update").orEmpty()
            .ifBlank { "odin-update" }
        val reportId = parentId.take(48) + "_post"
        val report = "ODIN_RESULT id=$reportId tool=UPDATE_SELF_POST\n$message"
        prefs.edit()
            .putString("updater_post_update_report_id", reportId)
            .putString("updater_post_update_parent_id", parentId)
            .putString("updater_post_update_report_text", report)
            .putBoolean("updater_post_update_report_pending", true)
            .putBoolean("updater_post_update_report_queued_once", true)
            .apply()
    }

    fun hasDownloadedUpdate(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val file = File(prefs.getString("updater_staged_apk_path", "").orEmpty())
        return file.isFile &&
            prefs.getLong("updater_staged_version_code", -1L) > installedVersionCode(context)
    }

    /**
     * Reports only Odin's canonical app-private staged APK. This method never
     * downloads, deletes, installs, or reads a path supplied by preferences.
     */
    fun stagedUpdateDiagnostics(context: Context): String {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val staged = File(appContext.filesDir, APK_FILE)
        val recordedPath = prefs.getString("updater_staged_apk_path", null)
        val exists = staged.isFile

        var actualHash: String? = null
        var checksumError: String? = null
        var apkPackage: String? = null
        var apkVersionName: String? = null
        var apkVersionCode: Long? = null
        var metadataError: String? = null

        if (exists) {
            try {
                actualHash = sha256(staged)
            } catch (error: Exception) {
                checksumError = error.javaClass.simpleName
            }
            try {
                val archive = packageInfoFromArchive(appContext, staged)
                apkPackage = archive.packageName
                apkVersionName = archive.versionName
                apkVersionCode = packageVersionCode(archive)
            } catch (error: Exception) {
                metadataError = error.javaClass.simpleName
            }
        }

        return StagedUpdateDiagnostics.format(
            StagedUpdateSnapshot(
                recordedPathMatchesExpected = recordedPath?.takeIf { it.isNotBlank() }
                    ?.let { it == staged.absolutePath },
                fileExists = exists,
                fileSizeBytes = if (exists) staged.length() else null,
                storedVersionCode = prefs.getLong("updater_staged_version_code", -1L)
                    .takeIf { it > 0L },
                storedVersionName = prefs.getString("updater_staged_version_name", null),
                storedSha256 = prefs.getString("updater_staged_sha256", null),
                actualSha256 = actualHash,
                apkPackageName = apkPackage,
                apkVersionName = apkVersionName,
                apkVersionCode = apkVersionCode,
                checksumError = checksumError,
                metadataError = metadataError
            )
        )
    }

    private fun readHttpsText(address: String): String {
        val connection = openHttps(address)
        try {
            require(connection.responseCode == HttpsURLConnection.HTTP_OK) {
                "Release manifest returned HTTP ${connection.responseCode}."
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadHttps(address: String, destination: File) {
        val connection = openHttps(address)
        try {
            require(connection.responseCode == HttpsURLConnection.HTTP_OK) {
                "APK download returned HTTP ${connection.responseCode}."
            }
            connection.inputStream.use { input ->
                destination.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            require(destination.length() > 100_000L) { "Downloaded APK is unexpectedly small." }
        } finally {
            connection.disconnect()
        }
    }

    private fun openHttps(address: String): HttpsURLConnection {
        val connection = URL(address).openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 15_000
        connection.readTimeout = 45_000
        connection.setRequestProperty("User-Agent", "Odin-Updater")
        connection.connect()
        val finalUrl = connection.url
        val allowedHosts = setOf(
            "github.com", "api.github.com", "release-assets.githubusercontent.com",
            "objects.githubusercontent.com"
        )
        if (finalUrl.protocol != "https" || finalUrl.host !in allowedHosts) {
            connection.disconnect()
            throw IllegalArgumentException("Update server redirected to an untrusted host.")
        }
        return connection
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun packageInfoFromArchive(context: Context, file: File): PackageInfo {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath, PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }
        return requireNotNull(info) { "Downloaded file is not a readable Android APK." }
    }

    @Suppress("DEPRECATION")
    private fun installedVersionCode(context: Context): Long {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName, PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        return packageVersionCode(info)
    }

    private fun packageVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
}

class HermesInstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE
        )
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val prefs = context.getSharedPreferences(
            ChatGptAccessibilityService.PREFS_NAME, Context.MODE_PRIVATE
        )
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmation = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
                }
                if (confirmation != null) {
                    confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirmation)
                } else {
                    prefs.edit().putString("updater_phase", "INSTALL_CONFIRMATION_UNAVAILABLE").apply()
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                prefs.edit().putString("updater_phase", "INSTALL_SUCCESS_RESTARTING").apply()
            }
            else -> {
                prefs.edit()
                    .putString("updater_phase", "INSTALL_DECLINED_OR_FAILED")
                    .putString("updater_last_install_error", message.take(300))
                    .apply()
            }
        }
    }
}
