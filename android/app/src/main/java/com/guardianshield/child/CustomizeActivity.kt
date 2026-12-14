package com.guardianshield.child

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.guardianshield.child.util.AppRepository
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.Ui
import com.guardianshield.child.util.Ui.margins

/** Personalizar a tela inicial: prévia ao vivo, grade, ícones, cor e papel de parede. */
class CustomizeActivity : AppCompatActivity() {

    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView

    private val cropVideo = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { render() }
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // Alguns provedores não dão permissão persistente; segue mesmo assim.
            }
            crop(uri.toString())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Ui.col(Ui.BG)
        window.navigationBarColor = Ui.col(Ui.BG)
        content = Ui.column(this).apply { setPadding(Ui.dp(context, 16), Ui.dp(context, 10), Ui.dp(context, 16), Ui.dp(context, 24)) }
        scroll = ScrollView(this).apply {
            setBackgroundColor(Ui.col(Ui.BG))
            fitsSystemWindows = true
            addView(content)
        }
        setContentView(scroll)
        render()
    }

    private fun crop(uri: String) =
        cropVideo.launch(Intent(this, VideoCropActivity::class.java).putExtra(VideoCropActivity.EXTRA_VIDEO_URI, uri))

    private fun card() = Ui.column(this).apply { background = Ui.shape(context, Ui.col(Ui.CARD), 20) }

    private fun label(value: String) =
        content.addView(Ui.text(this, value, 13f, Ui.col(Ui.MUTED), bold = true).margins(this, 4, 18, 4, 8))

    private fun render() {
        content.removeAllViews()
        content.addView(Ui.row(this).apply {
            addView(FrameLayout(context).apply {
                background = Ui.ripple(context, 0x14FFFFFF, 21)
                contentDescription = "Voltar"
                layoutParams = Ui.lp(Ui.dp(context, 42), Ui.dp(context, 42))
                addView(Ui.icon(context, R.drawable.gp_back, Color.WHITE, 22),
                    FrameLayout.LayoutParams(Ui.dp(context, 22), Ui.dp(context, 22), Gravity.CENTER))
                setOnClickListener { finish() }
            }.margins(context, right = 12))
            addView(Ui.column(context).apply {
                layoutParams = Ui.lp(0, weight = 1f)
                addView(Ui.text(context, "Personalizar", 19f, bold = true))
                addView(Ui.text(context, "As mudanças valem na hora", 12.5f, Ui.col(Ui.MUTED)))
            })
        })
        preview()

        label("Colunas da grade")
        segments(GuardianPrefs.GRID_COLUMN_OPTIONS.map { it.toString() to it }, GuardianPrefs.homeGridColumns(this)) {
            GuardianPrefs.setHomeGridColumns(this, it)
        }
        label("Tamanho dos ícones")
        segments(listOf("Pequeno" to 48, "Médio" to 56, "Grande" to 64), GuardianPrefs.iconSizeDp(this)) {
            GuardianPrefs.setIconSizeDp(this, it)
        }
        label("Cor de destaque")
        colors()

        label("Aparência")
        content.addView(card().apply {
            addView(Switch(context).apply {
                text = "Mostrar nomes dos apps"
                textSize = 14.5f
                setTextColor(Color.WHITE)
                minHeight = Ui.dp(context, 58)
                setPadding(Ui.dp(context, 16), 0, Ui.dp(context, 14), 0)
                isChecked = GuardianPrefs.showAppNames(context)
                setOnCheckedChangeListener { _, checked ->
                    GuardianPrefs.setShowAppNames(context, checked)
                    scroll.post { rerender() }
                }
            })
        })

        label("Papel de parede")
        val video = GuardianPrefs.videoWallpaperUri(this)
        content.addView(card().apply {
            addView(Ui.option(context, R.drawable.gp_brush, "Escolher foto", "Papel de parede do aparelho", bg = 0, stroke = 0) {
                try {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), "Papel de parede"))
                } catch (e: Exception) {
                    Toast.makeText(context, "Não foi possível abrir.", Toast.LENGTH_SHORT).show()
                }
            })
            addView(Ui.option(context, R.drawable.gp_video, "Escolher vídeo",
                if (video != null) "Vídeo ativado" else "Toca só na tela inicial, sem som", bg = 0, stroke = 0) {
                pickVideo.launch(arrayOf("video/*"))
            })
            if (video != null) {
                addView(Ui.option(context, R.drawable.gp_edit, "Ajustar enquadramento", null, bg = 0, stroke = 0) { crop(video) })
                addView(Ui.option(context, R.drawable.gp_trash, "Remover vídeo", null, bg = 0, stroke = 0) {
                    GuardianPrefs.setVideoWallpaperUri(context, null)
                    rerender()
                })
            }
        })
    }

    /** Redesenha sem perder a posição da rolagem. */
    private fun rerender() {
        val y = scroll.scrollY
        render()
        scroll.post { scroll.scrollTo(0, y) }
    }

    private fun preview() {
        val columns = GuardianPrefs.homeGridColumns(this)
        val box = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Ui.col("#3F3A52"), Ui.col("#1C1917")))
                .apply { cornerRadius = Ui.dp(context, 22).toFloat() }
            layoutParams = Ui.lp(h = Ui.dp(context, 150))
        }
        val icons = Ui.row(this).apply { gravity = Gravity.CENTER }
        val size = GuardianPrefs.iconSizeDp(this) * 36 / 56
        val pinned = GuardianPrefs.pinnedHomeApps(this)
        val apps = AppRepository.cachedIfFresh(this).orEmpty().associateBy { it.packageName }
        pinned.mapNotNull { apps[it] }.take(columns).forEach { app ->
            icons.addView(Ui.column(this).apply {
                gravity = Gravity.CENTER
                layoutParams = Ui.lp(0, weight = 1f)
                addView(ImageView(context).apply {
                    setImageDrawable(app.icon.constantState?.newDrawable() ?: app.icon)
                    layoutParams = Ui.lp(Ui.dp(context, size), Ui.dp(context, size))
                })
                if (GuardianPrefs.showAppNames(context)) addView(Ui.text(context, app.label, 9f, center = true).apply { maxLines = 1 })
            })
        }
        box.addView(icons, FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM).apply { bottomMargin = Ui.dp(this@CustomizeActivity, 16) })
        content.addView(box.margins(this, top = 14))
    }

    private fun segments(options: List<Pair<String, Int>>, selected: Int, onPick: (Int) -> Unit) {
        content.addView(Ui.row(this).apply {
            background = Ui.shape(context, 0x0FFFFFFF, 22)
            setPadding(Ui.dp(context, 4), Ui.dp(context, 4), Ui.dp(context, 4), Ui.dp(context, 4))
            options.forEach { (name, value) ->
                val on = value == selected
                addView(Ui.text(context, name, 14f, if (on) Color.WHITE else Ui.col(Ui.MUTED), bold = on, center = true).apply {
                    background = Ui.ripple(context, if (on) Ui.accent(context) else 0, 18)
                    layoutParams = Ui.lp(0, Ui.dp(context, 38), 1f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onPick(value); rerender() }
                })
            }
        })
    }

    private fun colors() {
        val current = Ui.accent(this)
        content.addView(card().apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(Ui.dp(context, 10), Ui.dp(context, 14), Ui.dp(context, 10), Ui.dp(context, 14))
            GuardianPrefs.THEME_PRESETS.forEach { (start, end) ->
                val color = Ui.col(start)
                addView(FrameLayout(context).apply {
                    layoutParams = Ui.lp(0, Ui.dp(context, 36), 1f)
                    contentDescription = "Cor $start"
                    addView(View(context).apply {
                        background = Ui.shape(context, color, 16, if (color == current) Color.WHITE else 0, 2)
                    }, FrameLayout.LayoutParams(Ui.dp(context, 30), Ui.dp(context, 30), Gravity.CENTER))
                    if (color == current) addView(Ui.icon(context, R.drawable.gp_check, Color.WHITE, 16),
                        FrameLayout.LayoutParams(Ui.dp(context, 16), Ui.dp(context, 16), Gravity.CENTER))
                    setOnClickListener {
                        GuardianPrefs.setThemeColors(context, start, end)
                        rerender()
                    }
                })
            }
        })
    }
}
