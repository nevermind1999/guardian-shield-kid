package com.guardianshield.child.services

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.util.Log
import android.widget.Toast
import com.guardianshield.child.R
import com.guardianshield.child.LauncherHomeActivity
import com.guardianshield.child.util.AppIcons
import com.guardianshield.child.util.WebFilter
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.PermissionWatchdog
import com.guardianshield.child.util.QuizPrefs
import com.guardianshield.child.util.ServerConfig
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class ParentalAccessibilityService : AccessibilityService() {

    // Pacote do app de Configurações do sistema — ver a exceção "0." em reevaluateBlockState.
    // Só "com.android.settings" mesmo em aparelhos Samsung/OneUI (confirmado com
    // `adb shell pm list packages` num Galaxy A06 real); listado como Set já pensando em
    // cobrir variações de outros fabricantes se aparecerem no futuro.
    private val SETTINGS_PACKAGES = setOf("com.android.settings")

    // Pacotes "utilitários do sistema" fixos (fora teclado/câmera, que são resolvidos em
    // runtime — ver isTransientHelperPackage) que só aparecem em cima de um app já aberto
    // (diálogo de permissão, folha de "compartilhar com"), nunca como algo que a criança
    // "abriu" de propósito.
    private val SYSTEM_HELPER_PACKAGES = setOf(
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.android.systemui"
    )

    companion object {
        /** Quanto o backend pode segurar cada consulta de regras esperando uma mudança. */
        private const val RULE_SYNC_WAIT_SECONDS = 25
        /** Espera entre tentativas quando a consulta falha (sem internet etc), crescente. */
        private const val RULE_SYNC_RETRY_MIN_MS = 5_000L
        private const val RULE_SYNC_RETRY_MAX_MS = 60_000L

        private const val LOCATION_TIMEOUT_MS = 30_000L
        private const val GOOD_ACCURACY_METERS = 60f
        private const val FAIR_ACCURACY_METERS = 150f

        private const val LOW_TIME_WARNING_MINUTES = 5
        private const val LOW_TIME_CHANNEL_ID = "guardian_time_low"
        private const val LOW_TIME_NOTIFICATION_ID = 5005

        /** O serviço ligado agora (null se a Acessibilidade estiver desligada). */
        @Volatile var instance: ParentalAccessibilityService? = null
            private set
    }

    private var lastBackdropCaptureAt = 0L

    /** "Tocar para encontrar", pedido pelo app do pai. */
    private val findAlert by lazy {
        // Thread própria: a fila de rede pode estar presa numa consulta lenta.
        FindAlert(this) { id, status ->
            Thread { postJson("/api/device/ring-status", JSONObject().put("id", id).put("status", status).toString()) }.start()
        }
    }

    // Com a tela apagada o processador dorme entre uma consulta e outra. Esta trava curta cobre
    // só o tempo de tratar a resposta e abrir a consulta seguinte; durante a espera ele dorme, e
    // a resposta do servidor o acorda. Sem isso a corrente de consultas podia parar no meio, e o
    // pedido do pai para tocar só chegava quando alguém ligasse a tela.
    private val syncWakeLock by lazy {
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GuardianShield:regras").apply { setReferenceCounted(false) }
    }

    private val tickHandler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null

    // Sincronização de regras (pausa geral, tarefas, limite diário, liberação manual do
    // pai) por long-poll — ver startRuleSyncLoop. Thread própria, porque cada consulta pode
    // ficar até RULE_SYNC_WAIT_SECONDS aberta esperando o pai mudar algo; separada do tick
    // de 1min de uso/localização/telemetria, que continua no ritmo dele.
    private val ruleSyncExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var ruleSyncRunning = false
    // Versão das regras que este aparelho já tem (syncVersion devolvido pelo backend).
    @Volatile private var ruleSyncVersion: String? = null

    // Consulta HTTP simples (o serviço não tem cliente socket.io, só a WebView tem) —
    // roda numa thread própria pra nunca bloquear a main thread do tick. Compartilhada
    // pelos dois tickers (usage e rule sync); por ser single-thread, as chamadas dos dois
    // sempre executam em série, nunca concorrem entre si.
    private val networkExecutor = Executors.newSingleThreadExecutor()

    // Gravar o histórico de apps abertos mexe num JSON de até 100 entradas — fora da thread
    // principal, pra troca de app não esperar por isso.
    private val historyExecutor = Executors.newSingleThreadExecutor()

    // Última resposta do poll de regras (GPS/sincronizar forçados pelo pai) — escrita pelo
    // ruleSyncTicker (a cada ~15s) e lida pelo tick de uso (a cada 60s, que é quem de fato
    // busca localização/telemetria). O flag do backend só é zerado quando o POST
    // correspondente é confirmado (não pelo GET em si), então não tem risco de "perder"
    // um pedido entre os dois ritmos — o próximo poll de 15s continua devolvendo true até
    // o tick de 60s de fato atender.
    @Volatile private var pendingSyncFlags = SyncFlags(forceFreshLocation = false, forceDeviceSync = false)

    // Último pacote visto em primeiro plano (atualizado em onAccessibilityEvent) — usado
    // pelo ticker pra reavaliar o bloqueio do app atual mesmo sem um novo evento de troca
    // de janela (ex: a criança fica parada olhando a tela de bloqueio de um app que acabou
    // de ser desbloqueado pelo pai; sem isso, nada disparava a reavaliação).
    private var lastForegroundPackage: String? = null

    // Conta os ticks de 1min pra disparar o envio da lista de apps instalados só a cada
    // ~5min (ela muda raramente, não precisa ir a cada ciclo de 60s como o resto).
    private var tickCount = 0

    private var screenStateReceiverRegistered = false

    // Tela ligando/apagando: pausa/retoma o tempo liberado por PIN e reavalia o bloqueio.
    // Registrado aqui porque este é o único componente garantido vivo o tempo todo.
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                // Tela apagada: o tempo liberado por PIN/padrão para de contar.
                GuardianPrefs.settlePinOverride(this@ParentalAccessibilityService, false)
                return
            }
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            GuardianPrefs.settlePinOverride(this@ParentalAccessibilityService, true)
            // Também reavalia o bloqueio normalmente — cobre o caso de algo ter mudado
            // (regra do pai, tarefa, horário) enquanto a tela estava desligada.
            reevaluateBlockState()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        startUsageTicker()
        startRuleSyncLoop()
        WebFilter.apply(this)
        contentResolver.unregisterContentObserver(privateDnsObserver)
        contentResolver.registerContentObserver(WebFilter.privateDnsUri, false, privateDnsObserver)
        if (!screenStateReceiverRegistered) {
            registerReceiver(screenStateReceiver, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) })
            GuardianPrefs.settlePinOverride(this, (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true)
            screenStateReceiverRegistered = true
        }
        // Liga o watchdog externo (ver PermissionWatchdog) assim que a Acessibilidade é
        // habilitada — ele é quem detecta se ESTE serviço aqui for desligado de novo mais
        // tarde (sozinho ou por um otimizador de bateria do fabricante), já que nesse caso
        // este onServiceConnected simplesmente não roda de novo pra se autodenunciar.
        PermissionWatchdog.scheduleRepeating(this)
    }

    /**
     * Contador de tempo de tela + sincronização de regras/tarefas: este serviço é o único
     * componente do app que fica vivo o tempo todo (a WebView/React só existe quando a
     * criança abre as Configurações, e a Home nativa pode ser destruída pelo sistema) —
     * por isso é aqui, e não no JS, que o "usado hoje" precisa ser contado de verdade e
     * as regras do pai (pausa geral, apps bloqueados, limite diário, tarefas) precisam
     * ser sincronizadas com o backend. A cada minuto: se a tela estiver ligada, soma 1
     * minuto; sempre, reavalia o bloqueio do app atual e dispara um poll em background
     * (a cada ~5 ciclos, o poll também reenvia a lista real de apps instalados).
     */
    private fun startUsageTicker() {
        tickRunnable?.let { tickHandler.removeCallbacks(it) }
        val runnable = object : Runnable {
            override fun run() {
                tickUsageOnce()
                tickHandler.postDelayed(this, 60_000L)
            }
        }
        tickRunnable = runnable
        tickHandler.postDelayed(runnable, 60_000L)
    }

    /**
     * Sincronização de regras por long-poll: a consulta manda a versão que o aparelho já
     * tem e o backend só responde quando algo muda (ou depois de RULE_SYNC_WAIT_SECONDS) —
     * Pausa Geral, liberar tempo, aprovar tarefa etc. chegam no celular em ~1s, em vez de
     * até 15s com a consulta periódica de antes, e com menos requisições. Se a consulta
     * falha (sem internet), espera um pouco mais a cada vez antes de tentar de novo.
     */
    private fun startRuleSyncLoop() {
        if (ruleSyncRunning) return
        ruleSyncRunning = true
        ruleSyncExecutor.execute {
            var retryDelay = RULE_SYNC_RETRY_MIN_MS
            while (ruleSyncRunning) {
                val flags = pollRulesSync(waitSeconds = if (ruleSyncVersion != null) RULE_SYNC_WAIT_SECONDS else 0)
                if (flags != null) {
                    retryDelay = RULE_SYNC_RETRY_MIN_MS
                    pendingSyncFlags = flags
                    // Pedido do pai de GPS/sincronizar: atende já, sem esperar o tick de 1min.
                    if (flags.forceFreshLocation) networkExecutor.execute { fetchLocationAndReport(true) }
                    if (flags.forceDeviceSync) networkExecutor.execute { postDeviceTelemetry() }
                    // Backend antigo (sem long-poll, não manda versão): consulta periódica.
                    if (ruleSyncVersion == null) {
                        try { Thread.sleep(RULE_SYNC_RETRY_MIN_MS) } catch (e: InterruptedException) { return@execute }
                    }
                } else {
                    try { Thread.sleep(retryDelay) } catch (e: InterruptedException) { return@execute }
                    retryDelay = (retryDelay * 2).coerceAtMost(RULE_SYNC_RETRY_MAX_MS)
                }
            }
        }
    }

    private fun tickUsageOnce() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenOn = powerManager?.isInteractive ?: true
        GuardianPrefs.settlePinOverride(this, screenOn)
        if (screenOn) {
            GuardianPrefs.incrementUsedMinutesToday(this)
            // Consome 1min da liberação manual "tempo de uso" em andamento, se houver uma
            // ativa (ver GuardianPrefs.parentTimeGrantMode) — não faz nada em modo "clock"
            // (esse escoa sozinho pelo relógio) nem se não há liberação ativa.
            GuardianPrefs.incrementParentTimeGrantUsageMinuteIfActive(this)
            maybeWarnLowTimeRemaining()
        }
        // Reavalia o bloqueio (geral + app atual) a cada ciclo, não só quando a janela
        // em 1º plano muda — cobre tempo esgotar, tarefa pendente, bloqueio/desbloqueio
        // de um app específico ou da Pausa Geral enquanto a criança fica parada no mesmo app.
        reevaluateBlockState()
        // Religa o filtro de sites se o Android o derrubou, e avisa os pais se ele parou.
        WebFilter.apply(this)
        reportWebFilter()

        tickCount++
        networkExecutor.execute {
            // A sincronização de regras em si roda no long-poll (ver startRuleSyncLoop) —
            // aqui só consome o resultado mais recente pra decidir se precisa buscar
            // localização/telemetria "forçadas" neste ciclo de 1min.
            val syncFlags = pendingSyncFlags
            if (tickCount % 5 == 0) postInstalledApps()
            if (GuardianPrefs.pendingPinUnlockAck(this)) ackPinUnlock()
            // Localização a cada ciclo (60s) — bem mais fresco que antes, quando só
            // atualizava se a WebView estivesse aberta. forceFreshLocation vem de um
            // pedido de "Forçar Atualização" do pai (ver locationUpdateRequested).
            fetchLocationAndReport(syncFlags.forceFreshLocation)
            // Histórico de apps abertos: mesmo ritmo da localização (a cada ciclo, 60s)
            // — é o tipo de coisa que o pai quer ver fresco, não só a cada ~5min.
            postUsageHistory()
            // Tempo usado, bateria e rede: a cada ciclo (60s), pro app do pai mostrar o
            // tempo de tela atual (antes era a cada ~5min).
            postDeviceTelemetry()
        }
    }

    /** Flags de "atualização forçada" devolvidas pelo poll de regras — ver pollRulesSync. */
    private data class SyncFlags(val forceFreshLocation: Boolean, val forceDeviceSync: Boolean)

    private fun parseScheduleWindow(json: JSONObject?): GuardianPrefs.ScheduleWindow =
        GuardianPrefs.ScheduleWindow(
            enabled = json?.optBoolean("enabled", false) ?: false,
            start = json?.optString("start", "00:00") ?: "00:00",
            end = json?.optString("end", "00:00") ?: "00:00"
        )

    /**
     * Compara o estado local de antes do poll com o que acabou de chegar do backend e
     * mostra um toast rápido se o pai liberou algo em tempo real (Pausa Geral desativada,
     * mais minutos concedidos, ou um app desbloqueado) — sem isso a criança só percebe a
     * mudança se a Home estiver aberta bem na hora e reparar sozinha. Só avisa "pra
     * melhor": nunca ao bloquear algo, porque isso já fica óbvio na hora que a sobreposição
     * de bloqueio aparece por conta própria (ver reevaluateBlockState).
     */
    private fun notifyRuleChangesIfAny(
        wasPauseAllActive: Boolean,
        previousDailyLimit: Int,
        previousBlockedPackages: Set<String>,
        isPauseAllActive: Boolean,
        dailyLimitMinutes: Int,
        blockedPackages: Set<String>
    ) {
        val message = when {
            wasPauseAllActive && !isPauseAllActive -> "✅ Pausa Geral foi desativada pelos seus pais!"
            dailyLimitMinutes > previousDailyLimit -> "🎉 Você ganhou mais tempo de tela!"
            previousBlockedPackages.size > blockedPackages.size -> "🔓 Um aplicativo foi desbloqueado!"
            else -> null
        } ?: return
        tickHandler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    /**
     * Notificação quando faltam 5 minutos (ou menos) pro celular bloquear por tempo — no
     * limite do dia e de novo no fim de cada liberação do pai (ver
     * GuardianPrefs.currentTimeWindowKey). Dá tempo de a criança salvar o que está fazendo.
     */
    private fun maybeWarnLowTimeRemaining() {
        val remaining = GuardianPrefs.minutesUntilTimeBlock(this) ?: return
        if (remaining !in 1..LOW_TIME_WARNING_MINUTES) return
        val windowKey = GuardianPrefs.currentTimeWindowKey(this)
        if (GuardianPrefs.hasWarnedLowTime(this, windowKey)) return
        GuardianPrefs.markLowTimeWarned(this, windowKey)
        showLowTimeNotification(remaining)
    }

    private fun showLowTimeNotification(remaining: Int) {
        val manager = getSystemService(android.app.NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(LOW_TIME_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                android.app.NotificationChannel(LOW_TIME_CHANNEL_ID, "Tempo acabando", android.app.NotificationManager.IMPORTANCE_HIGH)
                    .apply { description = "Aviso quando faltam poucos minutos de tela." }
            )
        }
        val openHome = android.app.PendingIntent.getActivity(
            this, 0, Intent(this, com.guardianshield.child.LauncherHomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (remaining == 1) "Falta 1 minuto de tela. Salve o que está fazendo." else "Faltam $remaining minutos de tela. Salve o que está fazendo."
        val notification = androidx.core.app.NotificationCompat.Builder(this, LOW_TIME_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setColor(0xFFFF6B00.toInt())
            .setContentTitle("⏳ Seu tempo está acabando")
            .setContentText(text)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setTimeoutAfter(remaining * 60_000L)
            .setContentIntent(openHome)
            .build()
        try {
            manager.notify(LOW_TIME_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Sem permissão de notificação: pelo menos o aviso rápido na tela.
            Toast.makeText(this, "⏳ $text", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * GET /api/tasks/sync no backend, tentando os mesmos candidatos de servidor usados
     * pela WebView (SERVER_URLS em App.jsx) — o nativo mantém sua própria lista porque
     * não compartilha o cliente socket.io dela. Grava tarefas + regras de bloqueio
     * (pausa geral, apps bloqueados, limite diário, PIN de emergência) em GuardianPrefs;
     * em caso de falha (sem internet, servidor fora do ar), mantém o último valor
     * conhecido. Retorna quais atualizações forçadas o pai pediu nesse ciclo (GPS/sincronizar).
     */
    private fun pollRulesSync(waitSeconds: Int): SyncFlags? {
        // Sem pareamento não há família pra seguir (antes caía na família "legada" do
        // servidor e obedecia regras de alguém).
        if (!GuardianPrefs.isPaired(this)) return null
        val candidates = (listOfNotNull(GuardianPrefs.lastWorkingServerUrl(this)) + ServerConfig.SERVER_URL_CANDIDATES).distinct()
        val query = ruleSyncVersion?.takeIf { waitSeconds > 0 }?.let { "?wait=$waitSeconds&v=$it" }.orEmpty()
        for (baseUrl in candidates) {
            try {
                syncWakeLock.acquire(10_000L)
                val connection = URL("$baseUrl/api/tasks/sync$query").openConnection() as HttpURLConnection
                connection.connectTimeout = 5_000
                connection.readTimeout = (waitSeconds + 10) * 1_000
                connection.requestMethod = "GET"
                GuardianPrefs.deviceToken(this)?.let { connection.setRequestProperty("X-Device-Token", it) }
                connection.connect()
                syncWakeLock.acquire(500L) // só o bastante para o pedido sair
                val code = connection.responseCode
                syncWakeLock.acquire(10_000L)
                if (code == 401) {
                    val errorBody = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    connection.disconnect()
                    if (GuardianPrefs.isUnpairedResponse(401, errorBody)) handleUnpaired()
                    return null
                }
                if (code == 200) {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val ring = json.optJSONObject("ring")
                    tickHandler.post { findAlert.sync(ring) }
                    ruleSyncVersion = json.optString("syncVersion").takeIf { it.isNotEmpty() }
                    val blockedPackagesArray = json.optJSONArray("blockedPackages") ?: JSONArray()
                    val blockedPackages = (0 until blockedPackagesArray.length())
                        .map { blockedPackagesArray.getString(it) }
                        .toSet()
                    val alwaysAvailableArray = json.optJSONArray("alwaysAvailablePackages") ?: JSONArray()
                    val alwaysAvailablePackages = (0 until alwaysAvailableArray.length())
                        .map { alwaysAvailableArray.getString(it) }
                        .toSet()

                    // Estado de ANTES de sobrescrever — usado só pra comparar com o que
                    // acabou de chegar e avisar a criança se o pai liberou algo (ver
                    // notifyRuleChangesIfAny logo abaixo).
                    val wasPauseAllActive = GuardianPrefs.isPauseAllActive(this)
                    val previousDailyLimit = GuardianPrefs.dailyLimitMinutes(this)
                    val previousBlockedPackages = GuardianPrefs.blockedPackages(this)

                    val newDailyLimit = json.optInt("dailyLimitMinutes", previousDailyLimit)
                    val newIsPauseAllActive = json.optBoolean("isPauseAllActive", false)

                    GuardianPrefs.saveRulesSync(
                        this,
                        unlockMode = json.optString("unlockMode", "off"),
                        dailyLimitMinutes = newDailyLimit,
                        isPauseAllActive = newIsPauseAllActive,
                        blockedPackages = blockedPackages,
                        alwaysAvailablePackages = alwaysAvailablePackages,
                        unlockPinHash = if (json.isNull("unlockPinHash")) null else json.optString("unlockPinHash", null),
                        unlockPatternHash = if (json.isNull("unlockPatternHash")) null else json.optString("unlockPatternHash", null),
                        emergencyPhone = if (json.isNull("emergencyPhone")) null else json.optString("emergencyPhone", null),
                        rawTasksJson = body,
                        // Ver parent:grant_bonus_time — 0/ausente = nenhuma liberação manual ativa agora.
                        parentTimeGrantUntil = if (json.isNull("parentTimeGrantUntil")) 0L else json.optLong("parentTimeGrantUntil", 0L),
                        // "clock" (tempo corrido) ou "usage" (tempo de uso) — ver GuardianPrefs.parentTimeGrantMode.
                        parentTimeGrantMode = json.optString("parentTimeGrantMode", "clock"),
                        parentTimeGrantUsageMinutesTotal = json.optInt("parentTimeGrantUsageMinutesTotal", 0),
                        parentTimeGrantId = json.optLong("parentTimeGrantId", 0L),
                        lockStyle = json.optString("lockStyle", "screen")
                    )
                    GuardianPrefs.saveScheduleSync(
                        this,
                        bedtimeSchedule = parseScheduleWindow(json.optJSONObject("bedtimeSchedule")),
                        studySchedule = parseScheduleWindow(json.optJSONObject("studySchedule")),
                        scheduledBlockActive = json.optBoolean("scheduledBlockActive", false),
                        scheduledBlockLabel = if (json.isNull("scheduledBlockLabel")) null else json.optString("scheduledBlockLabel", null),
                        scheduledBlockEndsAt = if (json.isNull("scheduledBlockEndsAt")) null else json.optString("scheduledBlockEndsAt", null)
                    )
                    QuizPrefs.applyRemote(this, json.optJSONObject("quiz"))
                    WebFilter.saveRemote(this, json.optJSONObject("contentFilter"))
                    reportWebFilter()
                    watchPlaces = json.optBoolean("watchPlaces", false)
                    notifyRuleChangesIfAny(wasPauseAllActive, previousDailyLimit, previousBlockedPackages, newIsPauseAllActive, newDailyLimit, blockedPackages)
                    // "Zerar tempo usado hoje" (botão do app do pai) — zera o contador
                    // LOCAL de verdade (é ele quem decide o bloqueio por tempo esgotado,
                    // não o valor exibido no painel do pai) e confirma pro backend, pra
                    // não ficar mandando esse pedido nos próximos polls.
                    if (json.optBoolean("resetUsageRequested", false)) {
                        GuardianPrefs.resetUsedMinutesToday(this)
                        postJson("/api/device/reset-usage-ack", "{}")
                        tickHandler.post { Toast.makeText(this, "🔄 Seu tempo de tela foi reiniciado!", Toast.LENGTH_LONG).show() }
                    }
                    // Deixa em cache pra LauncherHomeActivity tentar este endereço primeiro
                    // ao enviar uma foto, em vez de percorrer todos os candidatos de novo.
                    GuardianPrefs.setLastWorkingServerUrl(this, baseUrl)
                    connection.disconnect()
                    // As regras acabaram de mudar (ou foram confirmadas) — reavalia de
                    // novo pra refletir na hora, sem esperar o próximo tick de 1min.
                    tickHandler.post { reevaluateBlockState() }
                    return SyncFlags(
                        forceFreshLocation = json.optBoolean("locationUpdateRequested", false),
                        forceDeviceSync = json.optBoolean("deviceSyncRequested", false)
                    )
                }
                connection.disconnect()
            } catch (e: Exception) {
                // Tenta o próximo candidato; se nenhum responder, mantém o cache antigo.
            }
        }
        return null
    }

    /**
     * POST JSON num dos candidatos de servidor, tentando primeiro o último que
     * funcionou (cache em GuardianPrefs) antes de percorrer a lista toda de novo.
     * Compartilhado por apps-sync, location-sync e pin-unlock-ack. Retorna se algum
     * candidato respondeu 200.
     */
    /** O pai despareou este celular: esquece o pareamento, tira qualquer bloqueio da tela
     * e avisa a criança. */
    private fun handleUnpaired() {
        if (!GuardianPrefs.isPaired(this)) return
        GuardianPrefs.forgetPairing(this)
        ruleSyncVersion = null
        tickHandler.post {
            findAlert.stop()
            reevaluateBlockState()
            Toast.makeText(this, "Este celular foi desconectado da conta dos pais.", Toast.LENGTH_LONG).show()
        }
    }

    private fun postJson(path: String, jsonBody: String): Boolean {
        if (!GuardianPrefs.isPaired(this)) return false
        val candidates = (listOfNotNull(GuardianPrefs.lastWorkingServerUrl(this)) + ServerConfig.SERVER_URL_CANDIDATES).distinct()
        for (baseUrl in candidates) {
            try {
                val connection = URL("$baseUrl$path").openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Content-Type", "application/json")
                GuardianPrefs.deviceToken(this)?.let { connection.setRequestProperty("X-Device-Token", it) }
                connection.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                if (connection.responseCode == 200) {
                    GuardianPrefs.setLastWorkingServerUrl(this, baseUrl)
                    connection.disconnect()
                    return true
                }
                if (connection.responseCode == 401 &&
                    GuardianPrefs.isUnpairedResponse(401, connection.errorStream?.bufferedReader()?.use { it.readText() })
                ) {
                    connection.disconnect()
                    handleUnpaired()
                    return false
                }
                connection.disconnect()
            } catch (e: Exception) {
                // Tenta o próximo candidato; se nenhum responder, tenta de novo no próximo ciclo.
            }
        }
        return false
    }

    /**
     * POST /api/device/apps-sync com a lista real de apps instalados (mesma fonte que já
     * alimenta a Home/Gaveta nativas via AppRepository) — antes essa lista só chegava ao
     * backend quando a WebView mandava telemetria, e a WebView raramente abre no uso normal.
     */
    private fun postInstalledApps() {
        if (GuardianPrefs.isPaired(this)) AppIcons.sendApps(this)
    }

    /**
     * Manda a fila local de "apps abertos" (ver GuardianPrefs.recordAppOpened) pro
     * backend e só limpa a fila local se a confirmação chegou — se a rede cair no meio,
     * a próxima tentativa reenvia tudo de novo (o backend deduplica por timestamp, ver
     * /api/device/usage-history-sync, então reenviar não duplica nada do lado de lá).
     */
    private fun postUsageHistory() {
        val pending = GuardianPrefs.pendingAppHistoryJson(this)
        val pendingArray = try { JSONArray(pending) } catch (e: Exception) { JSONArray() }
        if (pendingArray.length() == 0) return
        val body = JSONObject().put("history", pendingArray).toString()
        if (postJson("/api/device/usage-history-sync", body)) {
            GuardianPrefs.removeAppHistoryEntries(this, pendingArray)
        }
    }

    /**
     * POST /api/device/telemetry-sync com bateria, tipo de rede (+ nome do Wi-Fi quando
     * conectado), modelo do aparelho e tempo de tela usado hoje — mesmo padrão de "sempre
     * vivo" do postInstalledApps (antes esses campos só chegavam via 'child:telemetry' da
     * WebView, que quase nunca abre no uso normal — o painel do pai ficava com um número
     * de "tempo usado" desatualizado o dia inteiro, mesmo o bloqueio por tempo esgotado
     * já valendo de verdade localmente). Roda sozinho a cada ~5min ou na hora quando o
     * pai pede sync.
     */
    private fun postDeviceTelemetry() {
        val body = JSONObject()
            .put("batteryLevel", currentBatteryLevel())
            .put("networkType", currentNetworkDescription())
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("usedMinutesToday", GuardianPrefs.usedMinutesToday(this))
            .put("quizBonusMinutes", QuizPrefs.bonusToday(this))
            .put("webFilterStatus", WebFilter.status(this))
            .put("locationStatus", locationStatus())
            // Progresso da liberação "tempo de uso" em andamento — só pro app do pai mostrar
            // "usou Ymin de Xmin liberados" (ver TimeRequestsFragment); o bloqueio em si já
            // é decidido 100% local (GuardianPrefs.isParentTimeGrantActive), não depende
            // deste POST chegar. Manda junto o ID da liberação, pra o backend só aceitar o
            // valor se ainda for a mesma concessão (ver /api/device/telemetry-sync no server).
            .put("parentTimeGrantId", GuardianPrefs.parentTimeGrantId(this))
            .put("parentTimeGrantUsageMinutesUsed", GuardianPrefs.parentTimeGrantUsageMinutesUsed(this))
            .toString()
        postJson("/api/device/telemetry-sync", body)
    }

    private var reportedWebFilter: String? = null

    /** Conta pros pais, sem esperar o próximo ciclo, quando o filtro de sites liga ou para. */
    fun reportWebFilter() {
        // Um instante pra VPN subir ou descer antes de olhar como ela ficou.
        tickHandler.removeCallbacks(webFilterReport)
        tickHandler.postDelayed(webFilterReport, 1_500L)
    }

    private val privateDnsObserver = object : android.database.ContentObserver(tickHandler) {
        override fun onChange(selfChange: Boolean) {
            WebFilter.apply(this@ParentalAccessibilityService)
            reportWebFilter()
        }
    }

    private val webFilterReport = Runnable {
        val status = WebFilter.status(this)
        if (status == reportedWebFilter) return@Runnable
        reportedWebFilter = status
        networkExecutor.execute { postDeviceTelemetry() }
    }

    private fun currentBatteryLevel(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return -1
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    /**
     * "Wi-Fi (NomeDaRede)" / "Dados móveis" / "Sem conexão" — ler o SSID exige permissão
     * de localização (já concedida pra GPS), sem ela cai só em "Wi-Fi" sem o nome.
     */
    private fun currentNetworkDescription(): String {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "Desconhecido"
        val network = cm.activeNetwork ?: return "Sem conexão"
        val capabilities = cm.getNetworkCapabilities(network) ?: return "Sem conexão"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val ssid = currentWifiSsid()
                if (ssid != null) "Wi-Fi ($ssid)" else "Wi-Fi"
            }
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Dados móveis"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Conectado"
        }
    }

    private fun currentWifiSsid(): String? {
        if (!hasLocationPermission()) return null
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
            val ssid = wm.connectionInfo?.ssid ?: return null
            val cleaned = ssid.removePrefix("\"").removeSuffix("\"")
            if (cleaned.isBlank() || cleaned == "<unknown ssid>") null else cleaned
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Ack de um desbloqueio local por PIN (ver currentBlockReason/GuardianPrefs.setPinOverrideUntil) —
     * avisa o backend que o aparelho já foi liberado de verdade, pra o painel do pai
     * não continuar mostrando "Pausa Geral Ativa" quando na prática já foi resolvido.
     * Só limpa a flag local se o ack for confirmado; se a rede cair de novo no meio
     * do caminho, tenta de novo no próximo ciclo.
     */
    private fun ackPinUnlock() {
        if (postJson("/api/device/pin-unlock-ack", "{}")) {
            GuardianPrefs.setPendingPinUnlockAck(this, false)
        }
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    // Os pais marcaram lugares no mapa: a posição precisa ser atual para o aviso de saída valer.
    @Volatile private var watchPlaces = false
    private var lastFreshWifi: String? = null

    /**
     * Manda a posição pros pais. A que o sistema já tem guardada é de graça, mas pode ser de horas
     * atrás; quando está velha, mede de novo. Parado no mesmo Wi-Fi a criança não saiu do lugar,
     * então aí a medida vale por mais tempo e a bateria agradece.
     */
    private fun fetchLocationAndReport(forceFresh: Boolean) {
        if (!hasLocationPermission()) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val cached = bestLastKnownLocation(lm)
        val sameWifi = lastFreshWifi != null && currentBssid() == lastFreshWifi
        val limit = if (!watchPlaces) 10 * 60_000L else if (sameWifi) 5 * 60_000L else 90_000L
        if (!forceFresh && cached != null && ageOf(cached) < limit) {
            postLocation(cached)
            return
        }
        tickHandler.post { measureLocation(lm, cached) }
    }

    private fun ageOf(location: Location): Long {
        val age = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
        // Há GPS que preenche esse campo errado (medida "do futuro"): aí vale a hora comum.
        return if (age >= -5_000L) age.coerceAtLeast(0L) else (System.currentTimeMillis() - location.time).coerceAtLeast(0L)
    }

    private fun currentBssid(): String? = try {
        (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.bssid
            ?.takeIf { it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" }
    } catch (e: Exception) {
        null
    }

    private fun bestLastKnownLocation(lm: LocationManager): Location? {
        return locationProviders(lm)
            .mapNotNull { provider -> try { lm.getLastKnownLocation(provider) } catch (e: SecurityException) { null } }
            // Duas medidas quase da mesma hora: fica a mais precisa.
            .minByOrNull { ageOf(it) + (it.accuracy * 200).toLong() }
    }

    private fun locationProviders(lm: LocationManager): List<String> =
        listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null,
            LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER
        ).filter { try { lm.isProviderEnabled(it) } catch (e: Exception) { false } }

    // Só mexido na thread principal.
    private var measuring = false

    /**
     * Mede a posição agora. A da rede chega em segundos; se ela for imprecisa (na rua, sem Wi-Fi
     * por perto, erra centenas de metros), espera o GPS. Fica com a melhor das duas.
     */
    private fun measureLocation(lm: LocationManager, cached: Location?) {
        if (measuring) return
        val providers = locationProviders(lm)
        if (providers.isEmpty()) return
        measuring = true
        val wifi = currentBssid()
        var best: Location? = null
        // Com a tela apagada o processador dormiria antes de a resposta chegar.
        locationWakeLock.acquire(LOCATION_TIMEOUT_MS + 2_000L)
        lateinit var listener: LocationListener
        val finish = object : Runnable {
            override fun run() {
                if (!measuring) return
                measuring = false
                tickHandler.removeCallbacks(this)
                try { lm.removeUpdates(listener) } catch (e: SecurityException) { }
                val found = best
                if (found != null) lastFreshWifi = wifi
                val result = found ?: cached
                networkExecutor.execute {
                    if (result != null) postLocation(result)
                    if (locationWakeLock.isHeld) locationWakeLock.release()
                }
            }
        }
        listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val current = best
                if (current == null || location.accuracy < current.accuracy) best = location
                if (location.accuracy <= GOOD_ACCURACY_METERS) finish.run()
            }
            @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            providers.forEach { lm.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) }
        } catch (e: SecurityException) {
            // Permissão retirada no meio: termina com o que tiver.
        }
        // Dentro de prédio o GPS não melhora nunca: uma medida razoável já serve e poupa bateria.
        tickHandler.postDelayed({ if ((best?.accuracy ?: Float.MAX_VALUE) <= FAIR_ACCURACY_METERS) finish.run() }, LOCATION_TIMEOUT_MS / 3)
        tickHandler.postDelayed(finish, LOCATION_TIMEOUT_MS)
    }

    private val locationWakeLock by lazy {
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GuardianShield:posicao").apply { setReferenceCounted(false) }
    }

    private fun postLocation(location: Location) {
        val body = JSONObject()
            .put("latitude", location.latitude)
            .put("longitude", location.longitude)
            .put("accuracy", location.accuracy.toDouble())
            // Quando foi medida: a hora do aparelho identifica a medida, a idade diz se é atual.
            .put("fixTime", location.time)
            .put("ageMs", ageOf(location))
            .toString()
        postJson("/api/device/location-sync", body)
    }

    /** Por que a posição pode não estar chegando (os mesmos nomes de LOCATION_STATUSES no servidor). */
    private fun locationStatus(): String {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return when {
            !hasLocationPermission() -> "needs_permission"
            lm == null || locationProviders(lm).isEmpty() -> "off"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED -> "foreground_only"
            else -> "ok"
        }
    }

    /**
     * Motivo atual de bloqueio do aparelho, na prioridade PIN de emergência > Pausa Geral >
     * Horário de Dormir/Estudo > Tarefas pendentes > Tempo esgotado — usado tanto pelo
     * ticker (pra travar um app já aberto quando o motivo muda no meio da sessão) quanto
     * pelo onAccessibilityEvent (pra decidir travar antes de um app abrir). Retorna null
     * se nada estiver bloqueando.
     */
    private fun currentBlockReason(): Pair<String, String>? {
        return when {
            // Válvula de emergência: se o responsável digitou o PIN certo na tela de
            // bloqueio, suspende TODOS os motivos abaixo pelo tempo que ele escolheu
            // (10/20/30min, 1h ou personalizado — ver o seletor em LockOverlayService)
            // — não só Pausa Geral, senão o "liberado" vira mentira assim que bater o
            // horário de tarefa pendente ou tempo esgotado de novo.
            GuardianPrefs.isPinOverrideActive(this) -> null
            // Janela curta (poucos minutos) aberta pelo botão "Enviar Foto" da tela de
            // tarefas pendentes — sem isso, o próprio app de câmera do sistema seria
            // barrado de volta pra tela de bloqueio assim que abrisse.
            GuardianPrefs.isTaskSubmissionWindowActive(this) -> null
            GuardianPrefs.isPauseAllActive(this) ->
                "🔒 DISPOSITIVO BLOQUEADO" to "Pausa Geral Ativa.\nFale com seus pais para liberar o uso."
            // Horário de Dormir/Estudo — calculado pelo backend a cada poll (relógio do
            // servidor, não do celular, ver activeScheduleBlock em server.js). Mesma
            // prioridade/comportamento de Pausa Geral: bloqueia tudo, permite PIN de
            // emergência (allowPinUnlock=true logo abaixo em reevaluateBlockState).
            GuardianPrefs.isScheduledBlockActive(this) -> {
                val label = GuardianPrefs.scheduledBlockLabel(this) ?: "🔒 HORÁRIO BLOQUEADO"
                val endsAt = GuardianPrefs.scheduledBlockEndsAt(this)
                val message = if (endsAt != null) "Volta a liberar às $endsAt.\nFale com seus pais se for urgente." else "Fale com seus pais se for urgente."
                label to message
            }
            // Título/ícone diferentes dos outros motivos globais (📋 em vez de 🔒) e a
            // mensagem cita a(s) tarefa(s) específica(s) por nome — antes era um texto
            // genérico igual pra qualquer situação, fácil de confundir com Pausa Geral
            // (foi exatamente essa confusão que motivou essa mudança).
            GuardianPrefs.isTaskGateBlocking(this) -> {
                val pending = GuardianPrefs.parsedTodayTasks(this).filter { it.status != "approved" }
                val detail = when {
                    pending.size == 1 -> "Falta 1 tarefa: ${pending.first().title}."
                    pending.isEmpty() -> "Ainda há uma tarefa pendente de hoje."
                    else -> "Faltam ${pending.size} tarefas de hoje."
                }
                "📋 TAREFA PENDENTE" to "$detail\nComplete e envie a foto na lista abaixo para liberar o celular."
            }
            GuardianPrefs.isDailyLimitExceeded(this) ->
                "⏳ TEMPO ESGOTADO" to "Você já usou todo o tempo de tela de hoje.\nFale com seus pais para liberar mais tempo."
            else -> null
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        contentResolver.unregisterContentObserver(privateDnsObserver)
        findAlert.stop()
        tickRunnable?.let { tickHandler.removeCallbacks(it) }
        ruleSyncRunning = false
        if (screenStateReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (e: Exception) { /* já desregistrado */ }
            screenStateReceiverRegistered = false
        }
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val packageName = event.packageName?.toString() ?: return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val previousPackage = lastForegroundPackage

            // Teclado, câmera padrão do aparelho, diálogo de permissão ou folha de
            // "compartilhar com" que aparecem POR CIMA de um app já liberado como "sempre
            // disponível" (ex: digitar ou abrir a câmera dentro do WhatsApp) disparam esse
            // mesmo evento com o pacote DELES, não do WhatsApp — sem esse filtro,
            // reevaluateBlockState via isso como "a criança trocou pra um app não liberado"
            // e reexibia o bloqueio por cima do app que já estava liberado (bug relatado:
            // WhatsApp acessível, mas digitar/abrir câmera trazia a tela de bloqueio de
            // volta). Só ignora quando o app de origem era mesmo sempre-disponível — uma
            // troca de verdade pra outro app bloqueado continua bloqueando normalmente,
            // porque esse outro app nunca cai em isTransientHelperPackage.
            if (packageName != previousPackage &&
                previousPackage != null &&
                GuardianPrefs.alwaysAvailablePackages(this).contains(previousPackage) &&
                isTransientHelperPackage(packageName)
            ) {
                return
            }

            // No modo "na tela inicial", teclado, barra de notificações e diálogos do sistema
            // não contam como troca de app (senão voltar pra Home fecharia o teclado).
            if (previousPackage != null && packageName != previousPackage && GuardianPrefs.isHomeLock(this) &&
                isTransientHelperPackage(packageName)
            ) {
                return
            }

            // Só registra no histórico numa troca de app DE VERDADE (evita duplicar a
            // cada evento de acessibilidade solto dentro do mesmo app — diálogos,
            // trocas de tela internas etc. também disparam TYPE_WINDOW_STATE_CHANGED).
            // Exclui o próprio GuardianShield: "voltou pra Home" não é um app que o pai
            // precisa ver no histórico de uso.
            if (packageName != previousPackage && packageName != this.packageName) {
                val openedAt = System.currentTimeMillis()
                historyExecutor.execute { GuardianPrefs.recordAppOpened(this, packageName, getAppNameFromPackage(packageName), openedAt) }
            }
            lastForegroundPackage = packageName
            reevaluateBlockState()
        }
    }

    /**
     * Teclado (IME padrão) e câmera padrão do aparelho são resolvidos em runtime — funciona
     * em qualquer fabricante/app padrão escolhido pelo usuário, sem precisar listar pacote
     * por pacote (ex: teclado da Samsung, Gboard, câmera da Samsung etc.). O resto vem da
     * lista fixa SYSTEM_HELPER_PACKAGES.
     */
    private fun isTransientHelperPackage(packageName: String): Boolean {
        if (packageName in SYSTEM_HELPER_PACKAGES) return true
        if (packageName == defaultInputMethodPackage()) return true
        if (packageName == defaultCameraPackage()) return true
        return false
    }

    private fun defaultInputMethodPackage(): String? {
        val value = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        } catch (e: Exception) {
            null
        }
        if (value.isNullOrBlank()) return null
        return value.substringBefore('/').ifBlank { null }
    }

    private fun defaultCameraPackage(): String? {
        return try {
            packageManager.resolveActivity(Intent(MediaStore.ACTION_IMAGE_CAPTURE), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Decide se o app atualmente em 1º plano (lastForegroundPackage) deve estar bloqueado
     * e mostra/esconde a sobreposição de acordo. Chamado tanto por eventos reais de troca
     * de janela quanto pelo ticker de 1min — o ticker é o que garante que um desbloqueio
     * (ou bloqueio) decidido pelo pai enquanto a criança fica parada no mesmo app (sem
     * gerar novo evento de acessibilidade) seja detectado mesmo assim.
     */
    private fun reevaluateBlockState() {
        val packageName = lastForegroundPackage ?: return

        // Sem pareamento, nada bloqueia (despareado pelo pai, ou ainda não pareado).
        if (!GuardianPrefs.isPaired(this)) {
            hideOverlay()
            return
        }

        // Apps marcados pelo pai como "sempre disponível" (ver GuardianPrefs.alwaysAvailablePackages)
        // furam TODOS os bloqueios — Pausa Geral, tarefas pendentes, tempo esgotado e
        // bloqueio individual — por isso essa checagem vem antes de qualquer outra e
        // sempre libera o app na hora, mesmo em meio a um bloqueio global ativo.
        if (GuardianPrefs.alwaysAvailablePackages(this).contains(packageName)) {
            hideOverlay()
            return
        }

        // A Home/Gaveta nativas (pacote do próprio GuardianShield) NÃO têm mais exceção
        // especial: um bloqueio geral ativo (Pausa Geral, horário, tarefas pendentes,
        // tempo esgotado) cobre a Home/Gaveta igual cobre qualquer outro app — apertar o
        // botão Home ou tentar abrir a gaveta durante um bloqueio volta a mostrar a tela
        // de bloqueio, não escapa pra trás dela. Segue o fluxo normal aqui embaixo (a
        // Home só passa incólume quando NENHUM motivo de bloqueio está ativo).

        // Ligação de emergência pedida pelo botão: o discador passa por cima de qualquer bloqueio.
        if (packageName in dialerPackages() && (GuardianPrefs.isEmergencyCallAllowed(this) || isInCall())) {
            hideOverlay()
            return
        }

        val blockReason = currentBlockReason()
        val blockedPackagesSet = GuardianPrefs.blockedPackages(this)
        val isBlocked = blockedPackagesSet.contains(packageName) || isPackageBlockedFallback(packageName, blockedPackagesSet)

        Log.d("GuardianShield", "App em 1º plano: $packageName | Bloqueio: ${blockReason?.first ?: "nenhum"} | Bloqueados: $blockedPackagesSet")

        if (GuardianPrefs.isHomeLock(this) && (blockReason != null || isBlocked)) {
            lockOnHome(packageName, blockReason?.first, isBlocked)
            return
        }

        // 0. Configurações do Android (com.android.settings) continuam SEMPRE alcançáveis
        // em meio a qualquer bloqueio — geral ou individual — desde que o PIN dos pais seja
        // digitado ali mesmo, ou até que o pai libere pelo app. Sem essa exceção, um
        // bloqueio travado de verdade (regra esquecida ligada, ou um bug) não teria como
        // ser corrigido no próprio aparelho — nem pra revogar autorização do adb, nem pra
        // desligar a Acessibilidade se precisar (foi exatamente o que aconteceu num teste).
        // allowPinUnlock=true incondicional aqui, mesmo quando o motivo normal do bloqueio
        // não permitiria PIN (ex: app individual bloqueado) — Configurações é sempre exceção.
        if (packageName in SETTINGS_PACKAGES && (blockReason != null || isBlocked)) {
            val message = if (GuardianPrefs.hasUnlockPinConfigured(this))
                "Digite o PIN dos seus pais pra continuar, ou peça pra eles liberarem pelo app."
            else
                "Peça pra seus pais liberarem pelo app do GuardianShield (nenhum PIN foi configurado ainda)."
            showOverlay("🔧 CONFIGURAÇÕES PROTEGIDAS", message, allowPinUnlock = true, iconType = "settings")
            bringGuardianShieldToFront()
            return
        }

        // 1. Se algum motivo global estiver bloqueando (Pausa Geral, tarefas pendentes
        // ou tempo esgotado), nenhum app pode ser aberto (exceto o próprio Guardian Shield).
        // allowPinUnlock=true aqui: é exatamente esse tipo de bloqueio que o PIN de
        // emergência resolve (ver currentBlockReason).
        if (blockReason != null) {
            val (title, message) = blockReason
            Log.w("GuardianShield", "Bloqueio ativo! Forçando sobreposição para $packageName")
            // O motivo específico "tarefas pendentes" ganha a lista de tarefas + botão
            // de enviar foto na sobreposição (ver LockOverlayService) — os outros dois
            // motivos globais (Pausa Geral, tempo esgotado) não têm o que mostrar aqui.
            val isTaskGate = GuardianPrefs.isTaskGateBlocking(this)
            showOverlay(title, message, allowPinUnlock = true, allowTaskSubmission = isTaskGate, iconType = if (isTaskGate) "tasks" else "lock")
            bringGuardianShieldToFront()
            return
        }

        // 2. Sem bloqueio global, verifica se o aplicativo em 1º plano está bloqueado
        // individualmente. allowPinUnlock=false aqui: o PIN de emergência é pra
        // destravar o aparelho, não pra liberar um app específico que o pai escolheu
        // bloquear de propósito (ver currentBlockReason, que não olha pra isso).
        if (isBlocked) {
            Log.w("GuardianShield", "App Bloqueado Detectado: $packageName. Exibindo tela de bloqueio do app!")
            val appLabel = getAppNameFromPackage(packageName)
            showOverlay("$appLabel bloqueado", "Esse aplicativo foi bloqueado pelos seus pais.", allowPinUnlock = false, iconType = "blocked")
            bringGuardianShieldToFront()
        } else {
            // App permitido (ou o bloqueio acabou de ser removido pelo pai) — remove a
            // sobreposição se estiver visível.
            hideOverlay()
        }
    }

    /**
     * Modo "na tela inicial": nada de tela cheia. Qualquer outro app volta pra Home, que
     * mostra os apps travados e os botões de liberar (ver LauncherHomeActivity).
     */
    private fun lockOnHome(target: String, reason: String?, individuallyBlocked: Boolean) {
        if (target == packageName) {
            // Folha aberta pelos botões da Home (PIN, padrão, pedido, quiz) continua na tela.
            if (!LockOverlayService.manual) hideOverlay()
            return
        }
        if (isTransientHelperPackage(target)) return
        // Vídeo em janela flutuante ficaria tocando por cima da Home: aí só a tela cheia resolve.
        if (reason != null && hasPictureInPicture()) {
            showOverlay(reason, "Feche o vídeo para continuar.", allowPinUnlock = true)
            return
        }
        val message = if (individuallyBlocked && reason == null) {
            "${getAppNameFromPackage(target)} foi bloqueado pelos seus pais"
        } else {
            GuardianPrefs.currentGlobalBlockLabel(this) ?: "Celular bloqueado"
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        bringGuardianShieldToFront()
    }

    private fun hasPictureInPicture(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && try {
            windows.any { it.isInPictureInPictureMode }
        } catch (e: Exception) {
            false
        }

    private fun dialerPackages(): Set<String> {
        val default = (getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager)?.defaultDialerPackage
        return setOfNotNull(default, "com.android.server.telecom", "com.android.incallui", "com.samsung.android.incallui")
    }

    private fun isInCall(): Boolean =
        (getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.mode == android.media.AudioManager.MODE_IN_CALL

    /**
     * Camada de segurança sobre o Set.contains exato (case-sensitive) acima — só cobre uma
     * comparação insensível a maiúsculas/minúsculas, caso algum evento de acessibilidade
     * estranho traga o pacote com uma grafia diferente da instalada.
     *
     * NÃO faz mais comparação por substring ("tiktok"/"instagram"/"youtube"/"freefire" no
     * meio do nome do pacote, como antes) — removido de propósito: blockedPackages sempre
     * chega aqui como o nome de pacote REAL e completo que o pai escolheu na lista de apps
     * sincronizada do próprio aparelho da criança (ver postInstalledApps acima e
     * AppsFragment no parent-app-native, que só oferece pra bloquear apps que já vieram
     * desse apps-sync) — nunca um termo solto tipo "tiktok". A heurística de substring só
     * trazia risco de SUPERBLOQUEAR apps que o pai nunca escolheu: bloquear "youtube" batia
     * também no YouTube Music e no YouTube Kids, que são pacotes totalmente diferentes.
     */
    private fun isPackageBlockedFallback(pkg: String, blockedSet: Set<String>): Boolean =
        blockedSet.any { it.equals(pkg, ignoreCase = true) }

    private fun getAppNameFromPackage(packageName: String): String {
        return try {
            val pm = packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            if (packageName.contains("musically") || packageName.contains("tiktok")) "TikTok"
            else if (packageName.contains("instagram")) "Instagram"
            else if (packageName.contains("youtube")) "YouTube"
            else "selecionado"
        }
    }

    // Assinatura do último "mostra" enviado — o mesmo bloqueio reavaliado de novo (cada troca
    // de janela, cada tick, cada sincronização) não precisa reenviar nada pro serviço.
    private var lastOverlaySignature: String? = null

    private fun showOverlay(title: String, message: String, allowPinUnlock: Boolean, allowTaskSubmission: Boolean = false, iconType: String = "lock") {
        val signature = "$title|$message|$allowPinUnlock|$allowTaskSubmission|$iconType"
        if (LockOverlayService.showing && signature == lastOverlaySignature) return
        lastOverlaySignature = signature
        val overlayIntent = Intent(this, LockOverlayService::class.java)
        overlayIntent.action = "SHOW_OVERLAY"
        overlayIntent.putExtra("title", title)
        overlayIntent.putExtra("message", message)
        overlayIntent.putExtra("allowPinUnlock", allowPinUnlock)
        overlayIntent.putExtra("allowTaskSubmission", allowTaskSubmission)
        overlayIntent.putExtra("iconType", iconType)
        startService(overlayIntent)
    }

    private fun hideOverlay() {
        lastOverlaySignature = null
        if (!LockOverlayService.showing) return
        val overlayIntent = Intent(this, LockOverlayService::class.java)
        overlayIntent.action = "HIDE_OVERLAY"
        startService(overlayIntent)
    }

    /**
     * Traz a Home nativa pra frente — é o "lugar seguro" pra onde a criança deve voltar
     * quando um app é bloqueado (e rede de segurança pro caso da sobreposição não
     * conseguir aparecer, ex: permissão SYSTEM_ALERT_WINDOW revogada — pelo menos o app
     * bloqueado sai do 1º plano mesmo assim). A própria Home, ao vir pra frente, passa
     * de novo por reevaluateBlockState (novo evento de acessibilidade) e mostra a
     * sobreposição por cima dela também, já que ela não tem mais exceção especial.
     */
    private fun bringGuardianShieldToFront() {
        // Já está num app nosso (Home/painel por baixo da tela de bloqueio): nada a fazer —
        // relançar a Home a cada reavaliação só a fazia redesenhar à toa.
        if (lastForegroundPackage == packageName) return
        val intent = Intent(this, LauncherHomeActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        startActivity(intent)
    }

    override fun onInterrupt() {
        Log.e("GuardianShield", "Serviço de acessibilidade interrompido.")
    }
}
