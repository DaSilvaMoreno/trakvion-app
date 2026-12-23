package com.matheus.trakvion

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.matheus.trakvion.ads.OpenAdSplash
import com.matheus.trakvion.playback.TransportState
import com.matheus.trakvion.ui.PhoneScale
import com.matheus.trakvion.ui.TrakvionApp
import com.matheus.trakvion.ui.theme.TrakvionTheme

class MainActivity : ComponentActivity() {

    // Celular deitado (Etapa 4.18): a atividade inteira (janelas e menus incluídos) usa a escala
    // da tela do tablet.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(PhoneScale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // O app é sempre escuro, então os ícones das barras do sistema ficam sempre claros.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // Anúncio de abertura (Etapa 5.1): só ao abrir do zero pelo ícone e sem música tocando.
        // Chamado antes de desenhar, para a tela de abertura já aparecer no primeiro quadro.
        val app = application as TrakvionApplication
        app.openAd.onMainScreenCreated(
            activity = this,
            lifecycleOwner = this,
            intent = intent,
            recreated = savedInstanceState != null,
            isPlaying = {
                val state = app.playback.transport.status.value.state
                state == TransportState.Playing || state == TransportState.Loading
            },
        )
        setContent {
            TrakvionTheme {
                Box(Modifier.fillMaxSize()) {
                    TrakvionApp()
                    val splash by app.openAd.splashVisible.collectAsState()
                    if (splash) OpenAdSplash(onSkip = app.openAd::skip)
                }
            }
        }
    }
}
