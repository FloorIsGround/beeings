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

// The load-test harness (loadtest/README.md) runs on the primary version only; it is never shipped.
val primary = sc.current.version == "1.21.11"
val loadtest = if (primary) sourceSets.create("loadtest") {
    java.srcDirs(rootProject.file("loadtest/java"), rootProject.file("loadtest/neoforge/java"))
    resources.srcDirs(rootProject.file("loadtest/resources"), rootProject.file("loadtest/neoforge/resources"))
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
} else null

neoForge {
    version = sc.properties["deps.neo_loader"]
    mods {
        register("beeings") { sourceSet(sourceSets.main.get()) }
        loadtest?.let { set -> register("beeings_loadtest") { sourceSet(set) } }
    }
    loadtest?.let { addModdingDependenciesTo(it) }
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
        if (loadtest != null) register("serverLoadTest") {
            server()
            gameDirectory = rootProject.file("run/loadtest")
            sourceSet = loadtest
            loadedMods.set(listOf(mods["beeings"], mods["beeings_loadtest"]))
            programArgument("--nogui")
            systemProperty("beeings.loadtest.name", (findProperty("loadtest.name") ?: "adhoc").toString())
            systemProperty("beeings.loadtest.args",
                (findProperty("loadtest.args") ?: "bees=0,layout=dense,players=2,model=stub").toString())
            systemProperty("beeings.scout", (findProperty("scout") ?: "").toString())
            jvmArgument("-Xmx4G")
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
    // Keep `build` honest about the harness compiling, without running it.
    if (loadtest != null) named("check") { dependsOn("compileLoadtestJava") }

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
