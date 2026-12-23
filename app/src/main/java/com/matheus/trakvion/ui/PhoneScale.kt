package com.matheus.trakvion.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Celular deitado (Etapa 4.18, pedido do usuário: "as mesmas coisas do tablet, mas diminuir"): a
 * atividade é criada com a densidade reduzida, como o "tamanho da tela" das configurações do
 * Android, para a tela ter [DesignHeight] de altura. Vale para tudo da atividade (janelas, menus);
 * um celular de 393 dp de altura fica com escala ≈ 0,55. Tablets não mudam.
 */
object PhoneScale {
    /** Abaixo deste lado menor (dp de verdade), o aparelho é um celular. */
    private const val PhoneMaxShortSide = 480
    private const val DesignHeight = 720

    /** A atividade foi criada com a escala do celular. */
    var active: Boolean = false
        private set

    fun wrap(base: Context): Context {
        val config = base.resources.configuration
        val shortSide = minOf(config.screenWidthDp, config.screenHeightDp)
        active = shortSide in 1 until PhoneMaxShortSide
        if (!active) return base
        val scale = shortSide.toFloat() / DesignHeight
        val scaled = Configuration(config).apply {
            densityDpi = (config.densityDpi * scale).roundToInt()
            screenWidthDp = (config.screenWidthDp / scale).roundToInt()
            screenHeightDp = (config.screenHeightDp / scale).roundToInt()
            smallestScreenWidthDp = (config.smallestScreenWidthDp / scale).roundToInt()
        }
        return base.createConfigurationContext(scaled)
    }
}

/** Mede a janela e passa o [LayoutSize] para as telas; no celular, esconde as barras do sistema. */
@Composable
fun ProvideLayoutSize(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        ImmersiveWhen(PhoneScale.active)
        CompositionLocalProvider(LocalLayoutSize provides LayoutSize(maxWidth, maxHeight)) { content() }
    }
}

/**
 * Celular deitado: esconde as barras de status e de navegação para sobrar altura; um deslizar na
 * borda mostra as barras por um tempo. Nos tablets, as barras ficam.
 */
@Composable
private fun ImmersiveWhen(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        val window = (view.context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (on) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
    }
}
