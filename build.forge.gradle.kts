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
            workingDir.set(rootProject.layout.projectDirectory.dir("run/forge-$minecraftVersion-server"))
            args("--nogui")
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
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks {
    test { useJUnitPlatform() }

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
