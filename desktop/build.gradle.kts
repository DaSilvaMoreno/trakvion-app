import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    kotlin("jvm") version "2.2.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
    id("org.jetbrains.compose") version "1.9.3"
}

kotlin {
    jvmToolchain(21)
}

// O código do app Android é usado direto de ../app/src/main/java. Ficam de fora só os arquivos que
// dependem do Android (sistema de arquivos, MediaCodec, Bluetooth, notificação...): a versão
// Windows de cada um está em src/main/kotlin.
val androidOnly = listOf(
    "com/matheus/trakvion/MainActivity.kt",
    "com/matheus/trakvion/TrakvionApplication.kt",
    "com/matheus/trakvion/playback/PlaybackService.kt",
    "com/matheus/trakvion/playback/AndroidAudioFocusGate.kt",
    "com/matheus/trakvion/playback/AndroidOutputMonitor.kt",
    "com/matheus/trakvion/playback/AndroidDirectTrackDecoder.kt",
    "com/matheus/trakvion/playback/ContentAudioSourceOpener.kt",
    "com/matheus/trakvion/audio/AndroidAudioSourceReader.kt",
    "com/matheus/trakvion/audio/convert/AudioConverter.kt",
    "com/matheus/trakvion/audio/convert/AndroidTrackConverter.kt",
    "com/matheus/trakvion/audio/output/AudioOutputDirectory.kt",
    "com/matheus/trakvion/waveform/NativePeakSource.kt",
    "com/matheus/trakvion/waveform/DecodedPeakJob.kt",
    "com/matheus/trakvion/midi/BleMidiConnection.kt",
    "com/matheus/trakvion/midi/BluetoothMidi.kt",
    "com/matheus/trakvion/midi/MidiConnections.kt",
    "com/matheus/trakvion/metronome/MetronomeVoiceStore.kt",
    "com/matheus/trakvion/cover/CoverStore.kt",
    "com/matheus/trakvion/separation/AndroidStemSeparator.kt",
    "com/matheus/trakvion/analysis/AndroidStructureAnalyzer.kt",
    "com/matheus/trakvion/guide/AndroidGuideReader.kt",
    "com/matheus/trakvion/ui/CoverImage.kt",
    "com/matheus/trakvion/ui/PhoneScale.kt",
    "com/matheus/trakvion/ui/TrakvionApp.kt",
    "com/matheus/trakvion/ui/session/SessionViewModelFactory.kt",
    // Anúncio de abertura (AdMob): só no Android.
    "com/matheus/trakvion/ads/OpenAdController.kt",
    "com/matheus/trakvion/ads/OpenAdSplash.kt",
)

val generatedR = layout.buildDirectory.dir("generated/androidR")

sourceSets {
    main {
        kotlin.srcDir("../app/src/main/java")
        kotlin.exclude(androidOnly)
        kotlin.srcDir(generatedR)
    }
}

// Gera com.matheus.trakvion.R (textos e plurais) a partir do strings.xml do app Android, para as
// telas usarem stringResource(R.string.x) como no Android. Os textos de strings-pc.xml (mesmo nome)
// substituem os que falam de Android, tablet ou cabo OTG.
val generateAndroidR = tasks.register("generateAndroidR") {
    val stringsXml = file("../app/src/main/res/values/strings.xml")
    val pcStringsXml = file("strings-pc.xml")
    inputs.file(stringsXml)
    inputs.file(pcStringsXml)
    outputs.dir(generatedR)
    doLast {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsXml)
        val pcStrings = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pcStringsXml)
            .getElementsByTagName("string").let { list ->
                (0 until list.length).associate { (list.item(it) as Element).getAttribute("name") to list.item(it).textContent }
            }
        fun unescape(raw: String): String {
            var text = raw.trim()
            if (text.length >= 2 && text.startsWith("\"") && text.endsWith("\"")) text = text.substring(1, text.length - 1)
            val out = StringBuilder()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '\\' && i + 1 < text.length) {
                    when (val next = text[i + 1]) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'u' -> { out.append(text.substring(i + 2, i + 6).toInt(16).toChar()); i += 4 }
                        else -> out.append(next)
                    }
                    i += 2
                } else {
                    out.append(c); i++
                }
            }
            return out.toString()
        }
        fun literal(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
            .replace("\t", "\\t").replace("$", "\\$") + "\""

        val strings = doc.getElementsByTagName("string")
        val plurals = doc.getElementsByTagName("plurals")
        val code = StringBuilder()
        code.appendLine("// Gerado de app/src/main/res/values/strings.xml (build.gradle.kts). Não editar.")
        code.appendLine("package com.matheus.trakvion\n")
        code.appendLine("object R {")
        code.appendLine("    object string {")
        for (i in 0 until strings.length) {
            code.appendLine("        const val ${(strings.item(i) as Element).getAttribute("name")} = $i")
        }
        code.appendLine("    }")
        code.appendLine("    object plurals {")
        for (i in 0 until plurals.length) {
            code.appendLine("        const val ${(plurals.item(i) as Element).getAttribute("name")} = $i")
        }
        code.appendLine("    }")
        code.appendLine("}\n")
        code.appendLine("internal val stringTable: Array<String> = arrayOf(")
        for (i in 0 until strings.length) {
            val name = (strings.item(i) as Element).getAttribute("name")
            code.appendLine("    ${literal(unescape(pcStrings[name] ?: strings.item(i).textContent))},")
        }
        val unknown = pcStrings.keys - (0 until strings.length).map { (strings.item(it) as Element).getAttribute("name") }.toSet()
        check(unknown.isEmpty()) { "strings-pc.xml tem nomes que não existem no strings.xml: $unknown" }
        code.appendLine(")\n")
        code.appendLine("internal val pluralTable: Array<Map<String, String>> = arrayOf(")
        for (i in 0 until plurals.length) {
            val items = (plurals.item(i) as Element).getElementsByTagName("item")
            val entries = (0 until items.length).joinToString(", ") { j ->
                val item = items.item(j) as Element
                "${literal(item.getAttribute("quantity"))} to ${literal(unescape(item.textContent))}"
            }
            code.appendLine("    mapOf($entries),")
        }
        code.appendLine(")")
        val target = generatedR.get().file("com/matheus/trakvion/R.kt").asFile
        target.parentFile.mkdirs()
        target.writeText(code.toString())
    }
}
tasks.named("compileKotlin") { dependsOn(generateAndroidR) }

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.compose.material:material-icons-core:1.7.3")
    // Mesma versão que o Compose 1.9.3 já traz (evita duas cópias no .exe).
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    // O Android já traz o org.json; no PC ele vem da biblioteca de referência.
    implementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
    // Teste da tela de revisão da análise (Compose sem janela); não vai no app.
    testImplementation(compose.desktop.uiTestJUnit4)
}

compose.desktop {
    application {
        mainClass = "com.matheus.trakvion.desktop.MainKt"
        // O JDK 21 do toolchain (com jpackage) monta o .exe e o Java que vai junto com ele.
        javaHome = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
            .get().metadata.installationPath.asFile.absolutePath
        // O motor (trakvion.dll / libtrakvion.dylib) fica na pasta de recursos do app instalado ($APPDIR/resources).
        jvmArgs += listOf("-Djava.library.path=\$APPDIR/resources", "-Dfile.encoding=UTF-8")
        nativeDistributions {
            // .exe/.msi saem no Windows e .dmg no Mac (cada um só pode ser gerado no próprio sistema).
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Dmg)
            // Módulos do Java levados junto além dos que o Compose já inclui (memória livre do sistema;
            // java.net.http e java.prefs: ativação da licença e dados do teste grátis).
            modules("java.management", "jdk.management", "jdk.unsupported", "java.net.http", "java.prefs")
            packageName = "Trakvion"
            // Mesma versão do app Android (versionName em ../app/build.gradle.kts).
            packageVersion = Regex("""versionName\s*=\s*"([^"]+)"""")
                .find(file("../app/build.gradle.kts").readText())?.groupValues?.get(1) ?: "1.0.0"
            description = "Playback multitrack para palco"
            vendor = "Matheus"
            appResourcesRootDir.set(layout.projectDirectory.dir("native-libs-root"))
            windows {
                menu = true
                shortcut = true
                dirChooser = true
                menuGroup = "Trakvion"
                upgradeUuid = "6f1d8a52-3c1e-4b7a-9d2e-7a4c1f0b9e31"
                iconFile.set(layout.projectDirectory.file("icon.ico"))
            }
            macOS {
                bundleID = "com.matheus.trakvion"
                appCategory = "public.app-category.music"
                dockName = "Trakvion"
                // icon.icns é gerado do icon.png no Mac (build-mac.sh)
                layout.projectDirectory.file("icon.icns").asFile.takeIf { it.exists() }?.let { iconFile.set(it) }
                // Sem esta frase o macOS fecha o app ao usar o Bluetooth (pedal MIDI Bluetooth).
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSBluetoothAlwaysUsageDescription</key>
                        <string>O Trakvion usa o Bluetooth para receber os comandos do pedal MIDI Bluetooth.</string>
                    """.trimIndent()
                }
            }
        }
    }
}
