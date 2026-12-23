// Versão Windows do Trakvion: build próprio, separado do app Android (que não muda nada aqui).
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "TrakvionDesktop"
