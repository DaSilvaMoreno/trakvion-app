import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseKeystore: Properties? =
    File(System.getProperty("user.home"), "Documents/Trakvion-chave/keystore.properties")
        .takeIf { it.isFile }
        ?.let { props -> Properties().apply { props.inputStream().use { load(it) } } }

android {
    namespace = "com.matheus.trakvion"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.matheus.trakvion"
        minSdk = 26
        targetSdk = 37
        versionCode = 106
        versionName = "1.0.1"
        // Testes no aparelho (androidTest): a análise de estrutura com os modelos do APK.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Anúncio de abertura (Etapa 5.1). Por padrão usa os IDs de TESTE do Google (anúncio com a
        // etiqueta "Test Ad"): clicar em anúncio real do próprio app pode bloquear a conta do AdMob.
        // Os IDs reais só entram com: ./gradlew bundleRelease -PanunciosReais -PadmobAppId=... -PadmobAdUnitId=...
        val realAds = project.hasProperty("anunciosReais")
        manifestPlaceholders["admobAppId"] =
            if (realAds) (project.property("admobAppId") as String) else "ca-app-pub-3940256099942544~3347511713"
        buildConfigField(
            "String", "OPEN_AD_UNIT_ID",
            if (realAds) "\"${project.property("admobAdUnitId")}\"" else "\"ca-app-pub-3940256099942544/9257395921\"",
        )

        ndk {
            // armeabi-v7a: Galaxy Tab A (SM-T510) é 32 bits. x86_64: emuladores.
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    // Chave da versão oficial (Etapa 5.0): fica fora do projeto, em Documentos\Trakvion-chave, e só o
    // usuário tem a senha. Sem o arquivo, o release sai sem assinatura (não instala).
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore.getProperty("storeFile"))
                storePassword = releaseKeystore.getProperty("storePassword")
                keyAlias = releaseKeystore.getProperty("keyAlias")
                keyPassword = releaseKeystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // -PtrakvionTestSign: release otimizado assinado com a chave de teste, para conferir o R8
            // no aparelho por cima da versão de teste antiga.
            signingConfig = when {
                project.hasProperty("trakvionTestSign") -> signingConfigs.getByName("debug")
                releaseKeystore != null -> signingConfigs.getByName("release")
                else -> null
            }
        }
        debug {
            // A versão de teste convive com a oficial no mesmo aparelho ("Trakvion Teste").
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-teste"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        buildConfig = true
        compose = true
        prefab = true
    }
    // Separação por IA: o modelo (htdemucs.onnx, ~90 MB) vai sem compressão, para o motor ler direto do APK.
    // Fica fora do Git, em separator-model/ (ver desktop/separator/LEIA-ME.md).
    sourceSets["main"].assets.srcDir("separator-model")
    // Análise de estrutura: os 8 arquivos do All-In-One (~26 MB), também fora do Git, em analyzer-model/analyzer/
    // (ver desktop/analyzer/LEIA-ME.md).
    sourceSets["main"].assets.srcDir("analyzer-model")
    // Leitura da voz guia: o Whisper base q8_0 (82 MB) e o Silero VAD, também fora do Git, em guide-model/guide/
    // (desktop/guide/fetch-whisper.ps1 baixa; ver desktop/guide/LEIA-ME.md). Sem compressão: lidos direto do APK.
    sourceSets["main"].assets.srcDir("guide-model")
    androidResources {
        noCompress += listOf("onnx", "bin")
    }
    packaging {
        jniLibs {
            // ONNX Runtime só nos aparelhos de 64 bits (os de 32 bits não têm memória para a separação); o
            // Trakvion usa a API C dele direto, sem a parte Java.
            excludes += listOf("lib/armeabi-v7a/libonnxruntime.so", "lib/*/libonnxruntime4j_jni.so")
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation(libs.oboe)
    implementation(libs.onnxruntime.android)
    implementation(libs.play.services.ads)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)

    testImplementation(libs.junit)
    // org.json do android.jar é só um esqueleto nos testes locais; esta é a implementação real.
    testImplementation(libs.org.json)
    // Teste da análise no aparelho (AnalysisOnDeviceTest).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)

    debugImplementation(libs.androidx.compose.ui.tooling)
}
