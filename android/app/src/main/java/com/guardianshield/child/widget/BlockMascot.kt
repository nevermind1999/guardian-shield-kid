package com.guardianshield.child.widget

import android.content.Context
import com.guardianshield.child.util.GuardianPrefs

/** Mascote que combina com o bloqueio geral de agora; null quando são as tarefas (a câmera explica melhor). */
fun blockClip(c: Context): MascotView.Clip? = when {
    GuardianPrefs.isPauseAllActive(c) -> MascotView.Clip.PAUSA
    GuardianPrefs.isScheduledBlockActive(c) ->
        if (GuardianPrefs.scheduledBlockLabel(c).orEmpty().contains("estudo", ignoreCase = true)) MascotView.Clip.ESTUDANDO
        else MascotView.Clip.DORMINDO
    GuardianPrefs.isTaskGateBlocking(c) -> null
    GuardianPrefs.isDailyLimitExceeded(c) -> MascotView.Clip.TEMPO
    else -> MascotView.Clip.PAUSA
}
