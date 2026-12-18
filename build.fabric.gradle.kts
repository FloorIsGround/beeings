plugins {
    // Applies the right Loom for the Minecraft version (Mojang mappings when obfuscated, plain Loom on 26.1+).
    id("dev.kikugie.loom-back-compat")
}

version = "${sc.properties["mod.version"]}+${sc.current.version}"
base.archivesName = "${sc.properties["mod.id"]}-fabric"

val requiredJava: JavaVersion = when {
    sc.current.parsed >= "26.1" -> JavaVersion.VERSION_25
    else -> JavaVersion.VERSION_21
}
// Fabric-only extras (client GameTests, load-test harness) are written against this version.
val primary = sc.current.version == "1.21.11"

dependencies {
    minecraft("com.mojang:minecraft:${sc.current.version}")
    loomx.applyMojangMappings()
    modImplementation("net.fabricmc:fabric-loader:${sc.properties["deps.fabric_loader"]}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${sc.properties["deps.fabric_api"]}")

    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

loom {
    fabricModJsonPath = rootProject.file("src/main/resources/fabric.mod.json")
    runConfigs.all {
        runDirectory = rootProject.file("run/fabric-${sc.current.version}")
    }
    runConfigs.named("client") {
        // Extra game arguments, e.g. -PclientArgs="--quickPlayMultiplayer 127.0.0.1:25570" (tools/smoke.py).
        findProperty("clientArgs")?.let { programArgs(it.toString().split(" ")) }
    }
    runConfigs.named("server") {
        runDirectory = rootProject.file("run/fabric-${sc.current.version}-server")
    }
}

if (primary) {
    fabricApi {
        configureTests {
            createSourceSet = true
            modId = "beeings-client-test"
            enableGameTests = false
            enableClientGameTests = true
        }
    }
    // This version's game-test packet synchronizer can stall while joining a new world.
    loom.runs.named("clientGameTest") {
        property("fabric.client.gametest.disableNetworkSynchronizer")
    }

    // ---- Beeings load-test harness (measurement only; never shipped). See loadtest/README.md. ----
    val loadtest = sourceSets.create("loadtest") {
        java.srcDirs(rootProject.file("loadtest/java"))
        resources.srcDirs(rootProject.file("loadtest/resources"), rootProject.file("loadtest/fabric/resources"))
        compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().runtimeClasspath + sourceSets.main.get().output
    }
    val loadtestRunDir = rootProject.file(findProperty("loadtest.runDir")?.toString() ?: "run/loadtest")
    loom {
        mods {
            register("beeings") { sourceSet(sourceSets.main.get()) }
            register("beeings_loadtest") { sourceSet(loadtest) }
        }
        runs {
            register("serverLoadTest") {
                server()
                configName = "Beeings Load Test Server"
                source(loadtest)
                runDirectory = loadtestRunDir
                property("beeings.loadtest.name", (findProperty("loadtest.name") ?: "adhoc").toString())
                property("beeings.loadtest.args",
                        (findProperty("loadtest.args") ?: "bees=0,layout=dense,players=2,model=stub").toString())
                property("beeings.loadtest.loader", "fabric")
                property("beeings.loadtest.mcVersion", sc.current.version)
                property("beeings.loadtest.gitCommit", (findProperty("loadtest.gitCommit") ?: "").toString())
                property("beeings.loadtest.configHash", (findProperty("loadtest.configHash") ?: "").toString())
                property("beeings.scout", (findProperty("scout") ?: "").toString())
                vmArgs("-Xmx4G")
            }
        }
    }
    // Keep `build` honest about the harness compiling, without running it.
    tasks.named("check") { dependsOn("compileLoadtestJava") }
    // Generate a reusable JVM launcher so loadtest/run-all.sh pays Gradle configuration once per suite.
    tasks.register("prepareLoadtestLaunch") {
        group = "minecraft"
        description = "Builds the load-test harness and writes a reusable direct JVM launcher script."
        val runTask = tasks.named<JavaExec>("runServerLoadTest")
        dependsOn(provider { runTask.get().taskDependencies.getDependencies(runTask.get()) })
        val outDir = layout.buildDirectory.dir("loadtest")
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
            val nestedArgFiles = rawJvmArgs.filter { it.startsWith("@") && file(it.removePrefix("@")).isFile }
            val regularJvmArgs = rawJvmArgs.filterNot { it.startsWith("@") }.toMutableList()
            val hasClasspathInNested = nestedArgFiles.any { af ->
                val f = file(af.removePrefix("@"))
                f.isFile && f.readText().let { it.contains("-classpath") || it.contains("-cp") }
            }
            if (!hasClasspathInNested && regularJvmArgs.none { it == "-cp" || it == "-classpath" } && !execTask.classpath.isEmpty) {
                regularJvmArgs += "-classpath"
                regularJvmArgs += execTask.classpath.asPath
            }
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
}

java {
    withSourcesJar()
    targetCompatibility = requiredJava
    sourceCompatibility = requiredJava
    toolchain.languageVersion = JavaLanguageVersion.of(requiredJava.majorVersion)
}

// Pure-Java unit tests have zero Minecraft/loader dependencies: run them once on the canonical target
// during aggregate `./gradlew test|check|build`, while still compiling tests on every target and
// running them whenever a target is invoked directly (e.g. `./gradlew :1.21.4-fabric:test`) or with -PtestAllTargets=true.
val canonicalTestTarget = project.name == "1.21.11-fabric"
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
        onlyIf { canonicalTestTarget || runAllTargetTests || explicitTargetTest }
    }

    processResources {
        val props = mapOf(
            "id" to sc.properties["mod.id"],
            "version" to project.version.toString(),
            "minecraft" to sc.properties["mod.mc_compat"],
            "loader" to sc.properties["deps.fabric_loader"],
            "fabric_api" to sc.properties["deps.fabric_api"],
            "java" to requiredJava.majorVersion,
        )
        inputs.properties(props)
        filesMatching("fabric.mod.json") { expand(props) }
        exclude("META-INF/neoforge.mods.toml", "META-INF/mods.toml")
    }

    // The bundled models ship in the main jar only.
    named<Jar>("sourcesJar") { exclude("**/*.gguf") }

    withType<Jar> {
        from(rootProject.file("LICENSE")) { rename { "${it}_beeings" } }
    }
}
