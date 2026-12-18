plugins {
    java
    id("net.minecraftforge.gradle") version "7.0.40"
}

val minecraftVersion = sc.current.version
val forgeVersion = sc.properties["deps.forge_loader"]
val unobfuscated = sc.current.parsed >= "26.1"
val requiredJava = if (unobfuscated) JavaVersion.VERSION_25 else JavaVersion.VERSION_21
// Forge has no mixin entry in mods.toml: configs go in the jar manifest, and dev runs pass them as arguments.
val mixinConfigs = listOf("beeings.mixins.json", "beeings.client.mixins.json")

version = "${sc.properties["mod.version"]}+$minecraftVersion"
base.archivesName = "${sc.properties["mod.id"]}-forge"

java {
    withSourcesJar()
    targetCompatibility = requiredJava
    sourceCompatibility = requiredJava
    toolchain.languageVersion = JavaLanguageVersion.of(requiredJava.majorVersion)
}

// The load-test harness (loadtest/README.md) runs on the primary version only; it is never shipped.
val primary = minecraftVersion == "1.21.11"
val loadtest = if (primary) sourceSets.create("loadtest") {
    java.srcDirs(rootProject.file("loadtest/java"), rootProject.file("loadtest/forge/java"))
    resources.srcDirs(rootProject.file("loadtest/resources"), rootProject.file("loadtest/forge/resources"))
    compileClasspath += sourceSets.main.get().compileClasspath + sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath + sourceSets.main.get().output
} else null
// ForgeGradle 7 only launches runs named like its userdev configs (client, server, ...), so the load test is the
// "server" run in another mode, picked when runServerLoadTest or prepareLoadtestLaunch is requested.
val loadtestRun = loadtest != null && gradle.startParameter.taskNames.any {
    it.endsWith("runServerLoadTest") || it.endsWith("prepareLoadtestLaunch")
}
val loadtestRunDir = rootProject.file(findProperty("loadtest.runDir")?.toString() ?: "run/loadtest")

minecraft {
    // 1.21.x ships obfuscated; Forge runs it with Mojang's names. 26.1+ needs no mappings.
    if (!unobfuscated) mappings("official", minecraftVersion)
    runs {
        configureEach {
            mixinConfigs.forEach { args("--mixin.config=$it") }
        }
        register("client") {
            workingDir.set(rootProject.layout.projectDirectory.dir("run/forge-$minecraftVersion"))
            // Extra game arguments, e.g. -PclientArgs="--quickPlayMultiplayer 127.0.0.1:25570" (tools/smoke.py).
            findProperty("clientArgs")?.let { args(it.toString().split(" ")) }
        }
        register("server") {
            if (loadtestRun) {
                // Load-test mode: the harness mod, its mixins and the scenario properties (loadtest/README.md).
                workingDir.set(loadtestRunDir)
                args("--nogui", "--mixin.config=beeings-loadtest.mixins.json")
                mods {
                    register("beeings") { source(sourceSets.main.get()) }
                    register("beeings_loadtest") { source(loadtest!!) }
                }
                systemProperty("beeings.loadtest.name", (findProperty("loadtest.name") ?: "adhoc").toString())
                systemProperty("beeings.loadtest.args",
                    (findProperty("loadtest.args") ?: "bees=0,layout=dense,players=2,model=stub").toString())
                systemProperty("beeings.loadtest.loader", "forge")
                systemProperty("beeings.loadtest.mcVersion", minecraftVersion)
                systemProperty("beeings.loadtest.gitCommit", (findProperty("loadtest.gitCommit") ?: "").toString())
                systemProperty("beeings.loadtest.configHash", (findProperty("loadtest.configHash") ?: "").toString())
                systemProperty("beeings.scout", (findProperty("scout") ?: "").toString())
                jvmArgs("-Xmx4G")
            } else {
                workingDir.set(rootProject.layout.projectDirectory.dir("run/forge-$minecraftVersion-server"))
                args("--nogui")
            }
        }
    }
}

repositories {
    minecraft.mavenizer(this)
    maven(fg.forgeMaven)
    maven(fg.minecraftLibsMaven)
    mavenCentral()
}

dependencies {
    implementation(minecraft.dependency("net.minecraftforge:forge:$minecraftVersion-$forgeVersion"))
    sc.properties.getOrNull("deps.forge_eventbus")?.let {
        annotationProcessor("net.minecraftforge:eventbus-validator:$it")
    }
    // The "server" run's classpath is main's runtime classpath; in load-test mode the harness joins it.
    if (loadtestRun) runtimeOnly(loadtest!!.output)
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Pure-Java unit tests have zero Minecraft/loader dependencies: run them once on the canonical target
// during aggregate `./gradlew test|check|build`, while still compiling tests on every target and
// running them whenever a target is invoked directly (e.g. `./gradlew :1.21.11-forge:test`) or with -PtestAllTargets=true.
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
    if (loadtest != null) register("runServerLoadTest") {
        group = "minecraft"
        description = "Runs the Beeings load-test server (loadtest/README.md)."
        dependsOn("runServer")
    }
    if (loadtest != null) register("prepareLoadtestLaunch") {
        group = "minecraft"
        description = "Builds the load-test harness classes before running scenarios."
        dependsOn("loadtestClasses", "slimeLauncherMetadataForForge")
    }

    processResources {
        val props = mapOf(
            "id" to sc.properties["mod.id"],
            "version" to project.version.toString(),
            "minecraft" to sc.properties["mod.mc_compat"],
            "forge" to forgeVersion,
        )
        inputs.properties(props)
        filesMatching("META-INF/mods.toml") { expand(props) }
        exclude("fabric.mod.json", "META-INF/neoforge.mods.toml")
    }

    jar {
        manifest.attributes["MixinConfigs"] = mixinConfigs.joinToString(",")
    }

    named<Jar>("sourcesJar") { exclude("**/*.gguf") }

    withType<Jar> {
        from(rootProject.file("LICENSE")) { rename { "${it}_beeings" } }
    }

    withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }
}
