package com.matheus.trakvion

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
        setContent {
            TrakvionTheme {
                TrakvionApp()
            }
        }
    }
}
