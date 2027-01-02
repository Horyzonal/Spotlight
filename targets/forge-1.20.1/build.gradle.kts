import java.util.zip.ZipFile
import java.nio.ByteBuffer

buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("com.electronwill.night-config:toml:3.6.6") }
}

plugins {
    id("net.neoforged.moddev.legacyforge")
    id("org.jetbrains.kotlin.jvm")
}

repositories {
    mavenCentral()
    maven("https://thedarkcolour.github.io/KotlinForForge/")
}

dependencies {
    implementation("thedarkcolour:kotlinforforge:${project.property("kff_version")}")
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")
}

base {
    archivesName.set("spotlight-forge-mc${project.property("minecraft_version")}")
}

kotlin {
    jvmToolchain(17)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=17")
}

tasks.withType<JavaExec>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(project.property("java_version").toString().toInt())
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("META-INF/mods.toml") {
        expand("version" to project.version)
    }
}

val launcher = sourceSets.create("launcher")
configurations[launcher.implementationConfigurationName].extendsFrom(configurations.implementation.get())
val loader = project.property("loader").toString()
val minecraftVersion = project.property("minecraft_version").toString()
val kffVersion = project.property("kff_version").toString()
if (loader !in listOf("forge", "neoforge")) throw GradleException("Use -Ploader=forge or -Ploader=neoforge")
layout.buildDirectory.set(file(if (loader == "forge") "build" else "build/neoforge"))
legacyForge {
    enable {
        if (loader == "neoforge") neoForgeVersion = project.property("neoforge_version").toString()
        else forgeVersion = project.property("forge_version").toString()
        setDisableRecompilation(true)
    }
    runs {
        create("client") {
            client()
            gameDirectory = file("run/$loader-$minecraftVersion")
            if (project.hasProperty("clientDebug")) jvmArgument("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005")
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                jvmArgument("-Dspotlight.visualPing=$ping")
            }
        }
        create("client2") {
            client()
            gameDirectory = file("run/client2")
            if (project.hasProperty("clientDebug")) jvmArgument("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5006")
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                jvmArgument("-Dspotlight.visualPing=$ping")
            }
        }
    }
    addModdingDependenciesTo(sourceSets.test.get())
    addModdingDependenciesTo(launcher)
    mods { create("spotlight") { sourceSet(sourceSets.main.get()) } }
}

mixin {
    add(sourceSets.main.get(), "spotlight.refmap.json")
    config("spotlight.mixins.json")
    config("spotlight-optional.mixins.json")
}

tasks.register("buildClasspath") {
    group = "help"
    description = "Write resolved main/test classpaths for porting and loader harnesses."
    dependsOn("createMinecraftArtifacts")
    doLast {
        val directory = layout.buildDirectory.dir("classpath").get().asFile
        directory.mkdirs()
        directory.resolve("main.txt").writeText(sourceSets.main.get().compileClasspath.asPath)
        directory.resolve("test.txt").writeText(sourceSets.test.get().runtimeClasspath.asPath)
    }
}

tasks.register<JavaExec>("furnaceCalculatorCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.FurnaceCalculatorCheckKt")
    enableAssertions = true
}

tasks.register<JavaExec>("fuelDiscoveryCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.FuelDiscoveryCheckKt")
    enableAssertions = true
}

listOf(
    "clipboardHistoryCheck" to "zone.hory.spotlight.platform.ClipboardHistoryCheck",
    "notificationHistoryCheck" to "zone.hory.spotlight.ui.NotificationHistoryCheck",
    "worldFactsCheck" to "zone.hory.spotlight.platform.WorldFactsCheckKt",
    "adaptiveSearchCheck" to "zone.hory.spotlight.core.AdaptiveSearchCheck",
    "chatFontsCheck" to "zone.hory.spotlight.ui.ChatFontsCheckKt",
).forEach { (task, checkClass) ->
    tasks.register<JavaExec>(task) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(checkClass)
        enableAssertions = true
    }
}

tasks.register<JavaExec>("coreCheck") {
    group = "verification"
    description = "Run Kotlin core assertions without a test framework."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.CoreCheckKt")
    enableAssertions = true
}

tasks.register<JavaExec>("platformCheck") {
    group = "verification"
    description = "Run Minecraft platform assertions."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.PlatformCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("paletteCheck") {
    group = "verification"
    description = "Run palette flow assertions."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.PaletteFlowKt")
    enableAssertions = true
}

tasks.register<JavaExec>("requestedCoreCheck") {
    group = "verification"
    description = "Check calculator, bindings, locations and sync reconciliation."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.RequestedCoreCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("commandSuggestionCheck") {
    group = "verification"
    description = "Check typed command spans, registry metadata and Brigadier contexts."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.CommandSuggestionTreeCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("paletteShortcutCheck") {
    group = "verification"
    description = "Check keyboard routes and preserve text-editing shortcuts."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.PaletteShortcutsCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("macroCheck") {
    group = "verification"
    description = "Check macro parsing, typed expansion, persistence and injection boundaries."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.MacroCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("macroRuntimeCheck") {
    group = "verification"
    description = "Check macro variable discovery and stable command descriptors."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.MacroRuntimeCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("themeCheck") {
    group = "verification"
    description = "Check original theme defaults, config validation and safe loading."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.ThemeCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("menuLayoutCheck") {
    group = "verification"
    description = "Check grouped shortcut headings and keyboard scrolling."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.MenuLayoutCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("macroCompletionCheck") {
    group = "verification"
    description = "Check placeholder autocomplete filtering and safe replacement spans."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.MacroCompletionCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("addLocationCheck") {
    group = "verification"
    description = "Check strict clipboard coordinate parsing."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.AddLocationCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("furnaceCalculatorLayoutCheck") {
    group = "verification"
    description = "Check furnace calculator layout reflow and dimensions."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.FurnaceCalculatorLayoutCheckKt")
    enableAssertions = true
}

tasks.register<JavaExec>("nearestBlockSearchCheck") {
    group = "verification"
    description = "Check nearest-first block search against brute-force results."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.NearestBlockSearchCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("blockHitActionsCheck") {
    group = "verification"
    description = "Check bounded hit actions and stale-world rejection."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.BlockHitActionsCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("paletteClickCheck") {
    group = "verification"
    description = "Check result click routing and centered menus."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.PaletteClickCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("extendedOptionsCheck") {
    group = "verification"
    description = "Check full integer-bound FOV/gamma parsing and atomic persistence."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.ExtendedOptionsCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("runnerGamesCheck") {
    group = "verification"
    description = "Check Snake and Dino gameplay."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.games.RunnerGamesCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("puzzleGamesCheck") {
    group = "verification"
    description = "Check 2048 and Tetris gameplay."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.games.PuzzleGamesCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("serverPluginsCheck") {
    group = "verification"
    description = "Check inferred server namespaces and isolated completion timeout."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.ServerPluginsCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("styledTextCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.StyledTextCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("creativeBannerCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.CreativeBannerCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("textEditorCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.TextEditorScreenCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("colorPickerCheck") {
    group = "verification"
    description = "Check RGB/HSV conversion and gradient color-stop editing."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.ColorPickerCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("regionSelectionCheck") {
    group = "verification"
    description = "Check fill/clone selection state, command bounds and volume."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.RegionSelectionCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("ingredientAllocationCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.IngredientAllocationCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("recipeIndexCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.RecipeIndexCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("soundControlsCheck") {
    group = "verification"
    description = "Check sound instance identity, stale tokens and playback input bounds."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.SoundControlsCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("musicTracksCheck") {
    group = "verification"
    description = "Check named recordings, exact-file playback and sound-pack resolution."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.MusicTracksCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("nowPlayingWidgetCheck") {
    group = "verification"
    description = "Check compact footer widget layout bounds."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.NowPlayingWidgetCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("themeLibraryCheck") {
    group = "verification"
    description = "Check Catppuccin presets, custom themes and safe theme application."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.ThemeLibraryCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("bannerPatternGridCheck") {
    group = "verification"
    description = "Check loom-style banner grid layout and navigation."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.BannerPatternGridCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("plaintextReconnectGuardCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.PlaintextReconnectGuardCheckKt")
    enableAssertions = true
}

tasks.register<JavaExec>("itemVaultStorageCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.ItemVaultStorageCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("verifiedSpotlightCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.VerifiedSpotlightCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("bannerStoreCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.BannerStoreCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("enchantsMenuLayoutCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.EnchantsMenuLayoutCheck")
    enableAssertions = true
}

tasks.register<JavaExec>("musicPreferencesCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.core.MusicPreferencesCheck"); enableAssertions = true }

tasks.register<JavaExec>("musicNavigationCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.ui.MusicNavigationCheck"); enableAssertions = true }

tasks.register<JavaExec>("nbtCompletionCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.core.NbtCompletionCheck"); enableAssertions = true }

tasks.register<JavaExec>("clientItemStorageCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.ClientItemStorageCheck"); enableAssertions = true }

tasks.register<JavaExec>("encryptedChatCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.EncryptedChatCheck"); enableAssertions = true }

tasks.register<JavaExec>("itemFactsCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.ItemFactsCheck"); enableAssertions = true }

tasks.register<JavaExec>("accessCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.AccessCheck"); enableAssertions = true }

tasks.register<JavaExec>("customCommandsCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.CustomCommandsCheck"); enableAssertions = true }

tasks.register<JavaExec>("headDatabaseCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.HeadDatabaseCheck"); enableAssertions = true }

tasks.register<JavaExec>("remoteHeadsCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.NewRemoteHeadsCheck"); enableAssertions = true }

tasks.register<JavaExec>("customEnchantmentsCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.platform.CustomEnchantmentsCheck"); enableAssertions = true }

tasks.register<JavaExec>("enchantmentCompatibilityCheck") { group = "verification"; dependsOn(tasks.testClasses); classpath = sourceSets.test.get().runtimeClasspath; mainClass.set("zone.hory.spotlight.ui.EnchantmentCompatibilityCheck"); enableAssertions = true }


tasks.withType<Jar>().configureEach {
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
}
tasks.jar {
    from("LICENSE", "THIRD_PARTY_NOTICES", "docs/licenses/clientcommands-LICENSE.txt")
    manifest.attributes("MixinConfigs" to "spotlight.mixins.json,spotlight-optional.mixins.json")
}
val reobfJar = tasks.named<Jar>("reobfJar")
tasks.register("releaseCheck") {
    group = "verification"
    description = "Validate release contents, licenses, entrypoints and Mixin classes."
    dependsOn(reobfJar, tasks.testClasses)
    inputs.file(reobfJar.flatMap { it.archiveFile })
    doLast {
        val archive = reobfJar.get().archiveFile.get().asFile
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            fun requireEntry(name: String) { if (name !in names) throw GradleException("Release JAR missing $name") }
            fun bytes(name: String): ByteArray { requireEntry(name); return zip.getInputStream(zip.getEntry(name)).use { it.readBytes() } }
            fun requireClass(name: String) = requireEntry(name.replace('.', '/') + ".class")
            fun readJson(name: String) = groovy.json.JsonSlurper().parse(bytes(name).inputStream(), "UTF-8") as Map<*, *>
            listOf("META-INF/mods.toml", "LICENSE", "THIRD_PARTY_NOTICES").forEach(::requireEntry)
            listOf("LICENSE", "THIRD_PARTY_NOTICES").forEach { if (!bytes(it).contentEquals(file(it).readBytes())) throw GradleException("Release JAR changed $it") }
            sourceSets.main.get().output.resourcesDir?.takeIf { it.exists() }?.let { dir ->
                dir.walkTopDown().filter { it.isFile }.forEach { requireEntry(it.relativeTo(dir).invariantSeparatorsPath) }
            }
            val checkClass = Regex("""dev/.*Check(?:Kt)?(?:\$.*)?\.class""")
            val developmentFile = Regex(""".*(?:^|/)(?:\.DS_Store|\._[^/]*|\.gradle|\.kotlin|\.idea|\.vscode|build|bin|run|logs|crash-reports|\.env(?:\..*)?)(?:/.*)?""")
            val unwanted = names.filter { name ->
                name.startsWith("net/minecraft/") || checkClass.matches(name) || developmentFile.matches(name) ||
                    listOf(".hprof", ".sh", ".bat", ".launch", ".vmoptions").any(name::endsWith)
            }.toMutableList()
            sourceSets.test.get().output.classesDirs.forEach { dir ->
                if (dir.exists()) dir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach {
                    val name = it.relativeTo(dir).invariantSeparatorsPath
                    if (name in names) unwanted.add(name)
                }
            }
            names.filter { !it.endsWith('/') && !it.endsWith(".jar") }.forEach { name ->
                val content = bytes(name).toString(Charsets.ISO_8859_1)
                if (content.contains("-agentlib:jdwp") || content.contains("-Xrunjdwp")) unwanted.add(name)
            }
            if (unwanted.isNotEmpty()) throw GradleException("Release JAR contains development or Minecraft files: $unwanted")
            val metadata = com.electronwill.nightconfig.toml.TomlParser().parse(bytes("META-INF/mods.toml").inputStream().reader(Charsets.UTF_8))
            val mod = metadata.get<List<com.electronwill.nightconfig.core.Config>>("mods").find { it.get<String>("modId") == "spotlight" }
            if (mod == null || mod.get<String>("version") != project.version.toString() || metadata.get<String>("license") != "MIT" || mod.get<String>("authors") != "Horyzon") throw GradleException("Release metadata mismatch")
            if (mod.get<String>("displayURL") != "https://codeberg.org/horyzon/Spotlight/" || mod.get<String>("modUrl") != "https://codeberg.org/horyzon/Spotlight/") throw GradleException("Spotlight homepage or repository metadata mismatch")
            requireClass("zone.hory.spotlight.commands.AboutKt")
            requireClass("zone.hory.spotlight.ui.AboutScreen")
            requireEntry("assets/spotlight/textures/gui/pfp.png")
            requireEntry("assets/spotlight/textures/gui/pfp.webp")
            val image = javax.imageio.ImageIO.read(bytes("assets/spotlight/textures/gui/pfp.png").inputStream())
            if (image == null || image.width != 800 || image.height != 800) throw GradleException("Spotlight portrait must be 800x800 PNG")
            requireClass("zone.hory.spotlight.platform.SpotlightClient")
            if (!bytes("zone/hory/spotlight/platform/SpotlightClient.class").toString(Charsets.ISO_8859_1).contains("Lnet/minecraftforge/fml/common/Mod;")) throw GradleException("SpotlightClient missing Forge @Mod")
            if (metadata.get<String>("modLoader") != "kotlinforforge" || metadata.get<String>("loaderVersion") != "[4.12,5)") throw GradleException("Release Kotlin language loader mismatch")
            val dependencies = metadata.get<List<com.electronwill.nightconfig.core.Config>>("dependencies.spotlight")
            mapOf("forge" to "[47.1,48)", "minecraft" to "[1.20.1]", "kotlinforforge" to "[4.12,5)").forEach { (id, range) ->
                if (dependencies.none { it.get<String>("modId") == id && it.get<String>("versionRange") == range && it.get<Boolean>("mandatory") == true }) throw GradleException("Release dependency mismatch: $id")
            }
            val config = readJson("spotlight.mixins.json")
            listOf("mixins", "client", "server").forEach { side ->
                (config[side] as? List<*>)?.forEach { requireClass(listOfNotNull(config["package"] as? String, it.toString()).joinToString(".")) }
            }
            (config["plugin"] as? String)?.let(::requireClass)
            val refmap = readJson("spotlight.refmap.json")
            if ((refmap["mappings"] as? Map<*, *>)?.isNotEmpty() != true || !Regex("(?:m|f)_\\d+_").containsMatchIn(groovy.json.JsonOutput.toJson(refmap))) throw GradleException("Missing production SRG Mixin mappings")
            if (config["refmap"] != "spotlight.refmap.json") throw GradleException("Mixin config missing production refmap")
            names.filter { it.endsWith(".class") }.forEach { name ->
                val data = bytes(name)
                if (ByteBuffer.wrap(data).getShort(6).toInt() != 61) throw GradleException("Not Java 17: $name")
                if (data.toString(Charsets.ISO_8859_1).contains("net/fabricmc/")) throw GradleException("Fabric reference: $name")
            }
            if ("fabric.mod.json" in names) throw GradleException("Fabric metadata in Forge release")
            logger.lifecycle("Release JAR validated: ${archive.name} (${names.size} entries)")
        }
    }
}

tasks.register<Copy>("prepareKotlinLoader") {
    from({ configurations.runtimeClasspath.get().files.filter { it.name == "kotlinforforge-$kffVersion-all.jar" } })
    into(file("run/$loader-$minecraftVersion/mods"))
}
tasks.named("prepareClientRun") { dependsOn("prepareKotlinLoader") }
val launcherJar = tasks.register<Jar>("launcherJar") {
    from(launcher.output)
    archiveClassifier.set("test-launcher")
    destinationDirectory.set(layout.buildDirectory.dir("test-launcher"))
}
// Section 8 compatibility checks
listOf("animationTimingCheck" to "zone.hory.spotlight.ui.AnimationTimingCheck", "renderingCompatibilityCheck" to "zone.hory.spotlight.ui.RenderingCompatibilityCheck", "screenSmokeCheck" to "zone.hory.spotlight.ui.ScreenSmokeCheck").forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
    }
    tasks.check { dependsOn(taskName) }
}

mapOf(
    "paletteCalculationsCheck" to "zone.hory.spotlight.core.PaletteCalculationsCheckKt",
    "inventoryIndexCheck" to "zone.hory.spotlight.core.InventoryIndexCheck",
    "inventoryIndexFilesCheck" to "zone.hory.spotlight.platform.InventoryIndexFilesCheck",
    "inventorySearchIndexCheck" to "zone.hory.spotlight.platform.InventorySearchIndexCheck",
    "inventorySearchScreenCheck" to "zone.hory.spotlight.ui.InventorySearchScreenCheck",
    "clientChestLibraryCheck" to "zone.hory.spotlight.platform.ClientChestLibraryCheck",
    "miningEstimateCheck" to "zone.hory.spotlight.core.MiningEstimateCheck",
    "regionMaterialsCheck" to "zone.hory.spotlight.core.RegionMaterialsCheck",
    "blockPaletteMathCheck" to "zone.hory.spotlight.core.BlockPaletteMathCheck",
    "blockPaletteCheck" to "zone.hory.spotlight.platform.BlockPaletteCheck",
    "blockDropsCheck" to "zone.hory.spotlight.platform.BlockDropsCheck",
    "localNotesCheck" to "zone.hory.spotlight.core.LocalNotesCheck",
    "noteMarkdownCheck" to "zone.hory.spotlight.core.NoteMarkdownCheck",
    "utilityCalculatorsCheck" to "zone.hory.spotlight.core.UtilityCalculatorsCheckKt",
    "developerToolsCheck" to "zone.hory.spotlight.platform.DeveloperToolsCheck",
    "diagnosticToolsCheck" to "zone.hory.spotlight.platform.DiagnosticToolsCheck",
    "quickToolsCommandCheck" to "zone.hory.spotlight.commands.QuickToolsCommandCheck",
    "clockInputCheck" to "zone.hory.spotlight.platform.ClockInputCheck",
    "contextToolsHeadlessCheck" to "zone.hory.spotlight.ui.ContextToolsHeadlessCheck",
    "confirmSpotlightCheck" to "zone.hory.spotlight.ui.ConfirmSpotlightCheck",
    "itemQuickEditCheck" to "zone.hory.spotlight.ui.ItemQuickEditCheck",
    "itemComponentFormsCheck" to "zone.hory.spotlight.ui.ItemComponentFormsCheck",
    "itemComponentEditorCheck" to "zone.hory.spotlight.ui.ItemComponentEditorCheck",
    "itemContainerDraftCheck" to "zone.hory.spotlight.platform.ItemContainerDraftCheck",
    "itemContainerEditorCheck" to "zone.hory.spotlight.ui.ItemContainerEditorCheck",
    "itemComponentDraftCheck" to "zone.hory.spotlight.platform.ItemComponentDraftCheck",
    "itemComponentRegistryCheck" to "zone.hory.spotlight.platform.ItemComponentRegistryCheck",
    "clockOverlayCheck" to "zone.hory.spotlight.ui.ClockOverlayCheck",
).forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
        if (taskName == "paletteCalculationsCheck") args("--native")
    }
    tasks.check { dependsOn(taskName) }
}

// Compile with JDK 25; exercise the supported Minecraft runtime.
tasks.withType<JavaExec>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(17)) })
}

// Legacy item editor checks; native JSON/SNBT on the 1.20.1 runtime.
mapOf(
    "nbtEditorTreeCheck" to "zone.hory.spotlight.core.NbtEditorTreeCheck",
    "itemNbtNativeCheck" to "zone.hory.spotlight.platform.ItemNbtNativeCheck",
).forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
    }
    tasks.check { dependsOn(taskName) }
}

tasks.withType<JavaExec>().configureEach {
    if (name.endsWith("Check") && name !in setOf("timingToolsCheck", "clockPreferencesCheck", "alarmScheduleCheck", "contextToolsMathCheck")) {
        val checkMain = mainClass.get()
        dependsOn("prepareClientRun", launcherJar)
        mainClass.set("cpw.mods.bootstraplauncher.BootstrapLauncher")
        doFirst {
            val moddev = layout.buildDirectory.dir("moddev").get().asFile
            val legacy = moddev.resolve("clientLegacyClasspath.txt").readLines().filterNot { it.contains("/thedarkcolour/") }
            val checkLegacy = moddev.resolve("checkLegacyClasspath.txt")
            checkLegacy.writeText((legacy + launcherJar.get().archiveFile.get().asFile.absolutePath).joinToString(System.lineSeparator()))
            val vm = moddev.resolve("clientRunVmArgs.txt").readLines().filter { it.isNotEmpty() && !it.startsWith('#') && it != "-XstartOnFirstThread" && !it.startsWith("-DlegacyClassPath.file=") }
            jvmArgs(vm)
            systemProperty("legacyClassPath.file", checkLegacy.absolutePath)
            systemProperty("spotlight.check.main", checkMain)
            systemProperty("production", "true")
            systemProperty("fml.earlyprogresswindow", "false")
            val program = moddev.resolve("clientRunProgramArgs.txt").readLines().filter { it.isNotEmpty() && !it.startsWith('#') }.toMutableList()
            program.removeAt(0)
            program[program.indexOf("--launchTarget") + 1] = "spotlightclientchecks"
            val checkGame = layout.buildDirectory.dir("check-run").get().asFile
            checkGame.mkdirs()
            project.copy {
                from(configurations.runtimeClasspath.get().files.filter { it.name == "kotlinforforge-$kffVersion-all.jar" })
                into(checkGame.resolve("mods"))
            }
            workingDir = checkGame
            program[program.indexOf("--gameDir") + 1] = checkGame.absolutePath
            if (name == "remoteHeadsCheck" && project.hasProperty("liveHeads")) systemProperty("spotlight.check.liveHeads", "true")
            args(program)
            val outputs = sourceSets.main.get().output.classesDirs.files + listOfNotNull(sourceSets.main.get().output.resourcesDir, sourceSets.test.get().output.resourcesDir) + sourceSets.test.get().output.classesDirs.files
            environment("MOD_CLASSES", outputs.joinToString(File.pathSeparator) { "spotlight%%${it.absolutePath}" })
        }
    }
}

tasks.named("check") { dependsOn("adaptiveSearchCheck", "plaintextReconnectGuardCheck", "releaseCheck", "coreCheck", "platformCheck", "paletteCheck", "requestedCoreCheck", "commandSuggestionCheck", "paletteShortcutCheck", "macroCheck", "macroRuntimeCheck", "themeCheck", "menuLayoutCheck", "macroCompletionCheck", "addLocationCheck", "nearestBlockSearchCheck", "blockHitActionsCheck", "paletteClickCheck", "extendedOptionsCheck", "runnerGamesCheck", "puzzleGamesCheck", "serverPluginsCheck", "styledTextCheck", "creativeBannerCheck", "textEditorCheck", "colorPickerCheck", "regionSelectionCheck", "ingredientAllocationCheck", "recipeIndexCheck", "soundControlsCheck", "musicTracksCheck", "nowPlayingWidgetCheck", "themeLibraryCheck", "bannerPatternGridCheck", "itemVaultStorageCheck", "verifiedSpotlightCheck", "bannerStoreCheck", "enchantsMenuLayoutCheck", "musicPreferencesCheck", "musicNavigationCheck", "nbtCompletionCheck", "clientItemStorageCheck", "encryptedChatCheck", "itemFactsCheck", "accessCheck", "customCommandsCheck", "headDatabaseCheck", "remoteHeadsCheck", "customEnchantmentsCheck", "enchantmentCompatibilityCheck") }

// Identical loader-independent code is compiled from one source tree.
kotlin.sourceSets.named("main") { kotlin.srcDir("../../core/src/main/kotlin") }

tasks.register<JavaExec>("timingToolsCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.TimingToolsCheckKt")
    enableAssertions = true
}
tasks.check { dependsOn("timingToolsCheck") }

listOf(
    "contextToolsMathCheck" to "zone.hory.spotlight.platform.ContextToolsMathCheck",
).forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.classes)
        classpath = sourceSets.main.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
    }
    tasks.check { dependsOn(taskName) }
}

tasks.register<JavaExec>("clockPreferencesCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.ClockPreferencesCheck")
    enableAssertions = true
}
tasks.check { dependsOn("clockPreferencesCheck") }

apply(from = "../../gradle/publishing.gradle")

tasks.register<JavaExec>("alarmScheduleCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.AlarmScheduleCheck")
    enableAssertions = true
}
tasks.check { dependsOn("alarmScheduleCheck") }
