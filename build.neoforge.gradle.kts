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

val loadtestRunDir = rootProject.file(findProperty("loadtest.runDir")?.toString() ?: "run/loadtest")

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
            gameDirectory = loadtestRunDir
            sourceSet = loadtest
            loadedMods.set(listOf(mods["beeings"], mods["beeings_loadtest"]))
            programArgument("--nogui")
            systemProperty("beeings.loadtest.name", (findProperty("loadtest.name") ?: "adhoc").toString())
            systemProperty("beeings.loadtest.args",
                (findProperty("loadtest.args") ?: "bees=0,layout=dense,players=2,model=stub").toString())
            systemProperty("beeings.loadtest.loader", "neoforge")
            systemProperty("beeings.loadtest.mcVersion", sc.current.version)
            systemProperty("beeings.loadtest.gitCommit", (findProperty("loadtest.gitCommit") ?: "").toString())
            systemProperty("beeings.loadtest.configHash", (findProperty("loadtest.configHash") ?: "").toString())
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

// Pure-Java unit tests have zero Minecraft/loader dependencies: run them once on the canonical target
// during aggregate `./gradlew test|check|build`, while still compiling tests on every target and
// running them whenever a target is invoked directly (e.g. `./gradlew :1.21.11-neoforge:test`) or with -PtestAllTargets=true.
val runAllTargetTests = providers.gradleProperty("testAllTargets").map { it.toBoolean() }.getOrElse(false)
val explicitTargetTest = gradle.startParameter.taskNames.any { task ->
    val normalized = task.removePrefix(":")
    normalized == "${project.name}:test" ||
        normalized == "${project.name}:check" ||
        normalized == "${project.name}:build"
}

tasks {
    test {
        useJUnitPlatform()
        onlyIf { runAllTargetTests || explicitTargetTest }
    }
    // Keep `build` honest about the harness compiling, without running it.
    if (loadtest != null) named("check") { dependsOn("compileLoadtestJava") }
    if (loadtest != null) register("prepareLoadtestLaunch") {
        group = "mod development"
        description = "Builds the load-test harness and writes a reusable direct JVM launcher script."
        val runTask = project.tasks.named("runServerLoadTest", JavaExec::class.java)
        dependsOn("createServerLoadTestLaunchScript")
        val outDir = layout.buildDirectory.dir("loadtest")
        val moddevClasspathFile = layout.buildDirectory.file("moddev/serverLoadTestRunClasspath.txt")
        outputs.dir(outDir)
        doLast {
            val execTask = runTask.get()
            val dir = outDir.get().asFile.apply { mkdirs() }
            val javaExe = execTask.javaLauncher.orNull?.executablePath?.asFile?.absolutePath ?: execTask.executable ?: "java"
            fun shQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"
            fun argQuote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            val rawJvmArgs = execTask.allJvmArgs.filterNot {
                it.startsWith("-Dbeeings.loadtest.") || it.startsWith("-Dbeeings.scout")
            }
            val nestedArgFiles = mutableListOf("@" + moddevClasspathFile.get().asFile.absolutePath)
            nestedArgFiles += rawJvmArgs.filter { it.startsWith("@") && file(it.removePrefix("@")).isFile }
            val regularJvmArgs = rawJvmArgs.filterNot { it.startsWith("@") }
            val jvmArgsFile = dir.resolve("jvm.args")
            jvmArgsFile.writeText(regularJvmArgs.joinToString("\n", postfix = "\n") { argQuote(it) })
            val extraEnv = execTask.environment.filter { (k, v) -> System.getenv(k) != v.toString() }
            val allProgramArgs = execTask.args.orEmpty() + execTask.argumentProviders.flatMap { it.asArguments() }
            val script = buildString {
                appendLine("#!/usr/bin/env bash")
                appendLine("set -euo pipefail")
                appendLine("RUN_DIR=\"\$1\"")
                appendLine("shift")
                appendLine("mkdir -p \"\$RUN_DIR\"")
                appendLine("cd \"\$RUN_DIR\"")
                for ((k, v) in extraEnv) {
                    appendLine("export $k=${shQuote(v.toString())}")
                }
                append("exec ${shQuote(javaExe)} ${shQuote("@" + jvmArgsFile.absolutePath)}")
                for (af in nestedArgFiles) append(" ${shQuote(af)}")
                append(" \"\$@\" ${shQuote(execTask.mainClass.get())}")
                for (arg in allProgramArgs) append(" ${shQuote(arg)}")
                appendLine()
            }
            val launchSh = dir.resolve("launch.sh")
            launchSh.writeText(script)
            launchSh.setExecutable(true)
        }
    }

    processResources {
        val props = mapOf(
            "id" to sc.properties["mod.id"],
            "version" to project.version.toString(),
            "minecraft" to sc.properties["mod.mc_compat"],
            "iconKey" to if (sc.eval(sc.current.version, ">=26.1")) "iconFile" else "logoFile",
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
