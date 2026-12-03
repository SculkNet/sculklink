pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie Releases" }
        maven("https://maven.kikugie.dev/snapshots") { name = "KikuGie Snapshots" }
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases/")
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.10.1"
    id("dev.kikugie.loom-back-compat") version "0.4.3"
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = extensions.extraProperties.get("mod.id").toString()
val loomVersion = extensions.extraProperties.get("loomx.loom_version").toString()
gradle.beforeProject {
    extensions.extraProperties.set("loomx.loom_version", loomVersion)
}

stonecutter {
    create(rootProject) {
        fun match(project: String, vararg loaders: String) {
            for (loader in loaders) {
                version("$project-$loader", project).buildscript("build.$loader.gradle.kts")
            }
        }

        match("1.21.1", "fabric", "neoforge")
        vcsVersion = "1.21.1-fabric"
    }
}
