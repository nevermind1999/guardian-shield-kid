package com.guardianshield.child.util

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import com.guardianshield.child.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * Checagem de versão nova do app: compara a última release publicada no GitHub (o nome da
 * tag, ex. "2.1") com o versionName deste APK. Só avisa quando a release é MAIS NOVA — um
 * APK recém-instalado de uma branch, ou mais novo que a última release, não mostra aviso.
 * O APK é baixado do próprio asset da release pelo DownloadManager do Android — ver
 * PainelActivity. Pra publicar uma versão: subir o versionName e criar uma release com
 * essa tag e o .apk anexado.
 */
object AppUpdater {
    private const val GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/nevermind1999/guardian-shield-kid/releases/latest"
    private const val KEY_DISMISSED_VERSION = "dismissedUpdateVersion"

    data class Update(val version: String, val notes: String, val apkUrl: String)

    /** Bloqueante (rede) — chamar fora da main thread. null = nada novo (ou sem rede). */
    fun check(context: Context): Update? {
        return try {
            val connection = URL(GITHUB_LATEST_RELEASE_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 6_000
            connection.readTimeout = 6_000
            connection.setRequestProperty("Accept", "application/vnd.github.v3+json")
            if (connection.responseCode != 200) return null
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            connection.disconnect()
            val version = json.optString("tag_name").trim().removePrefix("v").removePrefix("V")
            if (!isNewer(version, BuildConfig.VERSION_NAME)) return null
            if (GuardianPrefs.of(context).getString(KEY_DISMISSED_VERSION, null) == version) return null
            val assets = json.optJSONArray("assets") ?: return null
            val apkUrl = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") }
                ?.optString("browser_download_url")?.takeIf { it.isNotEmpty() } ?: return null
            val notes = json.optString("body").lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?: "Melhorias e correções."
            Update(version, notes, apkUrl)
        } catch (e: Exception) {
            null
        }
    }

    /** "2.10" > "2.9" > "2.0.1" > "2.0"; texto que não é número conta como 0. */
    internal fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.trim().toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.trim().toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun dismiss(context: Context, version: String) {
        GuardianPrefs.of(context).edit().putString(KEY_DISMISSED_VERSION, version).apply()
    }

    // O download fica anotado: se o app for fechado ou o Android pedir a permissão de
    // instalação no meio do caminho, dá pra continuar de onde parou.
    private const val KEY_DOWNLOAD_ID = "updateDownloadId"
    private const val KEY_DOWNLOAD_VERSION = "updateDownloadVersion"
    private const val KEY_INSTALL_PENDING = "updateInstallPending"

    enum class State { NONE, DOWNLOADING, READY }

    private fun manager(context: Context) = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    fun downloadId(context: Context): Long = GuardianPrefs.of(context).getLong(KEY_DOWNLOAD_ID, -1L)

    /** Situação do download da versão [version]. */
    fun state(context: Context, version: String): State {
        val id = downloadId(context)
        if (id == -1L || GuardianPrefs.of(context).getString(KEY_DOWNLOAD_VERSION, null) != version) return State.NONE
        val status = manager(context).query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) else null
        }
        return when (status) {
            DownloadManager.STATUS_SUCCESSFUL -> if (downloadedApk(context) != null) State.READY else State.NONE
            DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> State.DOWNLOADING
            else -> State.NONE
        }
    }

    fun downloadedApk(context: Context): Uri? = manager(context).getUriForDownloadedFile(downloadId(context))

    var Context.installPending: Boolean
        get() = GuardianPrefs.of(this).getBoolean(KEY_INSTALL_PENDING, false)
        set(value) { GuardianPrefs.of(this).edit().putBoolean(KEY_INSTALL_PENDING, value).apply() }

    /** Começa o download (com a notificação de progresso do próprio Android). */
    fun startDownload(context: Context, update: Update) {
        val dm = manager(context)
        if (downloadId(context) != -1L) dm.remove(downloadId(context))
        val request = DownloadManager.Request(Uri.parse(update.apkUrl))
            .setTitle("GuardianShield")
            .setDescription("Baixando atualização…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, "GuardianShield-Filho-atualizacao.apk")
            .setMimeType("application/vnd.android.package-archive")
        GuardianPrefs.of(context).edit()
            .putLong(KEY_DOWNLOAD_ID, dm.enqueue(request))
            .putString(KEY_DOWNLOAD_VERSION, update.version)
            .apply()
    }
}
