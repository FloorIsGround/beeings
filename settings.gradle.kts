pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/") { name = "FabricMC" }
        maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie Releases" }
        maven("https://maven.kikugie.dev/snapshots") { name = "KikuGie Snapshots" }
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.10"
    // Picks the right Loom for obfuscated (<=1.21.11, Mojang mappings) and unobfuscated (26.1+) versions.
    id("dev.kikugie.loom-back-compat") version "0.4.3"
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

stonecutter {
    create(rootProject) {
        // Each Minecraft version gets one subproject per loader: versions/<mc>-<loader>, built by build.<loader>.gradle.kts.
        fun match(version: String, vararg loaders: String) {
            for (loader in loaders) version("$version-$loader", version).buildscript("build.$loader.gradle.kts")
        }

        match("1.21.4", "fabric", "neoforge", "forge")
        match("1.21.8", "fabric", "neoforge", "forge")
        match("1.21.11", "fabric", "neoforge", "forge")
        match("26.3", "fabric", "neoforge", "forge")
        vcsVersion = "1.21.11-fabric"
    }
}

rootProject.name = "beeings"
