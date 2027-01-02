package com.guardianshield.child.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.provider.Settings
import com.guardianshield.child.services.VpnFilterService
import org.json.JSONArray
import org.json.JSONObject

/** Filtro de sites: guarda a escolha dos pais, liga/desliga o VpnFilterService e diz como ele está. */
object WebFilter {
    private const val PREFS = "guardian_web_filter"
    private const val KEY = "rules"
    private const val PRIVATE_DNS_MODE = "private_dns_mode"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** O que chegou do servidor. null = servidor antigo, que não manda o filtro: fica como está. */
    fun saveRemote(context: Context, json: JSONObject?) {
        if (json == null) return
        prefs(context).edit().putString(KEY, json.toString()).apply()
        apply(context)
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
        apply(context)
    }

    fun rules(context: Context): FilterRules {
        val json = try { JSONObject(prefs(context).getString(KEY, null) ?: return FilterRules.OFF) } catch (e: Exception) { return FilterRules.OFF }
        val domains = json.optJSONArray("blockedDomains") ?: JSONArray()
        return FilterRules(
            enabled = json.optBoolean("enabled", false),
            blockAdult = json.optBoolean("blockAdultContent", false),
            safeSearch = json.optBoolean("forceSafeSearch", false),
            youtubeRestricted = json.optBoolean("youtubeRestricted", false),
            blockedDomains = (0 until domains.length()).map { domains.optString(it).lowercase() }.filter { it.isNotEmpty() }.toSet()
        )
    }

    /** Falta alguém autorizar na tela do Android (uma vez só, ou de novo se foi desligado). */
    fun needsPermission(context: Context): Boolean = permissionIntent(context) != null

    fun permissionIntent(context: Context): Intent? = try {
        VpnService.prepare(context)
    } catch (e: Exception) {
        null
    }

    /** Deixa o filtro do jeito que as regras mandam. Pode chamar à vontade: sem mudança, não faz nada. */
    fun apply(context: Context) {
        val app = context.applicationContext
        val rules = rules(app)
        // Com "DNS particular" fixo o filtro não vê as perguntas e, pior, o Android deixaria o
        // celular sem internet. Sai da frente; os pais são avisados pelo status.
        if (!rules.active || privateDnsOverrides(app)) {
            VpnFilterService.stop(app)
            return
        }
        if (!needsPermission(app)) VpnFilterService.update(app)
    }

    /** O "DNS particular" com endereço fixo nas configurações do Android passa por cima do filtro. */
    private fun privateDnsOverrides(context: Context) =
        Settings.Global.getString(context.contentResolver, PRIVATE_DNS_MODE) == "hostname"

    /** Muda quando alguém mexe no "DNS particular"; ver o observador no ParentalAccessibilityService. */
    val privateDnsUri: Uri get() = Settings.Global.getUriFor(PRIVATE_DNS_MODE)

    /** O que é contado pro app dos pais (os mesmos nomes de WEB_FILTER_STATUSES no servidor). */
    fun status(context: Context): String = when {
        !rules(context).active -> "off"
        privateDnsOverrides(context) -> "private_dns"
        needsPermission(context) -> "needs_permission"
        !VpnFilterService.isRunning -> "error"
        else -> "active"
    }
}
