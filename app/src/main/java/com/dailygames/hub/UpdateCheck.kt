package com.dailygames.hub

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub for a newer release (the app isn't in an app store, so nothing else would tell the
 * user). Runs in the background on app open and, when enabled in Settings → About, every hour via
 * WorkManager, posting a phone notification when a newer release is available. One anonymous request
 * to GitHub's public API; nothing about the user is sent.
 */
object UpdateCheck {
    const val RELEASES_API = "https://api.github.com/repos/molamolaguy/Dailies/releases/latest"
    const val RELEASES_PAGE = "https://github.com/molamolaguy/Dailies/releases/latest"
    /** Only APKs attached to this repository's releases are ever downloaded. */
    const val ASSET_PREFIX = "https://github.com/molamolaguy/Dailies/releases/download/"

    /** Fixed notification id for update alerts (registered in NotificationIdsTest). */
    const val NOTIFICATION_ID = 0x0DA1EA
    const val EXTRA_OPEN_UPDATE = "open_update_version"

    internal const val PREFS = "dailies_update_check"
    internal const val KEY_HOURLY_ENABLED = "hourly_enabled"
    internal const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version"
    private const val WORK_NAME = "dailies_hourly_update_check"

    /** "v1.2.0" / "1.2" -> [1, 2, 0]; null if it isn't a plain version. */
    fun parse(version: String?): List<Int>? {
        val v = version?.trim()?.removePrefix("v")?.removePrefix("V")?.substringBefore('-')?.substringBefore('+') ?: return null
        if (v.isEmpty()) return null
        val parts = v.split('.')
        if (parts.size > 4 || parts.any { it.isEmpty() || it.length > 6 || !it.all(Char::isDigit) }) return null
        return parts.map { it.toInt() }
    }

    fun isNewer(latest: String?, current: String?): Boolean {
        val a = parse(latest) ?: return false
        val b = parse(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        val latestPre = hasPreReleaseTag(latest, ignoreDebug = false)
        val currentPre = hasPreReleaseTag(current, ignoreDebug = true)
        return !latestPre && currentPre
    }

    private fun hasPreReleaseTag(version: String?, ignoreDebug: Boolean): Boolean {
        var s = version?.trim()?.substringBefore('+') ?: return false
        if (ignoreDebug && s.endsWith("-debug", ignoreCase = true)) {
            s = s.dropLast("-debug".length)
        }
        return '-' in s
    }

    /** Result JSON for the hub: {ok, latest, current, newer, canInstall}. Drafts and pre-releases never count. */
    fun resultJson(body: String?, code: Int, current: String): String {
        val out = JSONObject().put("current", current)
        val release = if (code in 200..299) runCatching { JSONObject(body ?: "") }.getOrNull() else null
        if (release == null || release.optBoolean("draft") || release.optBoolean("prerelease")) {
            return out.put("ok", false).put("newer", false).toString()
        }
        val tag = release.optString("tag_name")
        return out.put("ok", parse(tag) != null).put("latest", tag.removePrefix("v").removePrefix("V")).put("newer", isNewer(tag, current))
            .put("canInstall", apkAsset(release) != null).toString()
    }

    /** The release's APK: (download URL, size in bytes), or null when it has none from this repository. */
    fun apkAsset(release: JSONObject): Pair<String, Long>? {
        val assets = release.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val url = a.optString("browser_download_url")
            if (!a.optString("name").endsWith(".apk", ignoreCase = true)) continue
            if (!url.startsWith(ASSET_PREFIX) || url.contains("..")) continue
            return url to a.optLong("size", -1L)
        }
        return null
    }

    /** The latest release's JSON (fetched fresh, so nothing the page says decides what is downloaded). */
    fun latestRelease(): JSONObject? {
        val r = SafeHttp.get(
            RELEASES_API,
            headers = mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "Dailies-Android"),
            maxBytes = 256 * 1024
        ) ?: return null
        if (r.code !in 200..299) return null
        val release = runCatching { JSONObject(r.body.toString(Charsets.UTF_8)) }.getOrNull() ?: return null
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
        return release
    }

    fun check(current: String): String {
        val r = SafeHttp.get(
            RELEASES_API,
            headers = mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "Dailies-Android"),
            maxBytes = 256 * 1024
        )
        return resultJson(r?.body?.toString(Charsets.UTF_8), r?.code ?: 0, current)
    }

    /** Pure title/body formatter for the phone notification when a new GitHub release is available. */
    fun formatUpdateNotification(latestVersion: String): Pair<String, String> {
        val clean = latestVersion.trim()
        return "Dailies $clean is available" to "Tap to open Dailies and install the update."
    }

    /**
     * Decides whether a background check result should post a phone notification. Hourly checks notify
     * once per release version so the phone isn't buzzed every hour for the same release; opening the
     * app ([forceNotify] = true) notifies whenever a newer version is out.
     */
    fun shouldNotifyForResult(
        ok: Boolean,
        newer: Boolean,
        latest: String,
        lastNotifiedVersion: String?,
        forceNotify: Boolean
    ): Boolean {
        val clean = latest.trim()
        if (!ok || !newer || clean.isEmpty()) return false
        return forceNotify || clean != (lastNotifiedVersion ?: "").trim()
    }

    fun hourlyEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HOURLY_ENABLED, false)

    fun setHourlyEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_HOURLY_ENABLED, on)
        }
        if (on) scheduleHourly(ctx) else cancelHourly(ctx)
    }

    fun scheduleHourlyIfEnabled(ctx: Context) {
        if (hourlyEnabled(ctx)) scheduleHourly(ctx) else cancelHourly(ctx)
    }

    private fun scheduleHourly(ctx: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    private fun cancelHourly(ctx: Context) {
        WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(WORK_NAME)
    }

    /** Posts a notification to the phone informing the user that [latestVersion] is out on GitHub. */
    fun postUpdateNotification(ctx: Context, latestVersion: String): Boolean {
        val cleanVer = latestVersion.trim()
        if (cleanVer.isEmpty()) return false
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false

        val (title, body) = formatUpdateNotification(cleanVer)
        val launch = Intent(ctx, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_UPDATE, cleanVer)
            putExtra(Notifier.EXTRA_TOKEN, Notifier.intentToken(ctx))
        }
        val pending = PendingIntent.getActivity(
            ctx,
            NOTIFICATION_ID,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(ctx, Notifier.updateChannelId(ctx))
            .setSmallIcon(R.drawable.ic_stat_dailes)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        val notification = Notifier.withAppIcon(ctx, builder).build()
        return try {
            nm.notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    /**
     * Checks GitHub on a background thread and posts a phone notification if a newer release is out.
     * Returns the enriched result JSON `{ok, latest, current, newer, canInstall, fromStartup, phoneNotified}`.
     */
    fun runBackgroundCheck(ctx: Context, current: String, fromStartup: Boolean): String {
        val rawJson = check(current)
        val parsed = runCatching { JSONObject(rawJson) }.getOrNull() ?: return rawJson
        val ok = parsed.optBoolean("ok")
        val newer = parsed.optBoolean("newer")
        val canInstall = parsed.optBoolean("canInstall", false)
        val latest = parsed.optString("latest").trim()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var phoneNotified = false
        if (ok && newer && latest.isNotEmpty()) {
            val lastNotified = prefs.getString(KEY_LAST_NOTIFIED_VERSION, "")
            // When checking on app open (fromStartup = true), the user is already in the app and
            // sees the Daily Hub update banner — only post a phone notification from background checks
            // once the release actually has an installable APK attached.
            if (!fromStartup && canInstall && shouldNotifyForResult(ok, newer, latest, lastNotified, forceNotify = false)) {
                phoneNotified = postUpdateNotification(ctx, latest)
                if (phoneNotified) {
                    prefs.edit { putString(KEY_LAST_NOTIFIED_VERSION, latest) }
                }
            }
        } else if (ok && !newer) {
            if (!prefs.getString(KEY_LAST_NOTIFIED_VERSION, "").isNullOrEmpty()) {
                prefs.edit { remove(KEY_LAST_NOTIFIED_VERSION) }
            }
            runCatching { NotificationManagerCompat.from(ctx).cancel(NOTIFICATION_ID) }
        }
        parsed.put("fromStartup", fromStartup)
        parsed.put("phoneNotified", phoneNotified)
        return parsed.toString()
    }
}

class UpdateCheckWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!UpdateCheck.hourlyEnabled(applicationContext)) return@withContext Result.success()
        val current = runCatching {
            applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName
        }.getOrNull().orEmpty()
        runCatching { UpdateCheck.runBackgroundCheck(applicationContext, current, fromStartup = false) }
        Result.success()
    }
}
