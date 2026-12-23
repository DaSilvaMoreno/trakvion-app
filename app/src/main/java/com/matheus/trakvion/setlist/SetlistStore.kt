package com.matheus.trakvion.setlist

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Resultado da leitura da setlist salva. */
sealed interface SetlistLoad {
    /** Nada salvo ainda (primeira execução). */
    data object Empty : SetlistLoad

    data class Loaded(val setlist: Setlist) : SetlistLoad

    /** O arquivo existia mas não pôde ser lido; foi guardado como [backupName] e não será sobrescrito. */
    data class Corrupted(val backupName: String?) : SetlistLoad
}

interface SetlistStore {
    fun load(): SetlistLoad

    /** @throws IOException se não foi possível gravar. A versão anterior continua intacta. */
    fun save(setlist: Setlist)
}

/**
 * Setlist em um arquivo JSON no armazenamento privado do app. A gravação é atômica: escreve em um
 * arquivo temporário, força a ida ao disco e só então troca pelo definitivo. Uma queda de energia
 * no meio da gravação deixa a versão anterior, nunca um arquivo pela metade.
 */
class FileSetlistStore(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : SetlistStore {

    private val file get() = File(directory, FILE_NAME)

    override fun load(): SetlistLoad {
        val target = file
        if (!target.exists()) return SetlistLoad.Empty
        return try {
            SetlistLoad.Loaded(SetlistCodec.decode(target.readText(Charsets.UTF_8)))
        } catch (e: SetlistFormatException) {
            SetlistLoad.Corrupted(keepCorrupted(target))
        } catch (e: IOException) {
            SetlistLoad.Corrupted(keepCorrupted(target))
        }
    }

    override fun save(setlist: Setlist) {
        if (!directory.exists() && !directory.mkdirs()) throw IOException("não foi possível criar $directory")
        val temp = File(directory, "$FILE_NAME.tmp")
        FileOutputStream(temp).use { out ->
            out.write(SetlistCodec.encode(setlist).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Renomeia o arquivo ilegível para que a próxima gravação não apague o que o usuário tinha. */
    private fun keepCorrupted(target: File): String? {
        val backup = File(directory, "setlist-ilegivel-${clock()}.json")
        return if (target.renameTo(backup)) backup.name else null
    }

    companion object {
        const val FILE_NAME = "setlist.json"
    }
}
