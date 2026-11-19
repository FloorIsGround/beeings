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
}
