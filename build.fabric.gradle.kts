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
                runDir = "../../run/loadtest"
                property("beeings.loadtest.name", (findProperty("loadtest.name") ?: "adhoc").toString())
                property("beeings.loadtest.args",
                        (findProperty("loadtest.args") ?: "bees=0,layout=dense,players=2,model=stub").toString())
                property("beeings.scout", (findProperty("scout") ?: "").toString())
                vmArgs("-Xmx4G")
            }
        }
    }
    // Keep `build` honest about the harness compiling, without running it.
    tasks.named("check") { dependsOn("compileLoadtestJava") }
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
