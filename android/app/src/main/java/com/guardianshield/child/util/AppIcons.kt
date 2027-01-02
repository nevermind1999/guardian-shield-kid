package com.guardianshield.child.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Base64
import com.guardianshield.child.model.AppEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/** Manda a lista de apps e, só quando o servidor ainda não tem, o desenho de cada ícone. */
object AppIcons {
    private const val SIZE = 128
    private const val PER_REQUEST = 20

    /** Bloqueante: chamar fora da thread principal. */
    fun sendApps(context: Context) {
        val apps = AppRepository.loadLaunchableApps(context)
        val versions = apps.associate { it.packageName to updatedAt(context, it.packageName) }
        val list = JSONArray()
        apps.forEach {
            list.put(
                JSONObject().put("package", it.packageName).put("name", it.label).put("category", it.category)
                    .put("iconVersion", versions[it.packageName])
            )
        }
        val response = NetworkHelper.postJsonResponse(context, "/api/device/apps-sync", JSONObject().put("installedApps", list).toString())
        if (response?.first != 200) return
        val missing = try { JSONObject(response.second).optJSONArray("missingIcons") } catch (e: Exception) { null } ?: return
        val wanted = (0 until missing.length()).map { missing.optString(it) }.toSet()
        apps.filter { it.packageName in wanted }.chunked(PER_REQUEST).forEach { part ->
            val icons = JSONArray()
            part.forEach { app ->
                val data = encode(app) ?: return@forEach
                icons.put(JSONObject().put("package", app.packageName).put("version", versions[app.packageName]).put("data", data))
            }
            if (!NetworkHelper.postJson(context, "/api/device/app-icons", JSONObject().put("icons", icons).toString())) return
        }
    }

    private fun updatedAt(context: Context, packageName: String): Long = try {
        context.packageManager.getPackageInfo(packageName, 0).lastUpdateTime
    } catch (e: Exception) {
        0L
    }

    @Suppress("DEPRECATION") // WEBP_LOSSY só existe a partir do Android 11
    private fun encode(app: AppEntry): String? = try {
        // Cópia própria: o ícone em cache é desenhado pela Home ao mesmo tempo, em outra thread.
        val icon = app.icon.constantState?.newDrawable()?.mutate() ?: app.icon
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, SIZE, SIZE)
        icon.draw(Canvas(bitmap))
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.WEBP, 85, out)
        bitmap.recycle()
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }
}
