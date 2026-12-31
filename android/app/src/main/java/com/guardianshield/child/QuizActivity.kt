package com.guardianshield.child

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.QuizPrefs
import com.guardianshield.child.widget.MascotView
import java.security.MessageDigest

/**
 * Quiz: a criança responde e ganha minutos de tela (regras em QuizPrefs). Telas, todas
 * montadas em código dentro de um único container: menu → perguntas → resultado.
 */
class QuizActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private val handler = Handler(Looper.getMainLooper())

    private var round: List<QuizPrefs.Question> = emptyList()
    private var index = 0
    private var correct = 0
    private var isChallenge = false
    private var answered = false

    private val countdownTick = object : Runnable {
        override fun run() {
            showMenu()
            if (QuizPrefs.cooldownRemainingSeconds(this@QuizActivity) > 0) handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0C0A09")); isFillViewport = true }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(36), dp(22), dp(28))
        }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(scroll)
        showMenu()
        if (QuizPrefs.cooldownRemainingSeconds(this) > 0) handler.postDelayed(countdownTick, 1000L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // Um só para todas as telas: o menu se redesenha a cada segundo na contagem da pausa.
    private val mascot by lazy { MascotView(this) }

    private fun addMascot(clip: MascotView.Clip, size: Int) {
        (mascot.parent as? ViewGroup)?.removeView(mascot)
        mascot.show(clip)
        root.addView(mascot, LinearLayout.LayoutParams(dp(size), dp(size)))
    }

    // --- Menu ---

    private fun showMenu() {
        round = emptyList()
        root.removeAllViews()
        addMascot(MascotView.Clip.ESTUDANDO, 140)
        root.addView(title("Quiz do tempo"))
        root.addView(text("Acerte e ganhe tempo de uso.", 15f, "#A8A29E").apply { setPadding(0, 0, 0, dp(18)) })

        val cooldown = QuizPrefs.cooldownRemainingSeconds(this)
        val capLeft = QuizPrefs.capRemaining(this)
        root.addView(text("Hoje você já ganhou ${QuizPrefs.bonusToday(this)} min (máximo ${QuizPrefs.dailyCapMinutes(this)} min por dia)", 14f, "#FAFAF9").apply {
            setPadding(0, 0, 0, dp(14))
        })

        val enabled = QuizPrefs.enabled(this)
        val hasQuestions = QuizPrefs.loadQuestions(this).isNotEmpty()
        val note = when {
            !enabled -> "O quiz está desligado pelos seus pais."
            !hasQuestions -> "Não foi possível carregar as perguntas."
            capLeft <= 0 -> "Você já chegou no máximo de minutos do quiz hoje. Volte amanhã!"
            cooldown > 0 -> "Próxima pergunta em ${formatSeconds(cooldown)}"
            else -> null
        }
        val canPlay = note == null

        root.addView(bigButton("1 pergunta  →  ganhe tempo de uso", canPlay) { startRound(false) })
        root.addView(bigButton(
            "Desafio: ${QuizPrefs.challengeQuestions(this)} perguntas  →  +${QuizPrefs.challengeMinutes(this)} min",
            canPlay
        ) { startRound(true) })
        root.addView(text(
            "No desafio, precisa acertar ${QuizPrefs.challengeMinCorrect(this)} de ${QuizPrefs.challengeQuestions(this)}.",
            12f, "#A8A29E"
        ).apply { setPadding(0, dp(2), 0, dp(10)) })
        if (note != null) root.addView(text(note, 15f, "#EAB308").apply { setPadding(0, dp(8), 0, dp(8)); gravity = Gravity.CENTER })

        if (QuizPrefs.isRemoteManaged(this)) {
            root.addView(text("Regras e perguntas definidas pelos seus pais.", 12f, "#78716C").apply {
                gravity = Gravity.CENTER; setPadding(0, dp(6), 0, dp(6))
            })
        } else {
            root.addView(Button(this).apply {
                text = "⚙ Configurar (pais)"
                isAllCaps = false
                setTextColor(Color.parseColor("#A8A29E"))
                background = null
                setOnClickListener { askParentPin() }
            })
        }
        root.addView(Button(this).apply {
            text = "← Voltar"
            isAllCaps = false
            setTextColor(Color.parseColor("#FAFAF9"))
            background = null
            setOnClickListener { finish() }
        })
    }

    // --- Rodada ---

    private fun startRound(challenge: Boolean) {
        if (QuizPrefs.cooldownRemainingSeconds(this) > 0 || QuizPrefs.capRemaining(this) <= 0 || !QuizPrefs.enabled(this)) {
            showMenu(); return
        }
        val count = if (challenge) QuizPrefs.challengeQuestions(this) else 1
        round = QuizPrefs.pick(this, count)
        if (round.isEmpty()) { showMenu(); return }
        handler.removeCallbacks(countdownTick)
        isChallenge = challenge
        index = 0
        correct = 0
        // A pausa começa já agora: sair no meio não deixa tentar de novo na hora.
        QuizPrefs.markRoundStarted(this)
        showQuestion()
    }

    private fun showQuestion() {
        answered = false
        val q = round[index]
        QuizPrefs.rememberAsked(this, q.id)
        root.removeAllViews()
        addMascot(MascotView.Clip.PENSANDO, 130)
        root.addView(text(
            if (round.size > 1) "Pergunta ${index + 1} de ${round.size}. ${q.subject}" else "${q.subject}, vale ${QuizPrefs.worth(this, q)} min",
            13f, "#A8A29E"
        ).apply { setPadding(0, 0, 0, dp(10)) })
        root.addView(text(q.text, 22f, "#FAFAF9").apply {
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(20))
        })

        // Embaralha as alternativas guardando qual é a certa.
        val order = q.options.indices.shuffled()
        val buttons = mutableListOf<Pair<Button, Boolean>>()
        order.forEach { original ->
            val isRight = original == q.answer
            val b = bigButton(q.options[original], true) {}
            buttons.add(b as Button to isRight)
            root.addView(b)
        }
        buttons.forEach { (b, isRight) ->
            b.setOnClickListener {
                if (answered) return@setOnClickListener
                answered = true
                if (isRight) correct++
                mascot.show(if (isRight) MascotView.Clip.COMEMORANDO else MascotView.Clip.OPS)
                buttons.forEach { (other, right) ->
                    if (right) tint(other, "#10B981") else if (other === b) tint(other, "#F43F5E")
                    other.isEnabled = false
                }
                handler.postDelayed({ nextStep() }, if (isRight) 900L else 1600L)
            }
        }
    }

    private fun nextStep() {
        index++
        if (index < round.size) showQuestion() else showResult()
    }

    private fun showResult() {
        val minutes: Int
        val headline: String
        if (isChallenge) {
            val ok = correct >= QuizPrefs.challengeMinCorrect(this)
            minutes = if (ok) QuizPrefs.grant(this, QuizPrefs.challengeMinutes(this)) else 0
            headline = if (ok) "Desafio completo!" else "Quase lá!"
        } else {
            val ok = correct == 1
            minutes = if (ok) QuizPrefs.grant(this, QuizPrefs.worth(this, round[0])) else 0
            headline = if (ok) "Resposta certa!" else "Não foi dessa vez."
        }
        root.removeAllViews()
        addMascot(
            when {
                minutes > 0 && !isChallenge -> MascotView.Clip.GANHOU
                minutes > 0 || !isChallenge && correct == 1 -> MascotView.Clip.COMEMORANDO
                else -> MascotView.Clip.OPS
            }, 170
        )
        root.addView(title(headline))
        root.addView(text("Você acertou $correct de ${round.size}.", 16f, "#FAFAF9").apply { setPadding(0, 0, 0, dp(12)) })
        root.addView(text(
            if (minutes > 0) "+$minutes minutos de tela!" else "Nenhum minuto ganho desta vez.",
            20f, if (minutes > 0) "#10B981" else "#A8A29E"
        ).apply { setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 0, 0, dp(10)) })
        if (minutes > 0 && QuizPrefs.capRemaining(this) <= 0) {
            root.addView(text("Você chegou no máximo diário do quiz.", 13f, "#EAB308"))
        }
        root.addView(text("Próxima rodada em ${formatSeconds(QuizPrefs.cooldownRemainingSeconds(this))}.", 14f, "#A8A29E").apply {
            setPadding(0, dp(6), 0, dp(20))
        })
        root.addView(bigButton("Voltar ao menu", true) {
            showMenu()
            if (QuizPrefs.cooldownRemainingSeconds(this) > 0) handler.postDelayed(countdownTick, 1000L)
        })
        root.addView(bigButton("Ir para a tela inicial", true) { finish() })
    }

    // --- Configuração dos pais (protegida pelo PIN) ---

    private fun askParentPin() {
        if (!GuardianPrefs.hasUnlockPinConfigured(this)) {
            AlertDialog.Builder(this)
                .setTitle("Só os pais")
                .setMessage("Os pais precisam definir o PIN no app GuardianShield deles antes de configurar o quiz.")
                .setPositiveButton("OK", null).show()
            return
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN dos pais"
        }
        AlertDialog.Builder(this)
            .setTitle("PIN dos pais")
            .setView(input)
            .setPositiveButton("Entrar") { _, _ ->
                if (GuardianPrefs.unlockPinHash(this) == sha256Hex(input.text.toString().trim())) showConfig()
                else Toast.makeText(this, "PIN incorreto.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showConfig() {
        val fields = linkedMapOf(
            "Minutos por pergunta avulsa" to QuizPrefs.minutesPerQuestion(this),
            "Pausa entre rodadas (min)" to QuizPrefs.cooldownMinutes(this),
            "Perguntas no desafio" to QuizPrefs.challengeQuestions(this),
            "Minutos ganhos no desafio" to QuizPrefs.challengeMinutes(this),
            "Acertos mínimos no desafio" to QuizPrefs.challengeMinCorrect(this),
            "Máximo de minutos do quiz por dia" to QuizPrefs.dailyCapMinutes(this)
        )
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val enabledBox = android.widget.CheckBox(this).apply { text = "Quiz ligado"; isChecked = QuizPrefs.enabled(this@QuizActivity) }
        box.addView(enabledBox)
        val edits = fields.map { (label, value) ->
            box.addView(TextView(this).apply { text = label; textSize = 12f; setPadding(0, dp(8), 0, 0) })
            EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(value.toString()) }.also { box.addView(it) }
        }
        AlertDialog.Builder(this)
            .setTitle("Configurar quiz")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Salvar") { _, _ ->
                val v = edits.map { it.text.toString().toIntOrNull() ?: 0 }
                QuizPrefs.saveConfig(this, enabledBox.isChecked, v[0], v[1], v[2], v[3], v[4], v[5])
                showMenu()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    // --- Helpers de tela ---

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun title(t: String) = text(t, 26f, "#F97316").apply {
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 0, 0, dp(4))
    }

    private fun text(t: String, size: Float, color: String) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(Color.parseColor(color))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun bigButton(label: String, enabled: Boolean, onClick: (View) -> Unit): View = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        isEnabled = enabled
        setTextColor(Color.WHITE)
        tint(this, if (enabled) "#EA580C" else "#44403C")
        setPadding(dp(14), dp(14), dp(14), dp(14))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
        setOnClickListener(onClick)
    }

    private fun tint(b: Button, color: String) {
        b.background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.parseColor(color)) }
    }

    private fun formatSeconds(s: Int): String = if (s >= 60) "${s / 60}min ${"%02d".format(s % 60)}s" else "${s}s"

    private fun sha256Hex(input: String): String = try {
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    } catch (e: Exception) { "" }
}
