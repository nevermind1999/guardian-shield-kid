package com.guardianshield.child.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.guardianshield.child.LauncherHomeActivity
import com.guardianshield.child.R
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.NetworkHelper
import com.guardianshield.child.util.QuizPrefs
import com.guardianshield.child.util.Ui
import com.guardianshield.child.util.Ui.margins
import com.guardianshield.child.widget.MascotView
import com.guardianshield.child.widget.PatternView
import com.guardianshield.child.widget.blockClip
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Tela de bloqueio em tela cheia (Pausa Geral / horário / tarefas / tempo esgotado / app
 * bloqueado). Os itens ficam direto sobre o fundo; "Desbloquear celular" leva às opções:
 * PIN ou padrão do responsável, pedir tempo aos pais ou responder o quiz. Todo tempo
 * liberado aqui é tempo de uso (só conta com a tela ligada).
 */
class LockOverlayService : Service() {

    companion object {
        /** Lido pelo ParentalAccessibilityService pra não mandar mostrar/esconder à toa. */
        @Volatile
        var showing = false
            private set

        /** Aberta pelos botões da Home (modo "na tela inicial"): fecha em vez de voltar ao início. */
        @Volatile
        var manual = false
            private set

        /** Abre direto uma das opções de desbloqueio por cima da Home. */
        fun open(context: Context, option: String) {
            context.startService(Intent(context, LockOverlayService::class.java).setAction("OPEN").putExtra("option", option))
        }

        // Tempo pra abrir a câmera do sistema, tirar a foto e voltar sem ser barrado.
        const val TASK_SUBMISSION_WINDOW_MS = 3 * 60 * 1000L
        private const val CONTENT_WIDTH_DP = 340
    }

    private enum class Page { MAIN, OPTIONS, PIN, PATTERN, DURATION, REQUEST, QUIZ, FREED }

    private class Info(val title: String, val message: String, val canUnlock: Boolean, val showTasks: Boolean, val icon: String)

    private var windowManager: WindowManager? = null
    private var overlay: View? = null
    private lateinit var middle: LinearLayout
    private lateinit var foot: LinearLayout
    private var info: Info? = null
    private var page = Page.MAIN

    private var pin = ""
    private var error = ""
    private var requestMinutes = 15
    private var requestSending = false
    private var requestSent = false
    private var freedText = ""
    private var question: QuizPrefs.Question? = null
    private val handler = Handler(Looper.getMainLooper())

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioListener = AudioManager.OnAudioFocusChangeListener { }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "OPEN" -> openOption(intent.getStringExtra("option") ?: "PIN")
            "SHOW_OVERLAY" -> show(
                Info(
                    intent.getStringExtra("title") ?: "DISPOSITIVO BLOQUEADO",
                    intent.getStringExtra("message") ?: "Fale com seus pais para liberar o uso.",
                    intent.getBooleanExtra("allowPinUnlock", false),
                    intent.getBooleanExtra("allowTaskSubmission", false),
                    intent.getStringExtra("iconType") ?: "lock"
                )
            )
            "HIDE_OVERLAY" -> hide()
        }
        return START_STICKY
    }

    // --- Janela ---

    private fun openOption(option: String) {
        val label = GuardianPrefs.currentGlobalBlockLabel(this) ?: return
        show(Info(label, "", canUnlock = true, showTasks = false, icon = "lock"))
        if (overlay == null) return
        manual = true
        if (option == "QUIZ") startQuiz() else go(Page.valueOf(option))
    }

    private fun show(newInfo: Info) {
        // A tela cheia tomou o lugar de uma folha aberta pelos botões da Home.
        if (manual) {
            manual = false
            page = Page.MAIN
        }
        val old = info
        info = newInfo
        if (overlay != null) {
            // Mudou o motivo (ex.: de "app bloqueado" pra "tempo esgotado"): volta ao começo.
            if (old == null || old.canUnlock != newInfo.canUnlock || old.icon != newInfo.icon) page = Page.MAIN
            if (page == Page.MAIN) render()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.e("GuardianShield", "Sem permissão de sobreposição: não dá pra mostrar o bloqueio.")
            return
        }
        page = Page.MAIN
        try {
            val manager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val root = object : FrameLayout(this) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP) back()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }
            root.background = background()
            root.isClickable = true

            val column = Ui.column(this).apply { gravity = Gravity.CENTER_HORIZONTAL }
            middle = Ui.column(this).apply {
                gravity = Gravity.CENTER
                layoutParams = Ui.lp(h = 0, weight = 1f)
            }
            foot = Ui.column(this)
            column.addView(middle.apply { layoutParams = Ui.lp(h = Ui.WRAP, weight = 1f) })
            column.addView(foot)
            val scroll = ScrollView(this).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                addView(column)
            }
            val width = minOf(resources.displayMetrics.widthPixels - Ui.dp(this, 48), Ui.dp(this, CONTENT_WIDTH_DP))
            root.addView(scroll, FrameLayout.LayoutParams(width, Ui.MATCH, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = Ui.dp(this@LockOverlayService, 40)
                bottomMargin = Ui.dp(this@LockOverlayService, 56)
            })

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            }
            @Suppress("DEPRECATION")
            val params = WindowManager.LayoutParams(
                Ui.MATCH, Ui.MATCH, type,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_FULLSCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
            )
            // PAN em vez de RESIZE: em janela direta do WindowManager o resize falha em alguns aparelhos.
            @Suppress("DEPRECATION")
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) params.fitInsetsTypes = 0

            manager.addView(root, params)
            windowManager = manager
            overlay = root
            showing = true
            render()
            stealAudioFocus()
        } catch (e: Exception) {
            Log.e("GuardianShield", "Falha ao mostrar o bloqueio", e)
        }
    }

    private fun background() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(blend(Ui.accent(this), Ui.col(Ui.BG), 0.42f), blend(Ui.accent(this), Ui.col(Ui.BG), 0.14f), Ui.col(Ui.BG), Ui.col(Ui.BG))
    )

    private fun blend(a: Int, b: Int, ratio: Float): Int {
        fun mix(x: Int, y: Int) = (x * ratio + y * (1 - ratio)).toInt()
        return Color.rgb(mix(Color.red(a), Color.red(b)), mix(Color.green(a), Color.green(b)), mix(Color.blue(a), Color.blue(b)))
    }

    private fun hide() {
        val view = overlay ?: return
        try {
            windowManager?.removeView(view)
        } catch (e: Exception) {
            Log.w("GuardianShield", "Falha ao remover o bloqueio", e)
        } finally {
            handler.removeCallbacksAndMessages(null)
            overlay = null
            mascotView = null
            showing = false
            manual = false
            page = Page.MAIN
            requestSending = false
            requestSent = false
            releaseAudioFocus()
        }
    }

    override fun onDestroy() {
        hide()
        super.onDestroy()
    }

    // --- Navegação ---

    private fun go(target: Page) {
        if (manual && (target == Page.MAIN || target == Page.OPTIONS)) return hide()
        page = target
        pin = ""
        error = ""
        overlay?.let { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0) }
        render()
    }

    private fun back() {
        when (page) {
            Page.MAIN, Page.FREED -> {}
            Page.OPTIONS -> go(Page.MAIN)
            else -> go(Page.OPTIONS)
        }
    }

    private fun render() {
        if (overlay == null) return
        val data = info ?: return
        handler.removeCallbacksAndMessages(null)
        middle.removeAllViews()
        foot.removeAllViews()
        when (page) {
            Page.MAIN -> main(data)
            Page.OPTIONS -> options()
            Page.PIN -> pinPage()
            Page.PATTERN -> patternPage()
            Page.DURATION -> durationPage()
            Page.REQUEST -> requestPage()
            Page.QUIZ -> quizPage()
            Page.FREED -> freedPage()
        }
    }

    // --- Peças ---

    private fun add(view: View, top: Int = 12) = middle.addView(view.margins(this, top = if (middle.childCount == 0) 0 else top))
    private fun heading(value: String) = add(Ui.text(this, value, 25f, bold = true, center = true))
    private fun sub(value: String, color: Int = Ui.col(Ui.MUTED)) = add(Ui.text(this, value, 14.5f, color, center = true), 9)
    private fun link(label: String, to: Page) =
        foot.addView(Ui.button(this, if (manual && to == Page.OPTIONS) "Fechar" else label, bg = 0, stroke = 0, color = Ui.col(Ui.MUTED)) { go(to) })

    private fun badge(res: Int) = add(FrameLayout(this).apply {
        background = Ui.shape(context, 0x14FFFFFF, 28, 0x24FFFFFF)
        layoutParams = Ui.lp(Ui.dp(context, 88), Ui.dp(context, 88))
        addView(Ui.icon(context, res, Ui.accent(context)), FrameLayout.LayoutParams(Ui.dp(context, 40), Ui.dp(context, 40), Gravity.CENTER))
    }, 0)

    // Reaproveitado: a tela se redesenha a cada sincronização e a animação não pode recomeçar.
    private var mascotView: MascotView? = null

    private fun mascot(clip: MascotView.Clip, size: Int) {
        val view = mascotView ?: MascotView(this).also { mascotView = it }
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.show(clip)
        view.layoutParams = Ui.lp(Ui.dp(this, size), Ui.dp(this, size))
        add(view, 0)
    }

    // --- Tela principal ---

    private fun main(data: Info) {
        val clip = when (data.icon) {
            "blocked" -> MascotView.Clip.PAUSA
            "settings" -> MascotView.Clip.PROTEGENDO
            else -> blockClip(this)
        }
        if (clip == null) badge(R.drawable.gp_camera) else mascot(clip, 170)
        val title = data.title.dropWhile { !it.isLetterOrDigit() }
        val kind = if (data.icon == "blocked") "Aplicativo bloqueado" else "Dispositivo bloqueado"
        // Sem repetir em cima o que o título já diz.
        if (!title.contains("bloqueado", ignoreCase = true)) {
            add(Ui.text(this, kind, 13f, blend(Ui.accent(this), Color.WHITE, 0.55f), center = true), 16)
        }
        heading(title)
        sub(data.message)
        if (data.showTasks) tasks()
        if (data.canUnlock) alwaysAvailable()
        if (requestSent) sub("Pedido enviado. Aguardando seus pais.", Ui.col("#34D399"))

        if (data.canUnlock) {
            foot.addView(Ui.button(this, "Desbloquear celular", R.drawable.gp_unlock, bg = Ui.accent(this), stroke = 0) { go(Page.OPTIONS) })
        }
        GuardianPrefs.emergencyPhone(this)?.let { phone ->
            foot.addView(Ui.button(this, "Ligar para emergência", R.drawable.gp_phone, bg = Ui.col(Ui.DANGER), stroke = 0) {
                call(phone)
            }.margins(this, top = 10))
        }
    }

    private fun tasks() {
        GuardianPrefs.parsedTodayTasks(this).forEach { task ->
            val open = task.status == "pending" || task.status == "rejected"
            val status = when {
                task.status == "approved" -> "Aprovada"
                task.status == "submitted" -> "Aguardando aprovação"
                task.status == "rejected" -> "Recusada. Toque para enviar outra foto"
                else -> "Toque para enviar a foto"
            }
            val reward = Ui.text(this, "+${task.rewardMinutes} min", 13f, Ui.col(Ui.MUTED)).apply { layoutParams = Ui.lp(Ui.WRAP) }
            add(Ui.option(this, if (open) R.drawable.gp_camera else R.drawable.gp_time, task.title, status,
                trailing = reward, onClick = if (open) ({ takePhoto(task.id) }) else null), 10)
        }
    }

    private fun takePhoto(taskId: String) {
        GuardianPrefs.setTaskSubmissionAllowedUntil(this, System.currentTimeMillis() + TASK_SUBMISSION_WINDOW_MS)
        hide()
        startActivity(Intent(this, LauncherHomeActivity::class.java)
            .putExtra("openTaskCameraForId", taskId)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    /** Sem isto um app "sempre disponível" não teria como ser alcançado: o bloqueio cobre a Home. */
    private fun alwaysAvailable() {
        val pm = packageManager
        val icons = Ui.row(this).apply { layoutParams = Ui.lp(Ui.WRAP) }
        GuardianPrefs.alwaysAvailablePackages(this).forEach { pkg ->
            try {
                val app = pm.getApplicationInfo(pkg, 0)
                icons.addView(Ui.column(this).apply {
                    gravity = Gravity.CENTER
                    layoutParams = Ui.lp(Ui.dp(context, 66))
                    addView(android.widget.ImageView(context).apply {
                        setImageDrawable(pm.getApplicationIcon(app))
                        layoutParams = Ui.lp(Ui.dp(context, 48), Ui.dp(context, 48))
                    })
                    addView(Ui.text(context, pm.getApplicationLabel(app), 11f, center = true).apply { maxLines = 1 })
                    setOnClickListener { open(pkg) }
                })
            } catch (e: PackageManager.NameNotFoundException) {
                // desinstalado desde a última sincronização
            }
        }
        if (icons.childCount == 0) return
        sub("Sempre disponíveis")
        add(HorizontalScrollView(this).apply {
            layoutParams = Ui.lp(Ui.WRAP)
            addView(icons)
        }, 8)
    }

    private fun open(pkg: String) {
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch == null) {
            Toast.makeText(this, "Não foi possível abrir o aplicativo.", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        hide()
    }

    private fun call(phone: String) {
        try {
            GuardianPrefs.allowEmergencyCall(this)
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            hide()
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir o discador.", Toast.LENGTH_SHORT).show()
        }
    }

    // --- Opções de desbloqueio ---

    private fun options() {
        heading("Desbloquear celular")
        sub("Escolha como quer continuar.")
        if (GuardianPrefs.hasUnlockPinConfigured(this)) {
            add(Ui.option(this, R.drawable.gp_key, "PIN do responsável", "Um adulto digita os números") { go(Page.PIN) }, 18)
        }
        if (GuardianPrefs.hasUnlockPatternConfigured(this)) {
            add(Ui.option(this, R.drawable.gp_pattern, "Padrão do responsável", "Um adulto desenha o padrão") { go(Page.PATTERN) })
        }
        add(Ui.option(this, R.drawable.gp_time, "Solicitar tempo aos pais", "Eles recebem o pedido no celular") { go(Page.REQUEST) })
        if (QuizPrefs.enabled(this) && GuardianPrefs.isTimeTheOnlyBlock(this) && QuizPrefs.loadQuestions(this).isNotEmpty()) {
            val wait = QuizPrefs.cooldownRemainingSeconds(this)
            val (text, action) = when {
                QuizPrefs.capRemaining(this) <= 0 -> "Você já ganhou o máximo de hoje" to null
                wait > 0 -> "Disponível em ${(wait + 59) / 60} min" to null
                else -> "Acerte e ganhe tempo de uso" to { startQuiz() }
            }
            add(Ui.option(this, R.drawable.gp_quiz, "Responder quiz", text, onClick = action))
        }
        link("Voltar", Page.MAIN)
    }

    // --- PIN e padrão ---

    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun pinPage() {
        heading("PIN do responsável")
        val dots = Ui.row(this).apply { gravity = Gravity.CENTER }
        fun paintDots() {
            dots.removeAllViews()
            repeat(maxOf(4, pin.length)) { i ->
                dots.addView(View(this).apply {
                    background = Ui.shape(context, if (i < pin.length) Ui.accent(context) else 0, 9,
                        if (i < pin.length) Ui.accent(context) else Ui.col("#78716C"), 2)
                    layoutParams = Ui.lp(Ui.dp(context, 14), Ui.dp(context, 14))
                }.margins(this, left = 7, right = 7))
            }
        }
        val message = Ui.text(this, error, 13f, Ui.col("#FB7185"), center = true)
        paintDots()
        add(dots, 18)
        add(message, 8)

        fun submit() {
            if (sha256(pin) == GuardianPrefs.unlockPinHash(this)) return go(Page.DURATION)
            pin = ""
            message.text = "PIN incorreto"
            paintDots()
        }
        // O PIN pode ter de 4 a 8 dígitos e o aparelho só conhece o hash: confere a cada tecla.
        fun press(key: String) {
            message.text = ""
            when (key) {
                "del" -> pin = pin.dropLast(1)
                "ok" -> if (pin.length >= 4) return submit()
                else -> if (pin.length < 8) pin += key
            }
            paintDots()
            if (pin.length >= 4 && sha256(pin) == GuardianPrefs.unlockPinHash(this)) go(Page.DURATION)
            else if (pin.length == 8) submit()
        }
        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("del", "0", "ok")).forEach { keys ->
            add(Ui.row(this).apply {
                gravity = Gravity.CENTER
                keys.forEach { key ->
                    addView(FrameLayout(context).apply {
                        background = Ui.ripple(context, 0x14FFFFFF, 31)
                        layoutParams = Ui.lp(Ui.dp(context, 72), Ui.dp(context, 62))
                        contentDescription = when (key) { "del" -> "Apagar"; "ok" -> "Confirmar"; else -> key }
                        val child = if (key == "del" || key == "ok") {
                            Ui.icon(context, if (key == "del") R.drawable.gp_del else R.drawable.gp_check, Color.WHITE, 24)
                        } else {
                            Ui.text(context, key, 25f, center = true)
                        }
                        val size = if (key == "del" || key == "ok") Ui.dp(context, 24) else Ui.WRAP
                        addView(child, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
                        setOnClickListener { press(key) }
                    }.margins(context, left = 9, right = 9))
                }
            }, 10)
        }
        link("Voltar", Page.OPTIONS)
    }

    private fun patternPage() {
        heading("Padrão do responsável")
        sub("Desenhe ligando pelo menos 4 pontos.")
        val message = Ui.text(this, error, 13f, Ui.col("#FB7185"), center = true)
        add(message, 8)
        add(PatternView(this, Ui.accent(this)) { drawn ->
            when {
                drawn.length < 4 -> message.text = "Ligue pelo menos 4 pontos"
                sha256(drawn) == GuardianPrefs.unlockPatternHash(this) -> go(Page.DURATION)
                else -> message.text = "Padrão incorreto"
            }
        }.apply { layoutParams = Ui.lp(Ui.dp(context, 270), Ui.dp(context, 270)) }, 12)
        link("Voltar", Page.OPTIONS)
    }

    private fun durationPage() {
        heading("Liberar por quanto tempo?")
        sub("É tempo de uso: o relógio para quando a tela apaga.")
        listOf(listOf(10, 20), listOf(30, 60)).forEachIndexed { n, pair ->
            add(Ui.row(this).apply {
                pair.forEachIndexed { i, m ->
                    addView(Ui.button(context, if (m == 60) "1 hora" else "$m min") { unlock(m) }.apply {
                        layoutParams = Ui.lp(0, weight = 1f)
                    }.margins(context, left = if (i == 0) 0 else 10))
                }
            }, if (n == 0) 18 else 10)
        }
        val custom = field("Quantos minutos?", InputType.TYPE_CLASS_NUMBER, 3).apply { visibility = View.GONE }
        val other = Ui.button(this, "Outro valor") {
            if (custom.visibility == View.GONE) {
                custom.visibility = View.VISIBLE
                custom.requestFocus()
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(custom, InputMethodManager.SHOW_IMPLICIT)
            } else {
                val minutes = custom.text.toString().toIntOrNull() ?: 0
                if (minutes in 1..600) unlock(minutes)
                else Toast.makeText(this, "Digite de 1 a 600 minutos.", Toast.LENGTH_SHORT).show()
            }
        }
        add(custom, 10)
        add(other, 10)
        link("Cancelar", Page.OPTIONS)
    }

    private fun unlock(minutes: Int) {
        GuardianPrefs.grantPinOverride(this, minutes)
        // Avisa o backend quando a rede voltar, pro painel do pai não seguir mostrando "bloqueado".
        GuardianPrefs.setPendingPinUnlockAck(this, true)
        freedText = "Você tem $minutes min de uso."
        go(Page.FREED)
    }

    // --- Pedir tempo ---

    private fun field(hintText: String, type: Int, max: Int) = EditText(this).apply {
        hint = hintText
        inputType = type
        filters = arrayOf(InputFilter.LengthFilter(max))
        textSize = 15f
        setTextColor(Color.WHITE)
        setHintTextColor(Ui.col(Ui.MUTED))
        background = Ui.shape(context, 0x14FFFFFF, 16, 0x2BFFFFFF)
        setPadding(Ui.dp(context, 16), Ui.dp(context, 14), Ui.dp(context, 16), Ui.dp(context, 14))
        layoutParams = Ui.lp()
    }

    private fun requestPage() {
        heading("Quanto tempo?")
        val choices = Ui.row(this)
        fun paint() {
            choices.removeAllViews()
            listOf(15, 30, 60).forEachIndexed { i, m ->
                val on = m == requestMinutes
                choices.addView(Ui.button(this, "$m min", bg = if (on) 0x14FFFFFF else 0x0DFFFFFF,
                    stroke = if (on) Ui.accent(this) else 0x1FFFFFFF) {
                    requestMinutes = m
                    paint()
                }.apply { layoutParams = Ui.lp(0, weight = 1f) }.margins(this, left = if (i == 0) 0 else 10))
            }
        }
        paint()
        add(choices, 18)
        val reason = field("Pra quê? (opcional)", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, 80)
        add(reason)
        foot.addView(Ui.button(this, if (requestSending) "Enviando..." else "Enviar pedido", bg = Ui.accent(this), stroke = 0) {
            send(reason.text.toString().trim())
        })
        link("Voltar", Page.OPTIONS)
    }

    private fun send(reason: String) {
        if (requestSending) return
        requestSending = true
        val minutes = requestMinutes
        Toast.makeText(this, "Enviando pedido...", Toast.LENGTH_SHORT).show()
        Thread {
            val ok = try {
                val body = JSONObject().put("requestedMinutes", minutes)
                    .put("reason", reason.ifEmpty { "Pedido feito na tela de bloqueio" })
                NetworkHelper.postJson(this, "/api/device/request-extra-time", body.toString())
            } catch (e: Exception) {
                false
            }
            Handler(Looper.getMainLooper()).post {
                requestSending = false
                if (overlay == null) return@post
                if (ok) {
                    requestSent = true
                    if (manual) Toast.makeText(this, "Pedido enviado aos seus pais.", Toast.LENGTH_LONG).show()
                    go(Page.MAIN)
                } else {
                    Toast.makeText(this, "Não foi possível enviar. Verifique a internet e tente de novo.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // --- Quiz de uma pergunta ---

    private fun startQuiz() {
        question = QuizPrefs.pick(this, 1).firstOrNull() ?: return
        // A pausa conta a partir de agora: sair no meio não deixa tentar outra na hora.
        QuizPrefs.markRoundStarted(this)
        QuizPrefs.rememberAsked(this, question!!.id)
        go(Page.QUIZ)
    }

    private fun quizPage() {
        val q = question ?: return
        val worth = QuizPrefs.worth(this, q)
        mascot(MascotView.Clip.PENSANDO, 120)
        sub("${q.subject}, vale $worth min de uso", blend(Ui.accent(this), Color.WHITE, 0.55f))
        heading(q.text)
        var answered = false
        val message = Ui.text(this, "", 13f, Ui.col("#FB7185"), center = true)
        val buttons = mutableListOf<Pair<Int, View>>()
        q.options.indices.shuffled().forEachIndexed { n, original ->
            val button = Ui.button(this, q.options[original]) {
                if (answered) return@button
                answered = true
                if (original == q.answer) {
                    val got = QuizPrefs.grant(this, worth)
                    freedText = "Você ganhou $got min de uso."
                    go(Page.FREED)
                } else {
                    mascotView?.show(MascotView.Clip.OPS)
                    buttons.forEach { (index, view) ->
                        if (index == q.answer) view.background = Ui.shape(this, Ui.col("#047857"), 18)
                        if (index == original) view.background = Ui.shape(this, Ui.col("#9F1239"), 18)
                    }
                    val wait = QuizPrefs.cooldownMinutes(this)
                    message.text = if (wait > 0) "Não é essa. Tente de novo em $wait min." else "Não é essa. Tente outra."
                }
            }
            buttons.add(original to button)
            add(button, if (n == 0) 18 else 10)
        }
        add(message)
        link("Voltar", Page.OPTIONS)
    }

    private fun freedPage() {
        mascot(MascotView.Clip.GANHOU, 170)
        add(Ui.text(this, "Celular liberado", 25f, bold = true, center = true), 16)
        sub("$freedText\nConta só enquanto a tela estiver ligada.")
        foot.addView(Ui.button(this, "Voltar a usar", bg = Ui.accent(this), stroke = 0) { hide() })
        handler.postDelayed({ hide() }, 4000L)
    }

    // --- Áudio: pega o foco pra pausar vídeo/música tocando por baixo ---

    private fun stealAudioFocus() {
        val manager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = manager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setOnAudioFocusChangeListener(audioListener)
                .build()
            audioFocusRequest = request
            manager.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(audioListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        }
    }

    private fun releaseAudioFocus() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            manager.abandonAudioFocus(audioListener)
        }
    }
}
