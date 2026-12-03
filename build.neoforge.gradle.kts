plugins {
    id("net.neoforged.moddev")
    id("neoforge-mutex")
    id("me.modmuss50.mod-publish-plugin")
    id("maven-publish")
}

val minecraftVersion = stonecutter.current.version
val neoForgeVersion = property("deps.neoforge_version").toString()
val modVersion = property("mod.version").toString()
val neoForgeMinecraftRange = property("mod.neoforge_mc_range").toString()
val targetJavaVersion = when {
    stonecutter.eval(minecraftVersion, ">=26.1") -> 25
    stonecutter.eval(minecraftVersion, ">=1.20.5") -> 21
    else -> 17
}
val archiveVersionValue = "$modVersion+$minecraftVersion-neoforge"

version = modVersion
group = property("mod.group").toString()
base.archivesName = property("mod.id").toString()

tasks.withType<AbstractArchiveTask>().configureEach {
    archiveVersion.set(archiveVersionValue)
}

neoForge {
    version = neoForgeVersion
    runs {
        create("client") { client(); gameDirectory = rootProject.file("run") }
        create("server") { server(); gameDirectory = rootProject.file("run") }
    }
    mods.create(property("mod.id").toString()) { sourceSet(sourceSets.main.get()) }
}

dependencies {
    val webrtcVersion = property("deps.webrtc_java").toString()
    implementation("dev.onvoid.webrtc:webrtc-java:$webrtcVersion")
    jarJar("dev.onvoid.webrtc:webrtc-java:$webrtcVersion")
    "additionalRuntimeClasspath"("dev.onvoid.webrtc:webrtc-java:$webrtcVersion")
}

java {
    withSourcesJar()
    toolchain {
        vendor = JvmVendorSpec.ADOPTIUM
        languageVersion = JavaLanguageVersion.of(targetJavaVersion)
    }
    sourceCompatibility = JavaVersion.toVersion(targetJavaVersion)
    targetCompatibility = JavaVersion.toVersion(targetJavaVersion)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(targetJavaVersion)
}

tasks.processResources {
    val modernPackFormat = stonecutter.eval(minecraftVersion, ">=1.21.11")
    val packFormat = project.property("deps.resource_pack_format")
    val packFormatMinor = project.findProperty("deps.resource_pack_minor")
    val props = mapOf(
        "version" to modVersion,
        "mc" to neoForgeMinecraftRange,
        "packVersions" to if (modernPackFormat) {
            val minVer = if (packFormatMinor == null) "$packFormat, 0" else "$packFormat, $packFormatMinor"
            val maxVer = if (packFormatMinor == null) "$packFormat" else "[$minVer]"
            "\"min_format\": [$minVer],\n    \"max_format\": $maxVer,"
        } else {
            "\"pack_format\": $packFormat,"
        },
        "neoforge" to neoForgeVersion,
        "modName" to project.property("mod.name"),
        "modId" to project.property("mod.id"),
        "modDescription" to project.property("mod.description"),
        "authors" to project.property("mod.authors"),
        "license" to project.property("mod.license"),
        "java" to "JAVA_$targetJavaVersion"
    )
    inputs.properties(props)
    exclude("fabric.mod.json", "META-INF/mods.toml")
    filesMatching(listOf("META-INF/neoforge.mods.toml", "pack.mcmeta", "*.mixins.json")) {
        expand(props)
    }
}

tasks.register<Copy>("buildAndCollect") {
    group = "build"
    from(tasks.named("jar"), tasks.named("sourcesJar"))
    into(rootProject.layout.buildDirectory.file("libs/$modVersion"))
    dependsOn("build")
}

val modrinthId = findProperty("publish.modrinth")?.toString()?.trim().orEmpty()
val curseforgeId = findProperty("publish.curseforge")?.toString()?.trim().orEmpty()
val modrinthToken = providers.gradleProperty("publish.modrinth_token")
    .orElse(providers.gradleProperty("MODRINTH_TOKEN"))
    .orElse(providers.environmentVariable("MODRINTH_TOKEN"))
    .filter { it.isNotBlank() }
val curseforgeToken = providers.gradleProperty("publish.curseforge_token")
    .orElse(providers.gradleProperty("CURSEFORGE_TOKEN"))
    .orElse(providers.environmentVariable("CURSEFORGE_TOKEN"))
    .filter { it.isNotBlank() }

val missingRequiredToken =
    (modrinthId.isNotBlank() && !modrinthToken.isPresent) ||
    (curseforgeId.isNotBlank() && !curseforgeToken.isPresent)

val publishDryRun = providers.gradleProperty("publish.dry_run")
    .map(String::toBooleanStrict)
    .orElse(missingRequiredToken)

val compatibleVersions = stonecutter.properties.rawOrNull("mod.mc_releases")
    ?.asList()?.map { it.asPrimitive().content.toString() }
    ?: listOf(minecraftVersion)

val releaseType = when (property("publish.release_type").toString().lowercase()) {
    "stable" -> me.modmuss50.mpp.ReleaseType.STABLE
    "beta" -> me.modmuss50.mpp.ReleaseType.BETA
    "alpha" -> me.modmuss50.mpp.ReleaseType.ALPHA
    else -> throw GradleException("publish.release_type must be stable, beta, or alpha")
}

val publishEnvironment = when (findProperty("mod.environment")?.toString() ?: "*") {
    "client" -> me.modmuss50.mpp.platforms.modrinth.ModrinthEnvironment.CLIENT_ONLY
    "server" -> me.modmuss50.mpp.platforms.modrinth.ModrinthEnvironment.SERVER_ONLY
    "*" -> me.modmuss50.mpp.platforms.modrinth.ModrinthEnvironment.CLIENT_AND_SERVER
    else -> throw GradleException("mod.environment must be client, server, or *")
}

val modJarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
val sourcesJarFile = tasks.named<Jar>("sourcesJar").flatMap { it.archiveFile }

publishMods {
    file = modJarFile
    dryRun.set(publishDryRun)
    version = archiveVersionValue
    displayName = "${property("mod.name")} $modVersion - NeoForge $minecraftVersion"
    changelog = providers.fileContents(rootProject.layout.projectDirectory.file("CHANGELOG.md")).asText
    type = releaseType
    modLoaders.add("neoforge")

    if (modrinthId.isNotBlank()) {
        modrinth {
            projectId = modrinthId
            accessToken.set(modrinthToken)
            compatibleVersions.forEach { minecraftVersions.add(it) }
            environment.set(publishEnvironment)
            additionalFile(sourcesJarFile) {
                type = me.modmuss50.mpp.platforms.modrinth.ModrinthApi.AdditionalFileType.SOURCES_JAR
            }
        }
    }

    if (curseforgeId.isNotBlank()) {
        curseforge {
            projectId = curseforgeId
            accessToken.set(curseforgeToken)
            compatibleVersions.forEach { minecraftVersions.add(it) }
            client = publishEnvironment != me.modmuss50.mpp.platforms.modrinth.ModrinthEnvironment.SERVER_ONLY
            server = publishEnvironment != me.modmuss50.mpp.platforms.modrinth.ModrinthEnvironment.CLIENT_ONLY
            additionalFile(sourcesJarFile) {
                name = "Sources"
            }
        }
    }
}

val mavenUrl = findProperty("mod.maven_url")?.toString()?.trim().orEmpty()
publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = project.group.toString()
            artifactId = base.archivesName.get()
            version = archiveVersionValue
        }
    }
    if (mavenUrl.isNotBlank()) {
        repositories {
            maven {
                name = "releaseMaven"
                url = uri(mavenUrl)
                credentials(PasswordCredentials::class)
            }
        }
    }
}
