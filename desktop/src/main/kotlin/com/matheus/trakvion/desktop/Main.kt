package com.matheus.trakvion.desktop

import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import javax.imageio.ImageIO
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.matheus.blemidi.NativeBle
import com.matheus.trakvion.ui.TrakvionApp
import com.matheus.trakvion.ui.theme.TrakvionTheme
import java.io.File
import java.io.PrintStream
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // Log em trakvion.log na pasta de dados do app (o app não tem console).
    if ("--console" !in args) {
        runCatching { System.setErr(PrintStream(File(DesktopApp.dataDir, "trakvion.log").outputStream(), true, "UTF-8")) }
    }
    DesktopApp.start()
    // --play <arquivo> [--shot <png>]: teste rápido pela linha de comando (abre a música e toca).
    args.indexOf("--shot").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { DesktopSelfTest.shot = File(it) }
    args.indexOf("--output").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { DesktopSelfTest.output = it }
    args.indexOf("--play").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        DesktopSelfTest.play(File(path))
    }
    args.indexOf("--separate").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        DesktopSelfTest.separate(File(path))
    }
    args.indexOf("--analyze").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        DesktopSelfTest.analyze(File(path))
    }
    args.indexOf("--evaluate").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        DesktopSelfTest.evaluate(File(path))
    }
    args.indexOf("--guide-song").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        DesktopSelfTest.guideSong(File(path))
    }
    args.indexOf("--read-guide").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let { path ->
        val language = args.indexOf("--language").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) } ?: "auto"
        DesktopSelfTest.readGuide(File(path), language)
    }
    application(exitProcessOnExit = false) {
        val state = rememberWindowState(size = DpSize(1280.dp, 800.dp), placement = WindowPlacement.Maximized)
        Window(
            onCloseRequest = {
                DesktopApp.playback.onStop()
                exitApplication()
            },
            state = state,
            title = "Trakvion",
            icon = remember { DesktopApp::class.java.getResource("/icon.png")?.let { BitmapPainter(ImageIO.read(it).toComposeImageBitmap()) } },
        ) {
            TrakvionTheme {
                TrakvionApp()
            }
        }
    }
    // Janela fechada: solta o pedal Bluetooth e o driver ASIO e encerra o processo. Antes o app podia
    // ficar aberto sem janela, preso ao driver de áudio (o ASIO4ALL só atende um programa por vez).
    // Driver que não responde não segura o fechamento: no máximo 3 s.
    Thread {
        runCatching { NativeBle.disconnect() }
        runCatching { DesktopNative.nativeAsioShutdown() }
    }.apply { isDaemon = true; start() }.join(3_000)
    exitProcess(0)
}
