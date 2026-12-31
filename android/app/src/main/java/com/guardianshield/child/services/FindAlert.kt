package com.guardianshield.child.services

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.guardianshield.child.R
import com.guardianshield.child.util.Ui
import com.guardianshield.child.util.Ui.margins
import org.json.JSONObject

/**
 * O pai mandou o celular tocar para achá-lo em casa: som no volume máximo (canal de alarme,
 * que toca mesmo no silencioso), vibração, lanterna piscando e uma tela com o botão "Achei!".
 * Para sozinho no tempo combinado, quando o pai cancela ou quando alguém toca no botão.
 *
 * Tudo aqui roda na thread principal. A janela é a do serviço de acessibilidade: fica por cima
 * da tela de bloqueio do Android e da nossa, sem pedir permissão nova.
 */
class FindAlert(private val service: AccessibilityService, private val report: (id: String, status: String) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val audio = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var currentId: String? = null
    // O último pedido já atendido: o servidor repete o pedido enquanto não recebe a confirmação.
    private var handledId: String? = null

    private var player: MediaPlayer? = null
    private var previousVolume: Int? = null
    private var overlay: View? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var torchId: String? = null
    private var torchOn = false

    private val timeout = Runnable { finish("ended") }
    private val blink = object : Runnable {
        override fun run() {
            setTorch(!torchOn)
            handler.postDelayed(this, 350)
        }
    }

    /** Recebe o campo `ring` de cada sincronização (null = não é para tocar). */
    fun sync(ring: JSONObject?) {
        val id = ring?.optString("id").orEmpty()
        if (id.isEmpty()) return stop()
        if (id == currentId || id == handledId) return
        stop()
        start(id, ring!!.optInt("seconds", 60).coerceIn(5, 120), ring.optString("message"))
    }

    private fun start(id: String, seconds: Int, message: String) {
        currentId = id
        handledId = id
        wakeScreen(seconds)
        showOverlay(message)
        vibrate()
        startTorch()
        // No meio de uma ligação o celular não está perdido: não apita no ouvido de ninguém.
        if (audio.mode != AudioManager.MODE_IN_CALL && audio.mode != AudioManager.MODE_IN_COMMUNICATION) startSound()
        handler.postDelayed(timeout, seconds * 1000L)
        report(id, "ringing")
    }

    private fun finish(status: String) {
        val id = currentId ?: return
        stop()
        report(id, status)
    }

    fun stop() {
        if (currentId == null) return
        currentId = null
        handler.removeCallbacks(timeout)
        handler.removeCallbacks(blink)
        setTorch(false)
        torchId = null
        player?.let { attempt { it.stop() }; it.release() }
        player = null
        previousVolume?.let { old -> attempt { audio.setStreamVolume(AudioManager.STREAM_ALARM, old, 0) } }
        previousVolume = null
        attempt { vibrator()?.cancel() }
        overlay?.let { view -> attempt { windowManager().removeView(view) } }
        overlay = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    // --- Som, vibração, lanterna e tela: cada um pode falhar sozinho sem derrubar os outros ---

    private fun startSound() = attempt {
        previousVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        attempt { audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0) }
        player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            )
            setDataSource(service, Uri.parse("android.resource://${service.packageName}/${R.raw.encontrar}"))
            isLooping = true
            prepare()
            start()
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrator() = service.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    @Suppress("DEPRECATION")
    private fun vibrate() = attempt {
        val pattern = longArrayOf(0, 500, 300)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator()?.vibrate(VibrationEffect.createWaveform(pattern, 0), attributes)
        } else {
            vibrator()?.vibrate(pattern, 0, attributes)
        }
    }

    private fun startTorch() = attempt {
        val cameras = service.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        torchId = cameras.cameraIdList.firstOrNull {
            cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (torchId != null) handler.post(blink)
    }

    private fun setTorch(on: Boolean) {
        val id = torchId ?: return
        torchOn = on
        attempt { (service.getSystemService(Context.CAMERA_SERVICE) as CameraManager).setTorchMode(id, on) }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(seconds: Int) = attempt {
        val power = service.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "GuardianShield:encontrar"
        ).apply { acquire((seconds + 5) * 1000L) }
    }

    private fun windowManager() = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    @Suppress("DEPRECATION")
    private fun showOverlay(message: String) = attempt {
        val c = service
        val column = Ui.column(c).apply {
            gravity = Gravity.CENTER
            setPadding(Ui.dp(c, 28), Ui.dp(c, 48), Ui.dp(c, 28), Ui.dp(c, 48))
        }
        val badge = FrameLayout(c).apply {
            background = Ui.shape(c, 0x33FFFFFF, 99)
            addView(Ui.icon(c, R.drawable.gp_bell, 0xFFFFFFFF.toInt(), 60),
                FrameLayout.LayoutParams(Ui.dp(c, 60), Ui.dp(c, 60), Gravity.CENTER))
            layoutParams = Ui.lp(Ui.dp(c, 120), Ui.dp(c, 120))
        }
        column.addView(badge)
        column.addView(Ui.text(c, "Estão procurando este celular", 26f, bold = true, center = true).margins(c, top = 26))
        if (message.isNotBlank()) {
            column.addView(Ui.text(c, message, 20f, bold = true, center = true).apply {
                background = Ui.shape(c, 0x2EFFFFFF, 18)
                setPadding(Ui.dp(c, 18), Ui.dp(c, 14), Ui.dp(c, 18), Ui.dp(c, 14))
            }.margins(c, top = 20))
        }
        column.addView(
            Ui.button(c, "Achei!", R.drawable.gp_check, bg = 0xFFFFFFFF.toInt(), stroke = 0, color = 0xFF06466F.toInt()) { finish("found") }
                .apply { minimumHeight = Ui.dp(c, 64) }.margins(c, top = 32)
        )
        val root = FrameLayout(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF0A7BC2.toInt(), 0xFF053A5E.toInt()))
            isClickable = true
            addView(column, FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        }
        val params = WindowManager.LayoutParams(
            Ui.MATCH, Ui.MATCH, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) params.fitInsetsTypes = 0
        windowManager().addView(root, params)
        overlay = root
    }

    private inline fun attempt(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w("GuardianShield", "Tocar para encontrar: ${e.message}")
        }
    }
}
