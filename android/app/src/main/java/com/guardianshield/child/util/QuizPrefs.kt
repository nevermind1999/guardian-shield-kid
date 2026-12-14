package com.guardianshield.child.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Quiz da tela inicial: a criança responde e ganha minutos de tela.
 *
 * Dois modos, ambos configuráveis pelos pais (ver QuizActivity, botão "Pais", protegido
 * pelo PIN):
 *  - Pergunta avulsa: 1 pergunta certa = [minutesPerQuestion] minutos.
 *  - Desafio: [challengeQuestions] perguntas seguidas; com pelo menos [challengeMinCorrect]
 *    acertos vale [challengeMinutes] minutos (maior que somar as avulsas).
 * Depois de qualquer rodada começa a pausa de [cooldownMinutes] até poder jogar de novo.
 * [dailyCapMinutes] limita quanto o quiz pode render por dia.
 *
 * Os minutos ganhos somam ao limite diário (ver GuardianPrefs.effectiveDailyLimitMinutes),
 * então valem mesmo que o servidor mude o limite base, e zeram sozinhos na virada do dia.
 */
object QuizPrefs {
    private const val K_ENABLED = "quizEnabled"
    private const val K_MIN_PER_Q = "quizMinutesPerQuestion"
    private const val K_COOLDOWN = "quizCooldownMinutes"
    private const val K_CHALLENGE_Q = "quizChallengeQuestions"
    private const val K_CHALLENGE_MIN = "quizChallengeMinutes"
    private const val K_CHALLENGE_CORRECT = "quizChallengeMinCorrect"
    private const val K_CAP = "quizDailyCapMinutes"
    private const val K_LAST_ROUND_AT = "quizLastRoundAt"
    private const val K_BONUS_DATE = "quizBonusDate"
    private const val K_BONUS_TODAY = "quizBonusToday"
    private const val K_OVERFLOW = "quizOverflowToday"
    private const val K_RECENT = "quizRecentIds"
    private const val K_REMOTE = "quizRemoteManaged"
    private const val K_REMOTE_QUESTIONS = "quizRemoteQuestions"
    private const val K_USE_DEFAULT = "quizUseDefaultQuestions"
    private const val RECENT_MAX = 30

    private fun p(c: Context) = GuardianPrefs.of(c)
    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    // --- Configuração dos pais ---
    fun enabled(c: Context) = p(c).getBoolean(K_ENABLED, true)
    fun minutesPerQuestion(c: Context) = p(c).getInt(K_MIN_PER_Q, 5)
    fun cooldownMinutes(c: Context) = p(c).getInt(K_COOLDOWN, 10)
    fun challengeQuestions(c: Context) = p(c).getInt(K_CHALLENGE_Q, 5)
    fun challengeMinutes(c: Context) = p(c).getInt(K_CHALLENGE_MIN, 30)
    fun challengeMinCorrect(c: Context) = minOf(p(c).getInt(K_CHALLENGE_CORRECT, 5), challengeQuestions(c))
    fun dailyCapMinutes(c: Context) = p(c).getInt(K_CAP, 60)

    fun saveConfig(
        c: Context, enabled: Boolean, minutesPerQuestion: Int, cooldownMinutes: Int,
        challengeQuestions: Int, challengeMinutes: Int, challengeMinCorrect: Int, dailyCapMinutes: Int
    ) {
        val q = challengeQuestions.coerceIn(2, 20)
        p(c).edit()
            .putBoolean(K_ENABLED, enabled)
            .putInt(K_MIN_PER_Q, minutesPerQuestion.coerceIn(1, 120))
            .putInt(K_COOLDOWN, cooldownMinutes.coerceIn(0, 720))
            .putInt(K_CHALLENGE_Q, q)
            .putInt(K_CHALLENGE_MIN, challengeMinutes.coerceIn(1, 480))
            .putInt(K_CHALLENGE_CORRECT, challengeMinCorrect.coerceIn(1, q))
            .putInt(K_CAP, dailyCapMinutes.coerceIn(0, 720))
            .apply()
    }

    /** true quando os pais configuram pelo painel (aparelho pareado): a configuração local
     * deixa de valer e o botão "Configurar" some — a fonte da verdade é o servidor. */
    fun isRemoteManaged(c: Context) = p(c).getBoolean(K_REMOTE, false)

    /** Aplica o bloco `quiz` do /api/tasks/sync. Nulo (servidor antigo) não muda nada. */
    fun applyRemote(c: Context, json: JSONObject?) {
        if (json == null) return
        p(c).edit()
            .putBoolean(K_REMOTE, true)
            .putBoolean(K_ENABLED, json.optBoolean("enabled", true))
            .putInt(K_MIN_PER_Q, json.optInt("minutesPerQuestion", 5).coerceIn(1, 120))
            .putInt(K_COOLDOWN, json.optInt("cooldownMinutes", 10).coerceIn(0, 720))
            .putInt(K_CHALLENGE_Q, json.optInt("challengeQuestions", 5).coerceIn(2, 20))
            .putInt(K_CHALLENGE_MIN, json.optInt("challengeMinutes", 30).coerceIn(1, 480))
            .putInt(K_CHALLENGE_CORRECT, json.optInt("challengeMinCorrect", 5).coerceIn(1, 20))
            .putInt(K_CAP, json.optInt("dailyCapMinutes", 60).coerceIn(0, 720))
            .putBoolean(K_USE_DEFAULT, json.optBoolean("useDefaultQuestions", true))
            .putString(K_REMOTE_QUESTIONS, (json.optJSONArray("questions") ?: JSONArray()).toString())
            .apply()
    }

    /** Aparelho despareado: volta a valer a configuração local. */
    fun clearRemote(c: Context) {
        p(c).edit().putBoolean(K_REMOTE, false).remove(K_REMOTE_QUESTIONS).putBoolean(K_USE_DEFAULT, true).apply()
    }

    // --- Estado ---
    fun bonusToday(c: Context): Int =
        if (p(c).getString(K_BONUS_DATE, null) == today()) p(c).getInt(K_BONUS_TODAY, 0) else 0

    /** Quanto já se usou além do limite (ex.: depois de um PIN) quando o quiz rendeu minutos —
     * sem somar isso, os minutos ganhos não desbloqueariam nada. Não conta no teto diário. */
    fun overflowToday(c: Context): Int =
        if (p(c).getString(K_BONUS_DATE, null) == today()) p(c).getInt(K_OVERFLOW, 0) else 0

    /** Quanto a pergunta vale: o valor definido pelos pais nela, ou o padrão do quiz. */
    fun worth(c: Context, question: Question): Int = question.minutes ?: minutesPerQuestion(c)

    fun capRemaining(c: Context): Int = (dailyCapMinutes(c) - bonusToday(c)).coerceAtLeast(0)

    /** Soma minutos ao limite de hoje respeitando o teto diário; devolve quantos entraram de fato. */
    fun grant(c: Context, minutes: Int): Int {
        val granted = minutes.coerceAtMost(capRemaining(c)).coerceAtLeast(0)
        if (granted > 0) {
            val over = (GuardianPrefs.usedMinutesToday(c) - GuardianPrefs.effectiveDailyLimitMinutes(c)).coerceAtLeast(0)
            val bonus = bonusToday(c) + granted
            val overflow = overflowToday(c) + over
            p(c).edit().putString(K_BONUS_DATE, today()).putInt(K_BONUS_TODAY, bonus).putInt(K_OVERFLOW, overflow).apply()
        }
        return granted
    }

    /** Marca o começo de uma rodada — a pausa conta daqui, então sair no meio não burla. */
    fun markRoundStarted(c: Context) {
        p(c).edit().putLong(K_LAST_ROUND_AT, System.currentTimeMillis()).apply()
    }

    /** Segundos até poder jogar de novo (0 = já pode). */
    fun cooldownRemainingSeconds(c: Context): Int {
        val last = p(c).getLong(K_LAST_ROUND_AT, 0L)
        if (last == 0L) return 0
        val elapsed = System.currentTimeMillis() - last
        // Relógio mudado pra trás: trata como pausa cheia em vez de liberar de graça.
        if (elapsed < 0) return cooldownMinutes(c) * 60
        return ((cooldownMinutes(c) * 60_000L - elapsed) / 1000L).toInt().coerceAtLeast(0)
    }

    // --- Perguntas já vistas, pra não repetir logo em seguida ---
    fun recentIds(c: Context): List<Int> = try {
        val a = JSONArray(p(c).getString(K_RECENT, "[]"))
        (0 until a.length()).map { a.getInt(it) }
    } catch (e: Exception) { emptyList() }

    fun rememberAsked(c: Context, id: Int) {
        val list = (recentIds(c) + id).takeLast(RECENT_MAX)
        p(c).edit().putString(K_RECENT, JSONArray(list).toString()).apply()
    }

    // --- Banco de perguntas (assets/quiz_questions.json) ---
    data class Question(val id: Int, val subject: String, val text: String, val options: List<String>, val answer: Int, val minutes: Int? = null)

    private fun parseQuestions(raw: String): List<Question> = try {
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o: JSONObject = arr.getJSONObject(i)
            val opts = o.getJSONArray("options")
            val options = (0 until opts.length()).map { opts.getString(it) }
            val answer = o.getInt("answer")
            val text = o.getString("q")
            if (options.size < 2 || answer !in options.indices) null
            // id = hash do texto: estável mesmo quando a lista de perguntas muda.
            else Question(text.hashCode(), o.optString("subject"), text, options, answer, o.optInt("minutes", 0).takeIf { it in 1..120 })
        }
    } catch (e: Exception) { emptyList() }

    /** Perguntas dos pais (se pareado) + as prontas do app (a menos que os pais desliguem). */
    fun loadQuestions(c: Context): List<Question> {
        val builtIn = try {
            parseQuestions(c.assets.open("quiz_questions.json").bufferedReader().use { it.readText() })
        } catch (e: Exception) { emptyList() }
        if (!isRemoteManaged(c)) return builtIn
        val custom = parseQuestions(p(c).getString(K_REMOTE_QUESTIONS, "[]") ?: "[]")
        return if (p(c).getBoolean(K_USE_DEFAULT, true)) custom + builtIn else custom
    }

    /** Sorteia [count] perguntas, evitando as vistas recentemente (se sobrarem o bastante). */
    fun pick(c: Context, count: Int): List<Question> {
        val all = loadQuestions(c)
        val recent = recentIds(c).toSet()
        val fresh = all.filter { it.id !in recent }.shuffled()
        val pool = if (fresh.size >= count) fresh else fresh + all.filter { it.id in recent }.shuffled()
        return pool.take(count)
    }
}
