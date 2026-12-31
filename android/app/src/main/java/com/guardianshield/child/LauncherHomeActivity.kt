package com.guardianshield.child

import com.guardianshield.child.util.Ui
import com.guardianshield.child.services.LockOverlayService
import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.GestureDetectorCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.guardianshield.child.model.AppEntry
import com.guardianshield.child.util.AppRepository
import com.guardianshield.child.services.ParentalAccessibilityService
import com.guardianshield.child.util.GuardianPrefs
import com.guardianshield.child.util.QuizPrefs
import com.guardianshield.child.widget.MascotView
import com.guardianshield.child.widget.blockClip
import com.guardianshield.child.widget.AppDrawerView
import com.guardianshield.child.widget.AppMenu
import com.guardianshield.child.util.PermissionWatchdog
import com.guardianshield.child.util.ServerConfig
import com.guardianshield.child.util.VideoTransform
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * Tela inicial (Home) nativa do GuardianShield: relógio, papel de parede real do aparelho
 * (ou vídeo animado, se o usuário escolher um — toca só aqui, mudo, e é liberado assim que
 * a Home sai de primeiro plano), status de bateria/tempo restante e uma grade com quantos
 * apps o usuário quiser fixar (arrastável pra reordenar, colunas e cores personalizáveis).
 * Arrastar pra cima ou tocar na alça abre a gaveta com todos os apps.
 * 100% Views nativas (sem WebView) — o app Capacitor/React fica só para pareamento/config.
 */
class LauncherHomeActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private var apps: List<AppEntry> = emptyList()
    private lateinit var workspace: HomeWorkspace
    // Ícones na grade, por chave ("app:<pacote>" / "folder:<id>") — reaproveitados entre
    // redesenhos em vez de inflar tudo de novo.
    private val iconViews = mutableMapOf<String, View>()
    private lateinit var iconMenu: AppMenu
    private lateinit var drawer: AppDrawerView
    private var homeFullWarned = false

    private val Int.dp: Int
        get() = (this * resources.displayMetrics.density).toInt()

    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var emergencyCallButton: ImageButton
    private lateinit var permissionWarningBanner: TextView
    private lateinit var drawerHandle: View
    private lateinit var videoWallpaper: TextureView


    // --- Vídeo de fundo: só existe enquanto a Home está em primeiro plano ---
    private var mediaPlayer: MediaPlayer? = null

    // --- Tarefas diárias: captura/envio da foto de comprovação (a lista fica em "Meu tempo") ---
    private var pendingPhotoTaskId: String? = null
    private var pendingPhotoUri: Uri? = null
    private val taskSubmitExecutor = Executors.newSingleThreadExecutor()

    // Best-effort: se a criança/pai negar, o PermissionWatchdog simplesmente não consegue
    // mostrar a notificação (sem crash, ver runCheckAndNotify) e o banner pulsante da Home
    // continua sendo o único aviso — não insiste pedindo de novo depois de uma negativa.
    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val takeTaskPhotoLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        // De volta da câmera (com foto ou cancelado) — a janela de exceção do bloqueio
        // (GuardianPrefs.setTaskSubmissionAllowedUntil, aberta pela tela de bloqueio em
        // LockOverlayService.startTaskCameraFlow) só existia pra deixar o app de câmera
        // abrir sem ser barrado de volta. Encerra na hora, em vez de esperar o tempo
        // máximo (3min) passar sozinho — enviar a foto NÃO aprova a tarefa, só manda
        // pro pai revisar, então o bloqueio deve voltar a valer imediatamente.
        GuardianPrefs.setTaskSubmissionAllowedUntil(this, 0L)
        val taskId = pendingPhotoTaskId
        val uri = pendingPhotoUri
        pendingPhotoTaskId = null
        pendingPhotoUri = null
        if (success && taskId != null && uri != null) {
            submitTaskPhoto(taskId, uri)
        }
    }

    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            updateEmergencyButton()
            // Horário bloqueado ou liberação que venceu mudam o bloqueio sem gravar nada novo.
            if (lockLabel() != shownLockLabel) refreshHomeGrid()
            clockHandler.postDelayed(this, 30_000)
        }
    }

    // Chaves que mudam o tempo todo em segundo plano mas não aparecem na Home (histórico de
    // apps a enviar, minijogo da tela de bloqueio, cache de servidor…) — antes qualquer
    // gravação dessas redesenhava a Home inteira.
    private val keysIgnoredByHome = setOf(
        "appUsageHistoryQueue", "lastWorkingServerUrl", "selectedCatIndex", "lockAccentThemeIndex",
        "lowTimeWarningShownDate", "taskSubmissionAllowedUntil", "pendingPinUnlockAck", "dismissedUpdateSha",
        "pinOverrideLeftMillis", "pinOverrideMarkElapsed", "deviceToken", "emergencyCallAllowedUntil"
    )

    // Uma sincronização grava várias chaves de uma vez — agrupa num redesenho só.
    private val refreshHomeGridRunnable = Runnable { refreshHomeGrid() }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in keysIgnoredByHome || key.startsWith("cat_")) return@OnSharedPreferenceChangeListener
        runOnUiThread {
            when (key) {
                "homeGridColumns" -> applyGridColumns()
                "themeColorStart", "themeColorEnd" -> applyThemeColors()
                "homeVideoWallpaperUri" -> setupVideoWallpaper()
                else -> {
                    clockHandler.removeCallbacks(refreshHomeGridRunnable)
                    clockHandler.postDelayed(refreshHomeGridRunnable, 120)
                }
            }
        }
    }

    // Lista de apps montada fora da thread principal (ver AppRepository.cachedIfFresh).
    private val appLoader = Executors.newSingleThreadExecutor()

    /**
     * Dispara em qualquer desinstalação no aparelho (pelo menu de contexto acima, pelas
     * Configurações do sistema, ou por qualquer outro caminho) — recarrega a lista real
     * de apps e tira o ícone da Home na hora, em vez de deixar um ícone morto até a
     * criança reabrir o launcher e notar que ele não funciona mais.
     */
    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            AppRepository.invalidate()
            refreshInstalledAppsAndGrid()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_launcher_home)

        prefs = GuardianPrefs.of(this)

        clockText = findViewById(R.id.clockText)
        dateText = findViewById(R.id.dateText)
        emergencyCallButton = findViewById(R.id.emergencyCallButton)
        permissionWarningBanner = findViewById(R.id.permissionWarningBanner)
        drawerHandle = findViewById(R.id.drawerHandle)
        workspace = findViewById(R.id.homeWorkspace)
        videoWallpaper = findViewById(R.id.videoWallpaper)
        iconMenu = AppMenu(this)
        drawer = findViewById(R.id.appDrawer)
        drawer.onLaunch = { app, source -> AppRepository.launch(this, app.packageName, source) }
        drawer.onLongPress = { app, anchor -> showAppMenu(app, anchor) }
        ViewCompat.setOnApplyWindowInsetsListener(drawer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        val contentColumn = findViewById<LinearLayout>(R.id.contentColumn)
        // Modo tela cheia (edge-to-edge): o wallpaper ocupa a tela toda, mas o conteúdo
        // precisa respeitar a barra de status e a de navegação pra não ficar cortado.
        ViewCompat.setOnApplyWindowInsetsListener(contentColumn) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, bars.top, view.paddingRight, bars.bottom)
            insets
        }

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, PainelActivity::class.java))
        }
        emergencyCallButton.setOnClickListener { callEmergencyNumber() }
        findViewById<ImageButton>(R.id.paletteButton).setOnClickListener {
            startActivity(Intent(this, CustomizeActivity::class.java))
        }
        // O padding de cima/baixo já vem dos insets; a gaveta precisa recebê-los também.
        ViewCompat.requestApplyInsets(window.decorView)

        // A alça responde tanto a um toque simples quanto a arrastar pra cima. Precisa ser
        // um detector PRÓPRIO (não um OnClickListener separado): ter os dois num mesmo View
        // faz o toque "sumir" — o OnTouchListener consome o ACTION_DOWN pra rastrear o
        // gesto e o clique normal nunca chega a disparar.
        val drawerHandleDetector = GestureDetectorCompat(this, SwipeUpListener(treatTapAsSwipe = true) { openDrawer() })
        drawerHandle.setOnTouchListener { _, event -> drawerHandleDetector.onTouchEvent(event) }

        // Arrastar pra cima em qualquer outro lugar da Home também abre a gaveta — ver
        // dispatchTouchEvent.
        swipeSlopPx = 40 * resources.displayMetrics.density

        setupWorkspace()

        applyGridColumns()
        applyThemeColors()
        refreshInstalledAppsAndGrid()
        setupVideoWallpaper()
        handleTaskCameraIntentExtra(intent)

        // Liga o watchdog externo de permissões (ver PermissionWatchdog) — redundante de
        // propósito com a chamada em ParentalAccessibilityService.onServiceConnected, pra
        // cobrir também o caso de a Home ser a primeira coisa a abrir depois de uma
        // instalação nova, antes mesmo da Acessibilidade ter sido concedida ainda.
        PermissionWatchdog.scheduleRepeating(this)
        PermissionWatchdog.runCheckAndNotify(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // A Activity é singleTask (ver AndroidManifest), então re-lançamentos (ex: pela
    // tela de bloqueio, ou por bringGuardianShieldToFront no ParentalAccessibilityService)
    // caem aqui em vez de recriar a Activity.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Início com o PIN/padrão/pedido abertos pelos botões da Home: fecha a folha.
        if (LockOverlayService.manual) startService(Intent(this, LockOverlayService::class.java).setAction("HIDE_OVERLAY"))
        // Botão Início com a gaveta ou o menu abertos: volta pra tela inicial limpa.
        iconMenu.dismiss()
        drawer.close()
        handleTaskCameraIntentExtra(intent)
    }

    /**
     * Disparado pela tela de bloqueio (LockOverlayService.startTaskCameraFlow) quando
     * a criança toca em "Enviar Foto" numa tarefa pendente — abre a câmera direto pra
     * essa tarefa, sem precisar navegar até o widget de tarefas da Home (que fica
     * coberto pela sobreposição de bloqueio enquanto o bloqueio segue ativo). Reusa
     * launchTaskCamera, a mesma função que o toque num card do widget já usa.
     */
    private fun handleTaskCameraIntentExtra(intent: Intent) {
        intent.getStringExtra("openTaskCameraForId")?.let { taskId ->
            intent.removeExtra("openTaskCameraForId")
            launchTaskCamera(taskId)
        }
    }

    override fun onResume() {
        super.onResume()
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        val packageFilter = IntentFilter(Intent.ACTION_PACKAGE_REMOVED).apply { addDataScheme("package") }
        registerReceiver(packageChangeReceiver, packageFilter)
        clockHandler.post(clockTick)
        // A lista de apps pode ter mudado enquanto a Home estava em segundo plano (app
        // instalado/desinstalado por fora) — recarrega sempre que a Home volta a aparecer,
        // além de reagir na hora via packageChangeReceiver enquanto está em primeiro plano.
        applyGridColumns()
        applyThemeColors()
        refreshInstalledAppsAndGrid()
        setupVideoWallpaper()
    }

    override fun onPause() {
        super.onPause()
        workspace.stopWidgetEdit()
        iconMenu.dismiss()
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        try {
            unregisterReceiver(packageChangeReceiver)
        } catch (e: IllegalArgumentException) {
            // já estava desregistrado, nada a fazer
        }
        clockHandler.removeCallbacks(clockTick)
        // O vídeo só deve tocar com a Home em primeiro plano — libera o player assim que
        // sair (abrir a gaveta, o painel de config, ou minimizar), pra não gastar CPU/bateria.
        releaseVideoPlayback()
    }

    override fun onStop() {
        super.onStop()
        drawer.close()
    }

    // A Home não fecha com o botão Voltar — igual a qualquer launcher de verdade
    override fun onBackPressed() {
        when {
            iconMenu.isOpen -> iconMenu.dismiss()
            drawer.isOpen -> drawer.close()
            else -> workspace.stopWidgetEdit()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        taskSubmitExecutor.shutdown()
        appLoader.shutdown()
    }

    private fun openDrawer() {
        iconMenu.dismiss()
        drawer.open()
    }

    // ============================== GAVETA: gesto de arrastar ==============================

    private var swipeSlopPx = 0f
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeTracking = false
    private var swipeConsumed = false

    /**
     * Arrastar pra cima em qualquer ponto da Home abre a gaveta, como nos launchers do
     * Android. Fica de fora enquanto a grade está ocupada (toque e segure, ícone sendo
     * arrastado, widget em edição — ver HomeWorkspace.isBusy). Quando o gesto vira
     * "abrir gaveta", os filhos recebem CANCEL — nada de toque fantasma num ícone.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = ev.rawX
                swipeStartY = ev.rawY
                swipeConsumed = false
                swipeTracking = !workspace.isBusy && !drawer.isOpen && !iconMenu.isOpen
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeConsumed) return true
                if (swipeTracking && !workspace.isBusy && !iconMenu.isOpen) {
                    val dy = ev.rawY - swipeStartY
                    val dx = ev.rawX - swipeStartX
                    if (dy < -swipeSlopPx && abs(dy) > abs(dx) * 1.5f) {
                        swipeTracking = false
                        swipeConsumed = true
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        openDrawer()
                        return true
                    }
                    if (abs(dx) > swipeSlopPx * 1.5f || dy > swipeSlopPx) swipeTracking = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swipeTracking = false
                if (swipeConsumed) {
                    swipeConsumed = false
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Detecta "arrastar pra cima" tanto por velocidade (fling rápido, gesto real de dedo)
     * quanto por distância acumulada (arrasto mais devagar) — assim funciona tanto num
     * toque humano normal quanto num arrasto mais lento/deliberado. Quando [treatTapAsSwipe]
     * é true (usado na alça da gaveta), um toque simples também dispara [onSwipeUp].
     */
    private class SwipeUpListener(
        private val treatTapAsSwipe: Boolean,
        private val onSwipeUp: () -> Unit
    ) : GestureDetector.SimpleOnGestureListener() {
        private var triggered = false

        override fun onDown(e: MotionEvent): Boolean {
            triggered = false
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e1 == null || triggered) return false
            val deltaY = e2.y - e1.y
            if (deltaY < -120 && abs(deltaY) > abs(e2.x - e1.x)) {
                triggered = true
                onSwipeUp()
                return true
            }
            return false
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (e1 == null || triggered) return false
            val deltaY = e2.y - e1.y
            if (deltaY < -80 && abs(velocityY) > 300 && abs(deltaY) > abs(e2.x - e1.x)) {
                triggered = true
                onSwipeUp()
                return true
            }
            return false
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!treatTapAsSwipe || triggered) return false
            triggered = true
            onSwipeUp()
            return true
        }
    }

    // ============================== GRADE DA HOME (células) ==============================

    private fun setupWorkspace() {
        workspace.columns = GuardianPrefs.homeGridColumns(this)
        workspace.listener = object : HomeWorkspace.Listener {
            override fun onIconLongPress(view: View, key: String) = showIconMenu(view, key)
            override fun onIconDragStarted(key: String) = iconMenu.dismiss()
            override fun onIconDropped(key: String, cellX: Int, cellY: Int, targetKey: String?): Boolean =
                dropIcon(key, cellX, cellY, targetKey)
            override fun onWidgetEditStarted(key: String) {}
            override fun onWidgetChanged(key: String, cell: HomeWorkspace.Cell) {}
            override fun onEmptyLongPress() { startActivity(Intent(this@LauncherHomeActivity, CustomizeActivity::class.java)) }
            override fun onLayoutGridChanged(columns: Int, rows: Int) {
                if (apps.isNotEmpty()) renderWorkspace(apps.associateBy { it.packageName }, persist = true)
            }
        }
    }

    private fun keyFor(item: GuardianPrefs.HomeItem): String = when (item) {
        is GuardianPrefs.HomeItem.AppItem -> "app:" + item.packageName
        is GuardianPrefs.HomeItem.FolderItem -> "folder:" + item.id
    }

    /**
     * Encaixa tudo nas células: widgets primeiro (posição salva, ou a padrão), depois os
     * ícones na posição salva — ou na 1ª célula livre se não tiver uma (recém-fixado) ou se
     * a salva estiver ocupada/fora da grade (ex: menos colunas agora). [persist] grava as
     * posições novas; false na 1ª pintura rápida, com a lista de apps ainda parcial.
     */
    private fun renderWorkspace(appsByPackage: Map<String, AppEntry>, persist: Boolean) {
        val cols = workspace.columns
        val rows = workspace.rows
        if (rows == 0) return // ainda não mediu; onLayoutGridChanged chama de novo
        val saved = GuardianPrefs.homePositions(this)
        val positions = saved.filterKeys { !it.startsWith("widget:") }.toMutableMap()
        val occupied = mutableListOf<HomeWorkspace.Cell>()

        fun clamp(c: HomeWorkspace.Cell, minW: Int, minH: Int): HomeWorkspace.Cell {
            val w = c.w.coerceIn(minOf(minW, cols), cols)
            val h = c.h.coerceIn(minOf(minH, rows), rows)
            return HomeWorkspace.Cell(c.x.coerceIn(0, cols - w), c.y.coerceIn(0, rows - h), w, h)
        }

        val blocked = GuardianPrefs.blockedPackages(this)
        // No modo "na tela inicial", qualquer bloqueio geral trava todos os ícones.
        val paused = GuardianPrefs.allAppsLocked(this)
        // Com o painel de bloqueio a grade encolhe: não gravar as posições provisórias.
        val persist = persist && lockLabel() == null
        val alwaysAvailable = GuardianPrefs.alwaysAvailablePackages(this)
        val items = GuardianPrefs.homeLayout(this)
        val liveKeys = mutableSetOf<String>()
        var skipped = 0

        for (item in items) {
            val key = keyFor(item)
            val view = when (item) {
                is GuardianPrefs.HomeItem.AppItem -> {
                    val app = appsByPackage[item.packageName] ?: continue
                    bindAppIcon(key, app, (paused || app.packageName in blocked) && app.packageName !in alwaysAvailable, app.packageName in alwaysAvailable)
                }
                is GuardianPrefs.HomeItem.FolderItem -> {
                    val folderApps = item.packages.mapNotNull { appsByPackage[it] }
                    if (folderApps.isEmpty()) continue
                    bindFolderIcon(key, item, folderApps)
                }
            }
            var cell = saved[key]?.let { HomeWorkspace.Cell(it[0], it[1], 1, 1) }
            if (cell == null || cell.x >= cols || cell.y >= rows || occupied.any { it.overlaps(cell!!) }) {
                val free = workspace.firstFreeCell(occupied)
                if (free == null) {
                    skipped++
                    view.visibility = View.GONE
                    liveKeys.add(key)
                    continue
                }
                cell = HomeWorkspace.Cell(free.first, free.second, 1, 1)
            }
            view.visibility = View.VISIBLE
            (view.layoutParams as HomeWorkspace.LayoutParams).cell = cell
            occupied.add(cell)
            positions[key] = intArrayOf(cell.x, cell.y, 1, 1)
            liveKeys.add(key)
        }

        // Ícones que saíram da Home (desafixados, pasta desfeita, app desinstalado).
        (iconViews.keys - liveKeys).forEach { key ->
            iconViews.remove(key)?.let { workspace.removeView(it) }
            if (persist) positions.remove(key)
        }
        workspace.requestLayout()

        if (persist && positions.keys.any { k -> !saved.containsKey(k) || !saved[k]!!.contentEquals(positions[k]) } || persist && positions.size != saved.size) {
            GuardianPrefs.setHomePositions(this, positions)
        }
        if (persist && skipped > 0 && !homeFullWarned) {
            homeFullWarned = true
            Toast.makeText(this, "A tela inicial está cheia: $skipped app(s) ficaram só na gaveta.", Toast.LENGTH_LONG).show()
        }
        if (skipped == 0) homeFullWarned = false
    }

    private fun bindAppIcon(key: String, app: AppEntry, blocked: Boolean, alwaysAvailable: Boolean): View {
        val view = iconViews.getOrPut(key) {
            layoutInflater.inflate(R.layout.item_app_icon, workspace, false).also {
                it.tag = HomeGridAdapter.AppViewHolder(it)
                workspace.addView(it, HomeWorkspace.LayoutParams(HomeWorkspace.Cell(0, 0, 1, 1), key, isWidget = false))
            }
        }
        (view.tag as HomeGridAdapter.AppViewHolder).bind(
            app, blocked, alwaysAvailable, false,
            { entry, icon -> AppRepository.launch(this, entry.packageName, icon) }, { _, _ -> }
        )
        disableChildLongPress(view, R.id.iconFrame)
        return view
    }

    private fun bindFolderIcon(key: String, folder: GuardianPrefs.HomeItem.FolderItem, folderApps: List<AppEntry>): View {
        val view = iconViews.getOrPut(key) {
            layoutInflater.inflate(R.layout.item_folder_icon, workspace, false).also {
                it.tag = HomeGridAdapter.FolderViewHolder(it)
                workspace.addView(it, HomeWorkspace.LayoutParams(HomeWorkspace.Cell(0, 0, 1, 1), key, isWidget = false))
            }
        }
        (view.tag as HomeGridAdapter.FolderViewHolder).bind(folder, folderApps, false, { showFolderContents(it) }, { })
        disableChildLongPress(view, R.id.folderFrame)
        return view
    }

    /** Toque e segure é tratado pela grade (HomeWorkspace), não pelo ícone. */
    private fun disableChildLongPress(view: View, frameId: Int) {
        view.setOnLongClickListener(null)
        view.isLongClickable = false
        view.findViewById<View>(frameId)?.let {
            it.setOnLongClickListener(null)
            it.isLongClickable = false
        }
    }

    private fun showAppMenu(app: AppEntry, anchor: View) {
        val always = app.packageName in GuardianPrefs.alwaysAvailablePackages(this)
        // "Pedir liberação" é para app bloqueado um a um; no bloqueio geral, use os botões da Home.
        val blocked = !always && (GuardianPrefs.allAppsLocked(this) || app.packageName in GuardianPrefs.blockedPackages(this))
        iconMenu.showForApp(anchor, app, app.packageName in GuardianPrefs.pinnedHomeApps(this), blocked) {
            refreshHomeGrid()
        }
    }

    /** Menu do toque e segure num ícone da Home. Se o dedo andar, o menu fecha e o ícone
     * passa a ser arrastado (ver HomeWorkspace). */
    private fun showIconMenu(view: View, key: String) {
        if (key.startsWith("app:")) {
            apps.firstOrNull { it.packageName == key.removePrefix("app:") }?.let { showAppMenu(it, view) }
            return
        }
        val folderId = key.removePrefix("folder:")
        val folder = GuardianPrefs.homeLayout(this).filterIsInstance<GuardianPrefs.HomeItem.FolderItem>().find { it.id == folderId }
        iconMenu.show(view, folder?.name ?: "Pasta", null, listOf(
            AppMenu.Item(R.drawable.gp_pattern, "Abrir") { folder?.let { showFolderContents(it) } },
            AppMenu.Item(R.drawable.gp_minus, "Desfazer pasta") { dissolveFolder(folderId) }
        ))
    }

    /** Soltou um ícone arrastado: célula vazia = só muda de lugar; em cima de outro ícone =
     * vira pasta (app+app) ou entra na pasta (app+pasta). Pasta em cima de pasta não junta. */
    private fun dropIcon(key: String, cellX: Int, cellY: Int, targetKey: String?): Boolean {
        val positions = GuardianPrefs.homePositions(this).toMutableMap()
        if (targetKey == null) {
            positions[key] = intArrayOf(cellX, cellY, 1, 1)
            GuardianPrefs.setHomePositions(this, positions)
            renderWorkspace(apps.associateBy { it.packageName }, persist = true)
            return true
        }
        val items = GuardianPrefs.homeLayout(this).toMutableList()
        val dragged = items.firstOrNull { keyFor(it) == key } ?: return false
        val target = items.firstOrNull { keyFor(it) == targetKey } ?: return false
        val merged: GuardianPrefs.HomeItem.FolderItem = when {
            target is GuardianPrefs.HomeItem.FolderItem && dragged is GuardianPrefs.HomeItem.AppItem ->
                target.copy(packages = target.packages + dragged.packageName)
            dragged is GuardianPrefs.HomeItem.FolderItem && target is GuardianPrefs.HomeItem.AppItem ->
                dragged.copy(packages = dragged.packages + target.packageName)
            dragged is GuardianPrefs.HomeItem.AppItem && target is GuardianPrefs.HomeItem.AppItem ->
                GuardianPrefs.HomeItem.FolderItem("folder-" + System.currentTimeMillis(), "Pasta", listOf(target.packageName, dragged.packageName))
            else -> return false
        }
        val targetIndex = items.indexOf(target)
        items.remove(dragged)
        items.remove(target)
        items.add(targetIndex.coerceAtMost(items.size), merged)
        positions.remove(key)
        positions.remove(targetKey)
        positions[keyFor(merged)] = intArrayOf(cellX, cellY, 1, 1)
        GuardianPrefs.setHomeLayout(this, items)
        GuardianPrefs.setHomePositions(this, positions)
        renderWorkspace(apps.associateBy { it.packageName }, persist = true)
        if (dragged is GuardianPrefs.HomeItem.AppItem && target is GuardianPrefs.HomeItem.AppItem) {
            Toast.makeText(this, "📁 Pasta criada", Toast.LENGTH_SHORT).show()
        }
        return true
    }

    /** Renomeia ou troca os apps de uma pasta; com 1 app ou menos, a pasta se desfaz e o
     * app que sobrou fica no lugar dela. */
    private fun replaceFolder(folderId: String, newName: String? = null, newPackages: List<String>? = null) {
        val items = GuardianPrefs.homeLayout(this).toMutableList()
        val index = items.indexOfFirst { it is GuardianPrefs.HomeItem.FolderItem && it.id == folderId }
        if (index == -1) return
        val current = items[index] as GuardianPrefs.HomeItem.FolderItem
        val packages = newPackages ?: current.packages
        val positions = GuardianPrefs.homePositions(this).toMutableMap()
        val folderPos = positions["folder:$folderId"]
        when {
            packages.isEmpty() -> items.removeAt(index)
            packages.size == 1 -> {
                items[index] = GuardianPrefs.HomeItem.AppItem(packages.first())
                positions.remove("folder:$folderId")
                if (folderPos != null) positions["app:" + packages.first()] = folderPos
            }
            else -> items[index] = current.copy(name = newName ?: current.name, packages = packages)
        }
        GuardianPrefs.setHomeLayout(this, items)
        GuardianPrefs.setHomePositions(this, positions)
        refreshHomeGrid()
    }

    /** Solta todos os apps da pasta: o 1º fica no lugar dela, os outros nas células livres. */
    private fun dissolveFolder(folderId: String) {
        val items = GuardianPrefs.homeLayout(this).toMutableList()
        val index = items.indexOfFirst { it is GuardianPrefs.HomeItem.FolderItem && it.id == folderId }
        if (index == -1) return
        val folder = items.removeAt(index) as GuardianPrefs.HomeItem.FolderItem
        folder.packages.forEachIndexed { i, pkg -> items.add(index + i, GuardianPrefs.HomeItem.AppItem(pkg)) }
        val positions = GuardianPrefs.homePositions(this).toMutableMap()
        positions.remove("folder:$folderId")?.let { pos -> folder.packages.firstOrNull()?.let { positions["app:$it"] = pos } }
        GuardianPrefs.setHomeLayout(this, items)
        GuardianPrefs.setHomePositions(this, positions)
        refreshHomeGrid()
    }

    /**
     * Abre o conteúdo de uma pasta: tocar num app de dentro fecha o diálogo e abre o app;
     * toque e segure oferece tirar da pasta ou desinstalar; "Renomear" pede um novo nome;
     * "Desfazer pasta" solta todos os apps de volta soltos na grade, no lugar da pasta.
     */
    private fun showFolderContents(folder: GuardianPrefs.HomeItem.FolderItem) {
        val view = layoutInflater.inflate(R.layout.dialog_folder_contents, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val titleText = view.findViewById<TextView>(R.id.folderDialogTitle)
        val recyclerView = view.findViewById<RecyclerView>(R.id.folderContentsRecyclerView)
        titleText.text = folder.name

        // Re-lê a pasta atual do adapter a cada chamada (em vez de fechar sobre a cópia
        // recebida no toque) — assim remover um app de dentro e continuar no diálogo
        // reflete o estado real sem precisar fechar e reabrir.
        fun currentFolder(): GuardianPrefs.HomeItem.FolderItem? =
            GuardianPrefs.homeLayout(this).filterIsInstance<GuardianPrefs.HomeItem.FolderItem>().find { it.id == folder.id }

        val appsByPackage = apps.associateBy { it.packageName }
        val contentsAdapter = AppGridAdapter(
            allApps = folder.packages.mapNotNull { appsByPackage[it] },
            onLaunch = { app -> dialog.dismiss(); AppRepository.launch(this, app.packageName) },
            onLongPress = { app, appHolder ->
                val optionsPopup = PopupMenu(this, appHolder.itemView)
                optionsPopup.menu.add(0, 1, 0, "Tirar da pasta")
                optionsPopup.setOnMenuItemClickListener {
                    val remaining = currentFolder()?.packages?.filterNot { it == app.packageName } ?: emptyList()
                    replaceFolder(folder.id, newPackages = remaining)
                    if (remaining.size <= 1) {
                        dialog.dismiss() // a pasta se desfez sozinha (0 ou 1 app não é mais pasta)
                    } else {
                        (recyclerView.adapter as? AppGridAdapter)?.updatePinnedApps(remaining.mapNotNull { appsByPackage[it] })
                    }
                    true
                }
                optionsPopup.show()
            }
        )
        recyclerView.layoutManager = GridLayoutManager(this, 4)
        recyclerView.adapter = contentsAdapter
        contentsAdapter.updateBlockedState(GuardianPrefs.blockedPackages(this), GuardianPrefs.allAppsLocked(this), GuardianPrefs.alwaysAvailablePackages(this))

        view.findViewById<TextView>(R.id.folderRenameButton).setOnClickListener {
            val input = android.widget.EditText(this)
            input.setText(folder.name)
            input.setTextColor(0xFFFFFFFF.toInt())
            AlertDialog.Builder(this)
                .setTitle("Renomear pasta")
                .setView(input)
                .setPositiveButton("Salvar") { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isNotEmpty()) {
                        replaceFolder(folder.id, newName = newName)
                        titleText.text = newName
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        view.findViewById<TextView>(R.id.folderDissolveButton).setOnClickListener {
            dissolveFolder(folder.id)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun updateClock() {
        val now = Date()
        val locale = Locale("pt", "BR")
        clockText.text = SimpleDateFormat("HH:mm", locale).format(now)
        dateText.text = SimpleDateFormat("EEEE, d 'de' MMMM", locale).format(now)
            .replaceFirstChar { it.uppercase(locale) }
    }

    // ============================== Bloqueio na própria Home ==============================

    private var shownLockLabel: String? = null

    /** Motivo do bloqueio geral quando o pai escolheu travar na tela inicial; null fora disso. */
    private fun lockLabel(): String? =
        if (GuardianPrefs.isPaired(this) && GuardianPrefs.isHomeLock(this)) GuardianPrefs.currentGlobalBlockLabel(this) else null

    private var lockMascot: MascotView? = null

    /** No lugar do relógio: o motivo e os botões para liberar o celular. */
    private fun updateLockPanel() {
        val panel = findViewById<LinearLayout>(R.id.lockPanel)
        val label = lockLabel()
        shownLockLabel = label
        findViewById<View>(R.id.clockContainer).visibility = if (label == null) View.VISIBLE else View.GONE
        panel.visibility = if (label == null) View.GONE else View.VISIBLE
        panel.removeAllViews()
        if (label == null) return

        panel.background = Ui.shape(this, 0xD91C1917.toInt(), 24, 0x24FFFFFF)
        val head = Ui.row(this)
        val clip = blockClip(this)
        if (clip == null) {
            head.addView(Ui.icon(this, R.drawable.gp_lock, Ui.accent(this), 24), LinearLayout.LayoutParams(24.dp, 24.dp).apply { marginEnd = 12.dp })
        } else {
            // O mesmo de antes: o cartão se redesenha a cada sincronização e a animação não pode recomeçar.
            val mascot = lockMascot ?: MascotView(this).also { lockMascot = it }
            (mascot.parent as? ViewGroup)?.removeView(mascot)
            mascot.show(clip)
            head.addView(mascot, LinearLayout.LayoutParams(88.dp, 88.dp).apply { marginEnd = 8.dp })
        }
        val texts = Ui.column(this)
        texts.addView(Ui.text(this, label, 17f, bold = true))
        texts.addView(Ui.text(this, "Os apps estão travados.", 13f, Ui.col(Ui.MUTED)))
        head.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(head)

        val buttons = Ui.row(this)
        fun button(icon: Int, name: String, enabled: Boolean = true, action: () -> Unit) {
            val item = Ui.column(this)
            item.gravity = Gravity.CENTER_HORIZONTAL
            item.background = Ui.ripple(this, 0x14FFFFFF, 16)
            item.setPadding(4.dp, 10.dp, 4.dp, 10.dp)
            item.alpha = if (enabled) 1f else 0.45f
            item.contentDescription = name
            item.addView(Ui.icon(this, icon, Color.WHITE, 22), LinearLayout.LayoutParams(22.dp, 22.dp))
            item.addView(Ui.text(this, name, 12f, center = true))
            item.setOnClickListener { action() }
            buttons.addView(item, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = if (buttons.childCount == 0) 0 else 8.dp
            })
        }
        if (GuardianPrefs.hasUnlockPinConfigured(this)) button(R.drawable.gp_key, "PIN") { LockOverlayService.open(this, "PIN") }
        if (GuardianPrefs.hasUnlockPatternConfigured(this)) button(R.drawable.gp_pattern, "Padrão") { LockOverlayService.open(this, "PATTERN") }
        button(R.drawable.gp_time, "Pedir tempo") { LockOverlayService.open(this, "REQUEST") }
        if (GuardianPrefs.isTaskGateBlocking(this)) {
            button(R.drawable.gp_camera, "Tarefas") { startActivity(Intent(this, PainelActivity::class.java)) }
        }
        if (QuizPrefs.enabled(this) && GuardianPrefs.isTimeTheOnlyBlock(this) && QuizPrefs.loadQuestions(this).isNotEmpty()) {
            val wait = QuizPrefs.cooldownRemainingSeconds(this)
            val problem = when {
                QuizPrefs.capRemaining(this) <= 0 -> "Você já ganhou o máximo de hoje"
                wait > 0 -> "Quiz disponível em ${(wait + 59) / 60} min"
                else -> null
            }
            button(R.drawable.gp_quiz, "Quiz", problem == null) {
                if (problem == null) LockOverlayService.open(this, "QUIZ") else Toast.makeText(this, problem, Toast.LENGTH_SHORT).show()
            }
        }
        panel.addView(buttons, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 12.dp })
    }

    private fun updateEmergencyButton() {
        emergencyCallButton.visibility = if (GuardianPrefs.emergencyPhone(this) != null) View.VISIBLE else View.GONE
    }

    /** Mesmo comportamento do botão da tela de bloqueio (LockOverlayService.callEmergencyNumber):
     * abre o discador já preenchido, sem ligar sozinho — não precisa da permissão CALL_PHONE. */
    private fun callEmergencyNumber() {
        val phone = GuardianPrefs.emergencyPhone(this) ?: return
        try {
            GuardianPrefs.allowEmergencyCall(this)
            startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")))
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir o discador.", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Recarrega a lista real de apps instalados (PackageManager) e limpa da lista de
     * fixados persistida qualquer pacote que não exista mais — sem isso, um app
     * desinstalado ficaria "fixado" pra sempre em GuardianPrefs (só não aparecia porque
     * refreshHomeGrid já filtra pelo mapa de apps atuais, mas o registro morto continuaria
     * acumulando ali indefinidamente).
     */
    private fun refreshInstalledAppsAndGrid() {
        // Caminho rápido (o normal ao voltar pra Home): nada foi instalado/removido, usa o
        // cache na hora. Senão monta a lista em segundo plano e aplica quando ficar pronta.
        AppRepository.cachedIfFresh(this)?.let {
            applyInstalledApps(it)
            return
        }
        appLoader.execute {
            // 1ª abertura (processo novo): primeiro só os ícones da Home, que são poucos e
            // saem rápido; a lista completa (pra gaveta e limpeza dos fixados) vem depois.
            if (apps.isEmpty()) {
                val homePackages = GuardianPrefs.homeLayout(this).flatMap {
                    when (it) {
                        is GuardianPrefs.HomeItem.AppItem -> listOf(it.packageName)
                        is GuardianPrefs.HomeItem.FolderItem -> it.packages
                    }
                }
                if (homePackages.isNotEmpty()) {
                    val some = AppRepository.loadSome(this, homePackages)
                    runOnUiThread { if (!isDestroyed && apps.isEmpty() && some.isNotEmpty()) showHomeAppsEarly(some) }
                }
            }
            val loaded = AppRepository.loadLaunchableApps(this)
            runOnUiThread { if (!isDestroyed) applyInstalledApps(loaded) }
        }
    }

    /** Desenha a grade com só os apps da Home, sem mexer nos fixados (a lista parcial não
     * pode ser usada pra "limpar" apps que não estão nela). */
    private fun showHomeAppsEarly(homeApps: List<AppEntry>) {
        renderWorkspace(homeApps.associateBy { it.packageName }, persist = false)
    }

    private fun applyInstalledApps(loaded: List<AppEntry>) {
        apps = loaded
        drawer.setApps(loaded)
        // Primeira vez que a Home abre: fixa os primeiros apps automaticamente pra não
        // começar vazia. Depois disso o usuário controla 100% via toque e segure.
        if (!GuardianPrefs.hasInitializedPinnedApps(this) && apps.isNotEmpty()) {
            GuardianPrefs.setPinnedHomeApps(this, apps.take(8).map { it.packageName })
        }
        val installedPackages = apps.map { it.packageName }.toSet()
        val currentPinned = GuardianPrefs.pinnedHomeApps(this)
        val cleanedPinned = currentPinned.filter { it in installedPackages }
        if (cleanedPinned.size != currentPinned.size) {
            GuardianPrefs.setPinnedHomeApps(this, cleanedPinned)
        }
        refreshHomeGrid()
    }

    private fun refreshHomeGrid() {
        updateEmergencyButton()
        updateLockPanel()
        drawer.refresh()
        refreshPermissionWarning()
        if (apps.isEmpty()) return // a grade entra quando applyInstalledApps rodar
        renderWorkspace(apps.associateBy { it.packageName }, persist = true)
    }

    /**
     * Sem Acessibilidade ou "Aparecer sobre outros apps" concedidas, o bloqueio inteiro
     * falha silenciosamente — a criança abre qualquer coisa achando que está tudo normal,
     * e o pai nem fica sabendo que a proteção não está funcionando. Esse banner insistente
     * avisa direto na Home (única coisa impossível de não ver) em vez de deixar isso
     * invisível, e leva com um toque pra tela de sistema certa pra resolver.
     */
    private fun refreshPermissionWarning() {
        val accessibilityGranted = isAccessibilityServiceEnabled()
        val overlayGranted = Settings.canDrawOverlays(this)

        if (accessibilityGranted && overlayGranted) {
            permissionWarningBanner.visibility = View.GONE
            return
        }

        permissionWarningBanner.visibility = View.VISIBLE
        val missing = mutableListOf<String>()
        if (!accessibilityGranted) missing.add("Acessibilidade")
        if (!overlayGranted) missing.add("Aparecer sobre outros apps")
        permissionWarningBanner.text = "Sem ${missing.joinToString(" e ")}, o bloqueio não funciona. Toque para corrigir."

        // Acessibilidade primeiro se as duas faltarem — é a mais crítica (sem ela nada é
        // detectado/bloqueado de verdade; sem a de sobreposição "só" a tela de bloqueio
        // não aparece, mas o app ainda é fechado/trocado pela Home).
        permissionWarningBanner.setOnClickListener {
            val intent = if (!accessibilityGranted) {
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            } else {
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            }
            startActivity(intent)
        }
    }

    // Movido pra PermissionWatchdog (util compartilhado) — reusado também pelo watchdog
    // externo que roda independente da Home estar aberta, ver PermissionWatchdog.kt.
    private fun isAccessibilityServiceEnabled(): Boolean = PermissionWatchdog.isAccessibilityServiceEnabled(this)

    /** Toque num card de tarefa pendente/recusada: abre a câmera nativa direto (sem galeria). */
    private fun launchTaskCamera(taskId: String) {
        try {
            val photoFile = File(cacheDir, "task_photo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
            pendingPhotoTaskId = taskId
            pendingPhotoUri = uri
            // Bloqueado por tarefa pendente: abre a janela curta pra câmera não ser barrada
            // (mesma da tela cheia, ver LockOverlayService.takePhoto). Pausa e horário não.
            if (GuardianPrefs.isTaskGateBlocking(this) && !GuardianPrefs.isPauseAllActive(this) && !GuardianPrefs.isScheduledBlockActive(this)) {
                GuardianPrefs.setTaskSubmissionAllowedUntil(this, System.currentTimeMillis() + LockOverlayService.TASK_SUBMISSION_WINDOW_MS)
            }
            takeTaskPhotoLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir a câmera.", Toast.LENGTH_SHORT).show()
        }
    }

    /** Comprime a foto e envia em background (nunca na main thread) pro backend. */
    private fun submitTaskPhoto(taskId: String, photoUri: Uri) {
        Toast.makeText(this, "Enviando foto...", Toast.LENGTH_SHORT).show()
        taskSubmitExecutor.execute {
            try {
                val bitmap = contentResolver.openInputStream(photoUri)?.use { BitmapFactory.decodeStream(it) }
                if (bitmap == null) {
                    runOnUiThread { Toast.makeText(this, "Não foi possível ler a foto.", Toast.LENGTH_SHORT).show() }
                    return@execute
                }
                val resized = resizeBitmap(bitmap, maxDimension = 800)
                val output = ByteArrayOutputStream()
                resized.compress(Bitmap.CompressFormat.JPEG, 70, output)
                val base64Photo = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)

                // Tenta primeiro o servidor que respondeu da última vez (cache do poll de
                // tarefas), e só cai pros outros candidatos se ele não responder agora.
                val candidates = (listOfNotNull(GuardianPrefs.lastWorkingServerUrl(this)) + ServerConfig.SERVER_URL_CANDIDATES).distinct()
                var submitted = false
                for (baseUrl in candidates) {
                    if (trySubmitToServer(baseUrl, taskId, base64Photo)) {
                        GuardianPrefs.setLastWorkingServerUrl(this, baseUrl)
                        submitted = true
                        break
                    }
                }

                runOnUiThread {
                    if (submitted) {
                        Toast.makeText(this, "Foto enviada! Aguardando aprovação.", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Não foi possível enviar a foto. Tente de novo.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Erro ao processar a foto.", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun trySubmitToServer(baseUrl: String, taskId: String, base64Photo: String): Boolean {
        return try {
            val connection = URL("$baseUrl/api/tasks/$taskId/submit").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Content-Type", "application/json")
            GuardianPrefs.deviceToken(this).let { if (!it.isNullOrBlank()) connection.setRequestProperty("X-Device-Token", it) }
            val body = JSONObject().put("photoBase64", base64Photo).toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val ok = connection.responseCode == 200
            connection.disconnect()
            ok
        } catch (e: Exception) {
            false
        }
    }

    /** Redimensiona mantendo proporção — a foto não precisa de resolução total pra provar a tarefa. */
    private fun resizeBitmap(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val ratio = min(min(maxDimension.toFloat() / bitmap.width, maxDimension.toFloat() / bitmap.height), 1f)
        if (ratio >= 1f) return bitmap
        val width = (bitmap.width * ratio).toInt()
        val height = (bitmap.height * ratio).toInt()
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun applyGridColumns() {
        workspace.columns = GuardianPrefs.homeGridColumns(this)
        if (apps.isNotEmpty()) renderWorkspace(apps.associateBy { it.packageName }, persist = true)
    }

    private fun applyThemeColors() {
        val (start, end) = GuardianPrefs.themeColors(this)
        findViewById<View>(R.id.drawerHandlePill).background =
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(start, end)).apply { cornerRadius = 999f }
    }

    // ============================== VÍDEO DE FUNDO ANIMADO ==============================

    /**
     * Prepara (ou esconde) o vídeo de fundo. Leve de propósito: sem som (evita decodificar
     * áudio à toa), em loop, usando TextureView+MediaPlayer nativos do Android (sem
     * biblioteca extra tipo ExoPlayer). Só é chamado quando a Home está visível.
     */
    private fun setupVideoWallpaper() {
        val uriString = GuardianPrefs.videoWallpaperUri(this)
        if (uriString == null) {
            videoWallpaper.visibility = View.GONE
            releaseVideoPlayback()
            return
        }

        videoWallpaper.visibility = View.VISIBLE
        if (videoWallpaper.isAvailable) {
            startVideoPlayback(Uri.parse(uriString))
        } else {
            videoWallpaper.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    startVideoPlayback(Uri.parse(uriString))
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    releaseVideoPlayback()
                    return true
                }
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    /** Se a Home volta ao primeiro plano (ex: voltando da gaveta) e há vídeo, retoma. */
    private fun resumeVideoWallpaper() {
        if (mediaPlayer == null && GuardianPrefs.videoWallpaperUri(this) != null) {
            setupVideoWallpaper()
        }
    }

    private fun startVideoPlayback(uri: Uri) {
        releaseVideoPlayback()
        val surfaceTexture = videoWallpaper.surfaceTexture ?: return
        try {
            val player = MediaPlayer()
            player.setSurface(Surface(surfaceTexture))
            player.setDataSource(this, uri)
            player.isLooping = true
            player.setVolume(0f, 0f) // decorativo, sem som — mais leve e não incomoda
            player.setOnPreparedListener { mp ->
                fitVideoTransform(mp.videoWidth, mp.videoHeight)
                mp.start()
            }
            player.setOnErrorListener { _, _, _ ->
                // Arquivo removido/corrompido/sem acesso: desiste silenciosamente
                releaseVideoPlayback()
                videoWallpaper.visibility = View.GONE
                true
            }
            player.prepareAsync()
            mediaPlayer = player
        } catch (e: Exception) {
            videoWallpaper.visibility = View.GONE
        }
    }

    /**
     * Aplica o enquadramento (zoom/posição) que o usuário escolheu na simulação de recorte
     * — a mesma conta de VideoTransform usada lá, então o resultado final na Home é
     * exatamente o que foi visto e confirmado na prévia.
     */
    private fun fitVideoTransform(videoWidth: Int, videoHeight: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        videoWallpaper.post {
            VideoTransform.apply(
                videoWallpaper,
                videoWidth,
                videoHeight,
                GuardianPrefs.videoCropScale(this),
                GuardianPrefs.videoCropPanX(this),
                GuardianPrefs.videoCropPanY(this)
            )
        }
    }

    private fun releaseVideoPlayback() {
        mediaPlayer?.apply {
            try {
                stop()
            } catch (e: Exception) {
                // já parado ou em estado inválido, sem problema
            }
            release()
        }
        mediaPlayer = null
    }

    // ============================== DIÁLOGO "PERSONALIZAR TELA INICIAL" ==============================
}
