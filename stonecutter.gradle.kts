stonecutter active "1.21.11-fabric"

stonecutter parameters {
    val (version, loader) = current.project.split('-', limit = 2)
    properties {
        tags(version, loader)
    }
    // `//? if fabric {` / `//? if neoforge {` in sources.
    constants {
        match(loader, "fabric", "neoforge", "forge")
    }

    // Renames between versions. Sources are written with the newest names; older targets get the old ones.
    replacements {
        string(current.parsed >= "1.21.11") {
            replace("ResourceLocation", "Identifier")
            replace("net.minecraft.world.entity.animal.Bee;", "net.minecraft.world.entity.animal.bee.Bee;")
            replace("Lnet/minecraft/world/entity/animal/Bee;", "Lnet/minecraft/world/entity/animal/bee/Bee;")
        }
        // Fabric API took official names with 26.1.
        string(current.parsed >= "26.1") {
            replace("PayloadTypeRegistry.playS2C()", "PayloadTypeRegistry.clientboundPlay()")
            replace("PayloadTypeRegistry.playC2S()", "PayloadTypeRegistry.serverboundPlay()")
            replace("ServerTickEvents.END_WORLD_TICK", "ServerTickEvents.END_LEVEL_TICK")
        }
        // Vanilla renames seen on 26.3 (not checked on 26.1/26.2 yet).
        string(current.parsed >= "26.3") {
            replace("renderer.state.CameraRenderState", "renderer.state.level.CameraRenderState")
            replace("import net.minecraft.client.renderer.LightTexture;", "import net.minecraft.util.LightCoordsUtil;")
            replace("LightTexture.lightCoordsWithEmission(", "LightCoordsUtil.lightCoordsWithEmission(")
            replace("world.getDayTime()", "world.getDefaultClockTime()")
            replace("Minecraft.getInstance().options.hideGui", "Minecraft.getInstance().gui.hud.isHidden()")
            replace("BlockPos.withinManhattan(", "BlockPos.withinBoxByManhattanDistance(")
            replace("matrices.mulPose(camera.orientation)", "matrices.rotate(camera.orientation)")
            // NeoForge
            replace("event.getNewDamage()", "event.getInflictedDamage()")
            replace("import net.neoforged.neoforge.event.level.BlockEvent;", "import net.neoforged.neoforge.event.level.block.BreakBlockEvent;")
            replace("(BlockEvent.BreakEvent event)", "(BreakBlockEvent event)")
        }
    }
}

tasks.register<Exec>("collectReleaseJars") {
    group = "distribution"
    description = "Assembles all targets and collects downloadable release JARs, SHA256SUMS.txt, and RELEASE-MANIFEST.md into build/release/."
    dependsOn(subprojects.map { "${it.path}:assemble" })
    environment("JAVA_HOME", System.getProperty("java.home"))
    commandLine("bash", rootProject.file("tools/collect-release-jars.sh").absolutePath)
}
