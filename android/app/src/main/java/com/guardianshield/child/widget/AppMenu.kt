package com.guardianshield.child.widget

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import com.guardianshield.child.R
import com.guardianshield.child.model.AppEntry
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.NetworkHelper
import com.guardianshield.child.util.Ui
import com.guardianshield.child.util.Ui.margins
import org.json.JSONObject

/**
 * Menu do toque longo (tela inicial e gaveta). É uma camada dentro da própria tela, não um
 * PopupWindow: assim o dedo que abriu o menu continua podendo arrastar o ícone, e um toque
 * fora só fecha o menu (sem abrir o app que está embaixo).
 */
class AppMenu(private val activity: Activity) {

    class Item(val icon: Int, val label: CharSequence, val danger: Boolean = false, val drawable: Drawable? = null, val run: () -> Unit)

    private var layer: FrameLayout? = null
    val isOpen get() = layer != null

    fun dismiss() {
        layer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        layer = null
    }

    /** Menu de um app: atalhos do próprio app, tela inicial, pedir liberação, desinstalar. */
    fun showForApp(anchor: View, app: AppEntry, inHome: Boolean, blocked: Boolean, onHomeChanged: () -> Unit) {
        val items = mutableListOf<Item>()
        if (blocked) items += Item(R.drawable.gp_unlock, "Pedir liberação aos pais") { askRelease(app) }
        else items += shortcuts(app.packageName)
        items += if (inHome) {
            Item(R.drawable.gp_minus, "Remover da tela inicial") { GuardianPrefs.unpin(activity, app.packageName); onHomeChanged() }
        } else {
            Item(R.drawable.gp_add, "Adicionar à tela inicial") {
                if (!GuardianPrefs.pinnedHomeApps(activity).contains(app.packageName)) GuardianPrefs.togglePinned(activity, app.packageName)
                Toast.makeText(activity, "${app.label} foi para a tela inicial.", Toast.LENGTH_SHORT).show()
                onHomeChanged()
            }
        }
        if (!isSystem(app.packageName)) items += Item(R.drawable.gp_trash, "Desinstalar", danger = true) { uninstall(app) }
        show(anchor, app.label, app.icon, items) { info(app, blocked) }
    }

    fun show(anchor: View, title: String, icon: Drawable?, items: List<Item>, onInfo: (() -> Unit)? = null) {
        dismiss()
        val c: Context = activity
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val card = Ui.column(c).apply {
            background = Ui.shape(c, Ui.col(Ui.MENU), 22)
            elevation = Ui.dp(c, 12).toFloat()
            setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6))
            isClickable = true
        }
        card.addView(Ui.row(c).apply {
            setPadding(Ui.dp(c, 10), Ui.dp(c, 8), Ui.dp(c, 6), Ui.dp(c, 10))
            if (icon != null) addView(ImageView(c).apply {
                setImageDrawable(icon.constantState?.newDrawable() ?: icon)
                layoutParams = Ui.lp(Ui.dp(c, 34), Ui.dp(c, 34))
            }.margins(c, right = 10))
            addView(Ui.text(c, title, 14.5f, bold = true).apply { layoutParams = Ui.lp(0, weight = 1f); maxLines = 2 })
            if (onInfo != null) addView(FrameLayout(c).apply {
                background = Ui.ripple(c, 0x14FFFFFF, 18)
                layoutParams = Ui.lp(Ui.dp(c, 36), Ui.dp(c, 36))
                contentDescription = "Informações do app"
                addView(Ui.icon(c, R.drawable.gp_info, Color.WHITE), FrameLayout.LayoutParams(Ui.dp(c, 20), Ui.dp(c, 20), android.view.Gravity.CENTER))
                setOnClickListener { dismiss(); onInfo() }
            })
        })
        card.addView(View(c).apply { setBackgroundColor(0x1CFFFFFF); layoutParams = Ui.lp(h = Ui.dp(c, 1)) }.margins(c, bottom = 4))
        items.forEach { item ->
            val color = if (item.danger) Ui.col("#FB7185") else Color.WHITE
            card.addView(Ui.row(c).apply {
                minimumHeight = Ui.dp(c, 46)
                setPadding(Ui.dp(c, 12), 0, Ui.dp(c, 12), 0)
                background = Ui.ripple(c, 0, 14)
                val image = if (item.drawable != null) ImageView(c).apply {
                    setImageDrawable(item.drawable)
                    layoutParams = Ui.lp(Ui.dp(c, 22), Ui.dp(c, 22))
                } else Ui.icon(c, item.icon, color)
                addView(image.margins(c, right = 14))
                addView(Ui.text(c, item.label, 14f, color).apply { maxLines = 1 })
                setOnClickListener { dismiss(); item.run() }
            })
        }

        val scrim = FrameLayout(c).apply {
            setBackgroundColor(0x59000000)
            setOnClickListener { dismiss() }
        }
        val width = Ui.dp(c, 244)
        card.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val height = card.measuredHeight
        val spot = Rect().also { anchor.getGlobalVisibleRect(it) }
        val rootSpot = Rect().also { root.getGlobalVisibleRect(it) }
        spot.offset(-rootSpot.left, -rootSpot.top)
        val margin = Ui.dp(c, 10)
        val above = spot.top - height - margin
        val top = if (above > Ui.dp(c, 36)) above else minOf(spot.bottom + margin, root.height - height - margin)
        val left = (spot.centerX() - width / 2).coerceIn(margin, maxOf(margin, root.width - width - margin))
        scrim.addView(card, FrameLayout.LayoutParams(width, Ui.WRAP).apply { leftMargin = left; topMargin = maxOf(margin, top) })
        root.addView(scrim, ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH))
        layer = scrim
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        card.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
    }

    /** Atalhos que o app publica (ex.: "Nova guia"). O Android só entrega à tela inicial padrão. */
    private fun shortcuts(packageName: String): List<Item> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return emptyList()
        return try {
            val launcher = activity.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            if (!launcher.hasShortcutHostPermission()) return emptyList()
            val query = LauncherApps.ShortcutQuery().setPackage(packageName).setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC
            )
            launcher.getShortcuts(query, Process.myUserHandle()).orEmpty().filter { it.isEnabled }.take(3).map { shortcut ->
                Item(R.drawable.gp_add, shortcut.shortLabel ?: "Atalho",
                    drawable = launcher.getShortcutIconDrawable(shortcut, activity.resources.displayMetrics.densityDpi)) {
                    try {
                        launcher.startShortcut(shortcut, null, null)
                    } catch (e: Exception) {
                        Toast.makeText(activity, "Não foi possível abrir o atalho.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun isSystem(packageName: String): Boolean = try {
        activity.packageManager.getApplicationInfo(packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
    } catch (e: Exception) {
        true
    }

    private fun info(app: AppEntry, blocked: Boolean) {
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(app.label)
            .setIcon(app.icon.constantState?.newDrawable() ?: app.icon)
            .setMessage(
                "Situação: ${if (blocked) "bloqueado pelos pais" else "liberado"}\n" +
                    "Tipo: ${if (isSystem(app.packageName)) "app do sistema" else "instalado"}"
            )
            .setPositiveButton("Fechar", null)
            .setNeutralButton("Abrir nas Configurações") { _, _ ->
                try {
                    activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")))
                } catch (e: Exception) {
                    Toast.makeText(activity, "Não foi possível abrir.", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun uninstall(app: AppEntry) {
        try {
            activity.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")))
        } catch (e: Exception) {
            Toast.makeText(activity, "Não foi possível desinstalar ${app.label}.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun askRelease(app: AppEntry) {
        val context = activity.applicationContext
        Thread {
            val ok = try {
                val body = JSONObject().put("appPackage", app.packageName).put("appName", app.label)
                NetworkHelper.postJson(context, "/api/device/request-extra-time", body.toString())
            } catch (e: Exception) {
                false
            }
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, if (ok) "Pedido enviado aos seus pais." else "Sem conexão. Tente de novo.", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }
}
