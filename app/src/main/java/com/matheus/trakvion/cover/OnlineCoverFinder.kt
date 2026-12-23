package com.matheus.trakvion.cover

import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Capa automática: procura o nome da música na busca pública do iTunes (sem conta nem chave) e
 * baixa a arte do primeiro resultado em 600 × 600. Só o nome da música sai do aparelho. Bloqueia
 * (rede): chamar fora da thread principal.
 */
class OnlineCoverFinder {

    sealed interface Result {
        class Found(val bytes: ByteArray) : Result
        /** A busca respondeu, mas sem capa para esse nome: não adianta tentar de novo. */
        data object NotFound : Result
        /** Sem internet ou erro de rede: tentar de novo mais tarde. */
        data object Offline : Result
    }

    fun find(songName: String): Result {
        val query = songName.trim().takeIf { it.length >= 2 } ?: return Result.NotFound
        return try {
            val search = URL("$SearchUrl?term=${URLEncoder.encode(query, "UTF-8")}&media=music&entity=song&limit=1&country=BR")
            val results = JSONObject(String(get(search, MaxJsonBytes) ?: return Result.Offline, Charsets.UTF_8)).optJSONArray("results")
            val art = results?.optJSONObject(0)?.optString("artworkUrl100")?.takeIf { it.startsWith("https://") }
                ?: return Result.NotFound
            get(URL(art.replace("100x100bb", "600x600bb")), MaxImageBytes)?.let { Result.Found(it) } ?: Result.Offline
        } catch (e: IOException) {
            Log.i(TAG, "Capa não buscada: ${e.message}")
            Result.Offline
        } catch (e: JSONException) {
            Result.NotFound
        }
    }

    private fun get(url: URL, maxBytes: Int): ByteArray? {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = TimeoutMs
            connection.readTimeout = TimeoutMs
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > maxBytes) return null
                }
                return out.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val TAG = "TrakvionCover"
        const val SearchUrl = "https://itunes.apple.com/search"
        const val TimeoutMs = 8_000
        const val MaxJsonBytes = 256 * 1024
        const val MaxImageBytes = 4 * 1024 * 1024
    }
}
