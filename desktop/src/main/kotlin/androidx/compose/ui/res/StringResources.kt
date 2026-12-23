package androidx.compose.ui.res

import androidx.compose.runtime.Composable
import com.matheus.trakvion.pluralTable
import com.matheus.trakvion.stringTable

// Textos do strings.xml do app Android (R gerado pelo build.gradle.kts), com a mesma chamada do
// Android: stringResource(R.string.x) e pluralStringResource(R.plurals.x, n, ...).

@Composable
fun stringResource(id: Int): String = stringTable[id]

@Composable
fun stringResource(id: Int, vararg formatArgs: Any): String = stringTable[id].format(*formatArgs)

@Composable
fun pluralStringResource(id: Int, count: Int): String = plural(id, count)

@Composable
fun pluralStringResource(id: Int, count: Int, vararg formatArgs: Any): String = plural(id, count).format(*formatArgs)

/** Regra do português e do inglês: "one" só para 1 (o resto é "other"). */
private fun plural(id: Int, count: Int): String {
    val forms = pluralTable[id]
    return (if (count == 1) forms["one"] else null) ?: forms["other"] ?: forms.values.first()
}

/** Para código fora de @Composable (avisos, por exemplo). */
fun desktopString(id: Int, vararg formatArgs: Any): String =
    if (formatArgs.isEmpty()) stringTable[id] else stringTable[id].format(*formatArgs)
