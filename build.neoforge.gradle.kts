import dev.kikugie.stonecutter.controller.task.StonecutterTaskMutexService

plugins {
    id("net.neoforged.moddev") version "2.0.148"
}

version = "${sc.properties["mod.version"]}+${sc.current.version}"
base.archivesName = "${sc.properties["mod.id"]}-neoforge"

val requiredJava: JavaVersion = when {
    sc.current.parsed >= "26.1" -> JavaVersion.VERSION_25
    else -> JavaVersion.VERSION_21
}

neoForge {
    version = sc.properties["deps.neo_loader"]
    mods {
        register("beeings") { sourceSet(sourceSets.main.get()) }
    }
    runs {
        register("client") {
            gameDirectory = rootProject.file("run/neoforge-${sc.current.version}")
            client()
            // Extra game arguments, e.g. -PclientArgs="--quickPlayMultiplayer 127.0.0.1:25570" (tools/smoke.py).
            findProperty("clientArgs")?.let { programArguments.addAll(it.toString().split(" ")) }
        }
        register("server") {
            gameDirectory = rootProject.file("run/neoforge-${sc.current.version}-server")
            server()
        }
    }
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    withSourcesJar()
    targetCompatibility = requiredJava
    sourceCompatibility = requiredJava
    toolchain.languageVersion = JavaLanguageVersion.of(requiredJava.majorVersion)
}

tasks {
    test { useJUnitPlatform() }

    processResources {
        val props = mapOf(
            "id" to sc.properties["mod.id"],
            "version" to project.version.toString(),
            "minecraft" to sc.properties["mod.mc_compat"],
        )
        inputs.properties(props)
        filesMatching("META-INF/neoforge.mods.toml") { expand(props) }
        exclude("fabric.mod.json", "META-INF/mods.toml")
    }

    named("createMinecraftArtifacts") {
        dependsOn("stonecutterGenerate")
        usesService(StonecutterTaskMutexService.create(gradle, name))
    }

    named<Jar>("sourcesJar") { exclude("**/*.gguf") }

    withType<Jar> {
        from(rootProject.file("LICENSE")) { rename { "${it}_beeings" } }
    }
}
