plugins {
    id("dev.kikugie.loom-back-compat")
    id("me.modmuss50.mod-publish-plugin")
    id("maven-publish")
}

val minecraftVersion = stonecutter.current.version
val modVersion = property("mod.version").toString()
val fabricMinecraftRange = property("mod.fabric_mc_range").toString()
val targetJavaVersion = when {
    stonecutter.eval(minecraftVersion, ">=26.1") -> 25
    stonecutter.eval(minecraftVersion, ">=1.20.5") -> 21
    else -> 17
}
val requiredJava = JavaVersion.toVersion(targetJavaVersion)
val archiveVersionValue = "$modVersion+$minecraftVersion-fabric"

version = modVersion
group = property("mod.group").toString()
base.archivesName = property("mod.id").toString()

tasks.withType<AbstractArchiveTask>().configureEach {
    archiveVersion.set(archiveVersionValue)
}

dependencies {
    components {
        withModule("net.fabricmc.fabric-api:fabric-api-bom") {
            allVariants {
                withDependencyConstraints {
                    filter { it.group == "net.fabricmc.fabric-api" }.forEach { constraint ->
                        val ver = constraint.versionConstraint.requiredVersion
                        if (ver.isNotEmpty()) {
                            constraint.version {
                                require("")
                                prefer(ver)
                            }
                        }
                    }
                }
            }
        }
    }

    minecraft("com.mojang:minecraft:$minecraftVersion")
    loomx.applyMojangMappings()
    modImplementation("net.fabricmc:fabric-loader:${property("deps.fabric_loader")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api") {
        version { strictly(property("deps.fabric_api").toString()) }
    }
    implementation("dev.onvoid.webrtc:webrtc-java:${property("deps.webrtc_java")}")
    include("dev.onvoid.webrtc:webrtc-java:${property("deps.webrtc_java")}")
}

loom {
    fabricModJsonPath = rootProject.file("src/main/resources/fabric.mod.json")
    decompilerOptions.named("vineflower") {
        options.put("mark-corresponding-synthetics", "1")
    }
    runConfigs.all {
        preferGradleTask = true
        generateRunConfig = true
        runDirectory = rootProject.file("run")
        jvmArguments.add("-Dmixin.debug.export=true")
    }
}

java {
    withSourcesJar()
    sourceCompatibility = requiredJava
    targetCompatibility = requiredJava
    toolchain {
        vendor = JvmVendorSpec.ADOPTIUM
        languageVersion = JavaLanguageVersion.of(targetJavaVersion)
    }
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
        "mc" to fabricMinecraftRange,
        "packVersions" to if (modernPackFormat) {
            val minVer = if (packFormatMinor == null) "$packFormat, 0" else "$packFormat, $packFormatMinor"
            val maxVer = if (packFormatMinor == null) "$packFormat" else "[$minVer]"
            "\"min_format\": [$minVer],\n    \"max_format\": $maxVer,"
        } else {
            "\"pack_format\": $packFormat,"
        },
        "modName" to project.property("mod.name"),
        "modId" to project.property("mod.id"),
        "modDescription" to project.property("mod.description"),
        "authors" to project.property("mod.authors"),
        "license" to project.property("mod.license"),
        "homepage" to project.property("mod.homepage"),
        "issues" to project.property("mod.issues"),
        "sources" to project.property("mod.sources"),
        "environment" to project.property("mod.environment"),
        "fl" to project.property("deps.fabric_loader"),
        "fapi" to project.property("deps.fabric_api"),
        "java" to "JAVA_$targetJavaVersion"
    )
    inputs.properties(props)
    exclude("META-INF/mods.toml", "META-INF/neoforge.mods.toml")
    filesMatching(listOf("fabric.mod.json", "pack.mcmeta", "*.mixins.json")) {
        expand(props)
    }
}

tasks.register<Copy>("buildAndCollect") {
    group = "build"
    from(loomx.modJar.flatMap { it.archiveFile }, loomx.modSourcesJar.flatMap { it.archiveFile })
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

val modJarFile = loomx.modJar.flatMap { it.archiveFile }
val sourcesJarFile = loomx.modSourcesJar.flatMap { it.archiveFile }

publishMods {
    file = modJarFile
    dryRun.set(publishDryRun)
    version = archiveVersionValue
    displayName = "${property("mod.name")} $modVersion - Fabric $minecraftVersion"
    changelog = providers.fileContents(rootProject.layout.projectDirectory.file("CHANGELOG.md")).asText
    type = releaseType
    modLoaders.add("fabric")

    if (modrinthId.isNotBlank()) {
        modrinth {
            projectId = modrinthId
            accessToken.set(modrinthToken)
            compatibleVersions.forEach { minecraftVersions.add(it) }
            environment.set(publishEnvironment)
            requires("fabric-api")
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
            requires("fabric-api")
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
