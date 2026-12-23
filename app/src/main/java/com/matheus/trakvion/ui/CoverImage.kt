package com.matheus.trakvion.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Pasta das capas guardadas pelo app (Etapa 4.10); nula nas prévias. */
val LocalCoverDir = compositionLocalOf<File?> { null }

/** Capas já lidas (poucas e pequenas: até 512 px de lado). O nome muda a cada troca de capa. */
private val CoverCache = LruCache<String, ImageBitmap>(24)

/**
 * Capa da música preenchendo o espaço (recorte central). Lida do disco fora da thread principal;
 * enquanto carrega, ou se o arquivo sumiu, não desenha nada e quem chama mostra o fundo de sempre.
 * Devolve se a capa está visível.
 */
@Composable
fun CoverImage(name: String, description: String, modifier: Modifier = Modifier): Boolean {
    val dir = LocalCoverDir.current ?: return false
    val bitmap by produceState(CoverCache.get(name), name, dir) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                BitmapFactory.decodeFile(File(dir, name).path)?.asImageBitmap()
            }?.also { CoverCache.put(name, it) }
        }
    }
    val image = bitmap ?: return false
    Image(image, contentDescription = description, contentScale = ContentScale.Crop, modifier = modifier)
    return true
}
