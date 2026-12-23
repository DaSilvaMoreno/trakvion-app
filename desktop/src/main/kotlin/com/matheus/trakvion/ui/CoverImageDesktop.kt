package com.matheus.trakvion.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import javax.imageio.ImageIO

// Versão Windows de ui/CoverImage.kt e da parte de ui/PhoneScale.kt que as telas usam.

/** Pasta das capas guardadas pelo app; nula nas prévias. */
val LocalCoverDir = compositionLocalOf<File?> { null }

/** Capas já lidas (poucas e pequenas). O nome muda a cada troca de capa. */
private val CoverCache: MutableMap<String, ImageBitmap> = Collections.synchronizedMap(
    object : LinkedHashMap<String, ImageBitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 24
    },
)

/** Capa da música preenchendo o espaço (recorte central). Devolve se a capa está visível. */
@Composable
fun CoverImage(name: String, description: String, modifier: Modifier = Modifier): Boolean {
    val dir = LocalCoverDir.current ?: return false
    val bitmap by produceState(CoverCache[name], name, dir) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching { ImageIO.read(File(dir, name))?.toComposeImageBitmap() }.getOrNull()
            }?.also { CoverCache[name] = it }
        }
    }
    val image = bitmap ?: return false
    Image(image, contentDescription = description, contentScale = ContentScale.Crop, modifier = modifier)
    return true
}

/** Mede a janela e passa o [LayoutSize] para as telas (no PC não há barras do sistema a esconder). */
@Composable
fun ProvideLayoutSize(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalLayoutSize provides LayoutSize(maxWidth, maxHeight)) { content() }
    }
}
