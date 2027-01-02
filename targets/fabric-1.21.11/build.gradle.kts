import groovy.json.JsonSlurper
import net.fabricmc.loom.task.RemapJarTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

plugins {
    id("net.fabricmc.fabric-loom-remap")
    id("org.jetbrains.kotlin.jvm")
}

base {
    archivesName.set("spotlight-mc${project.property("minecraft_version")}")
}

repositories {
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${project.property("minecraft_version")}")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:${project.property("loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:${project.property("fabric_api_version")}")
    modImplementation("net.fabricmc:fabric-language-kotlin:${project.property("fabric_kotlin_version")}")
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=21")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(project.property("java_version").toString().toInt())
}

tasks.processResources {
    inputs.property("version", project.property("version"))
    filesMatching("fabric.mod.json") {
        expand("version" to project.property("version").toString())
    }
}

loom {
    runs {
        named("client") {
            runDir = "run/${project.property("minecraft_version")}"
            if (project.hasProperty("clientDebug")) {
                vmArg("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005")
            }
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                vmArg("-Dspotlight.visualPing=$ping")
            }
        }
        create("client2") {
            client()
            runDir = "run/client2"
            if (project.hasProperty("clientDebug")) {
                vmArg("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5006")
            }
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                vmArg("-Dspotlight.visualPing=$ping")
            }
        }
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

tasks.register<JavaExec>("coreCheck") {
    group = "verification"
    description = "Run Kotlin core assertions without a test framework."
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.CoreCheckKt")
    enableAssertions = true
}

val itemNbtSchemaCheck = tasks.register<JavaExec>("itemNbtSchemaCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.ItemNbtSchemaCheck")
    enableAssertions = true
}
tasks.named("check") { dependsOn(itemNbtSchemaCheck) }

val completionPopupCheck = tasks.register<JavaExec>("completionPopupCheck") {
    group = "verification"
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.ui.CompletionPopupFilter")
    enableAssertions = true
}
tasks.named("check") { dependsOn(completionPopupCheck) }

val nbtEditorTreeCheck = tasks.register<JavaExec>("nbtEditorTreeCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.NbtEditorTreeCheck")
    enableAssertions = true
}
tasks.named("check") { dependsOn(nbtEditorTreeCheck) }

val itemNbtEditorCheck = tasks.register<JavaExec>("itemNbtEditorCheck") {
    group = "verification"
    description = "Check item SNBT size and nesting guards."
    dependsOn(tasks.classes)
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.platform.ItemNbtInputGuard")
    enableAssertions = true
}
tasks.named("check") { dependsOn(itemNbtEditorCheck) }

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

tasks.withType<Jar>().configureEach {
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
}

tasks.jar {
    from("LICENSE", "THIRD_PARTY_NOTICES", "docs/licenses/clientcommands-LICENSE.txt")
}

tasks.register("releaseCheck") {
    group = "verification"
    description = "Validate release contents, licenses, entrypoints and Mixin classes."
    val remapJar = tasks.named<RemapJarTask>("remapJar")
    dependsOn(remapJar, tasks.testClasses)
    inputs.file(remapJar.flatMap { it.archiveFile })
    doLast {
        val archive = remapJar.get().archiveFile.get().asFile
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            fun requireEntry(name: String) {
                if (name !in names) throw GradleException("Release JAR missing $name")
            }
            listOf("fabric.mod.json", "LICENSE", "THIRD_PARTY_NOTICES").forEach(::requireEntry)
            listOf("LICENSE", "THIRD_PARTY_NOTICES").forEach { name ->
                zip.getInputStream(zip.getEntry(name)).use {
                    if (!it.readBytes().contentEquals(project.file(name).readBytes())) {
                        throw GradleException("Release JAR changed $name")
                    }
                }
            }
            val resources = sourceSets.main.get().output.resourcesDir
            if (resources != null && resources.exists()) {
                resources.walkTopDown().filter { it.isFile }.forEach { file ->
                    requireEntry(file.relativeTo(resources).invariantSeparatorsPath)
                }
            }
            val checkClass = Regex("""dev/.*Check(?:Kt)?(?:\${'$'}.*)?\.class""")
            val developmentFile = Regex(""".*(?:^|/)(?:\.DS_Store|\._[^/]*|\.gradle|\.kotlin|\.idea|\.vscode|build|bin|run|logs|crash-reports|\.env(?:\..*)?)(?:/.*)?""")
            val unwanted = names.filter { name ->
                name.startsWith("net/minecraft/") || checkClass.matches(name) ||
                    developmentFile.matches(name) || name.endsWith(".hprof") ||
                    name.endsWith(".sh") || name.endsWith(".bat") ||
                    name.endsWith(".launch") || name.endsWith(".vmoptions")
            }.toMutableList()
            sourceSets.test.get().output.classesDirs.forEach { dir ->
                if (dir.exists()) dir.walkTopDown().filter { it.isFile }.forEach { file ->
                    val name = file.relativeTo(dir).invariantSeparatorsPath
                    if (name.endsWith(".class") && name in names) unwanted.add(name)
                }
            }
            names.filter { !it.endsWith("/") && !it.endsWith(".jar") }.forEach { name ->
                zip.getInputStream(zip.getEntry(name)).use {
                    val content = String(it.readBytes(), StandardCharsets.ISO_8859_1)
                    if (content.contains("-agentlib:jdwp") || content.contains("-Xrunjdwp")) unwanted.add(name)
                }
            }
            if (unwanted.isNotEmpty()) {
                throw GradleException("Release JAR contains development or Minecraft files: $unwanted")
            }
            fun readJson(name: String): Map<*, *> {
                requireEntry(name)
                return zip.getInputStream(zip.getEntry(name)).use {
                    JsonSlurper().parse(it, "UTF-8") as Map<*, *>
                }
            }
            fun requireClass(name: String) = requireEntry(name.replace('.', '/') + ".class")
            val metadata = readJson("fabric.mod.json")
            if (metadata["version"] != project.property("version").toString() ||
                metadata["license"] != "MIT" || metadata["authors"] != listOf("Horyzon")) {
                throw GradleException("Release metadata version, license or authors mismatch")
            }
            listOf("png", "webp").forEach { extension ->
                val name = "assets/spotlight/textures/gui/pfp.$extension"
                requireEntry(name)
                zip.getInputStream(zip.getEntry(name)).use {
                    if (!it.readBytes().contentEquals(project.file("src/main/resources/$name").readBytes())) {
                        throw GradleException("Release profile image mismatch: $name")
                    }
                }
            }
            val profile = javax.imageio.ImageIO.read(project.file("src/main/resources/assets/spotlight/textures/gui/pfp.png"))
            if (profile == null || profile.width != 800 || profile.height != 800) {
                throw GradleException("Profile PNG must be 800x800")
            }
            check(metadata["icon"] == "assets/spotlight/textures/gui/Spotlight.png") { "Spotlight mod icon mismatch" }
            requireEntry(metadata["icon"] as String)
            val contact = metadata["contact"] as? Map<*, *>
            if (contact?.get("homepage") != "https://codeberg.org/horyzon/Spotlight/" ||
                contact["sources"] != "https://codeberg.org/horyzon/Spotlight/") {
                throw GradleException("Spotlight homepage or repository metadata mismatch")
            }
            (metadata["entrypoints"] as Map<*, *>).values.flatMap { it as List<*> }.forEach { entry ->
                requireClass(((if (entry is Map<*, *>) entry["value"] else entry) as String).split("::", limit = 2)[0])
            }
            (metadata["mixins"] as List<*>).forEach { entry ->
                val config = readJson((if (entry is Map<*, *>) entry["config"] else entry) as String)
                listOf("mixins", "client", "server").forEach { side ->
                    (config[side] as? List<*> ?: emptyList<Any>()).forEach { name ->
                        val pkg = config["package"] as? String
                        requireClass(if (!pkg.isNullOrEmpty()) "$pkg.$name" else name as String)
                    }
                }
                (config["plugin"] as? String)?.takeIf { it.isNotEmpty() }?.let(::requireClass)
                (config["refmap"] as? String)?.takeIf { it.isNotEmpty() }?.let(::requireEntry)
            }
            (metadata["accessWidener"] as? String)?.takeIf { it.isNotEmpty() }?.let(::requireEntry)
            (metadata["jars"] as? List<*> ?: emptyList<Any>()).forEach {
                requireEntry((it as Map<*, *>)["file"] as String)
            }
            logger.lifecycle("Release JAR validated: ${archive.name} (${names.size} entries)")
        }
    }
}

tasks.check {
    dependsOn("releaseCheck")
}

mapOf(
    "regionMaterialsCheck" to "zone.hory.spotlight.core.RegionMaterialsCheck",
    "miningEstimateCheck" to "zone.hory.spotlight.core.MiningEstimateCheck",
    "blockDropsCheck" to "zone.hory.spotlight.platform.BlockDropsCheck",
    "blockPaletteMathCheck" to "zone.hory.spotlight.core.BlockPaletteMathCheck",
    "blockPaletteCheck" to "zone.hory.spotlight.platform.BlockPaletteCheck",
    "paletteCalculationsCheck" to "zone.hory.spotlight.core.PaletteCalculationsCheckKt",
    "noteMarkdownCheck" to "zone.hory.spotlight.core.NoteMarkdownCheck",
    "developerToolsCheck" to "zone.hory.spotlight.platform.DeveloperToolsCheck",
    "diagnosticToolsCheck" to "zone.hory.spotlight.platform.DiagnosticToolsCheck",
    "utilityCalculatorsCheck" to "zone.hory.spotlight.core.UtilityCalculatorsCheckKt",
    "localNotesCheck" to "zone.hory.spotlight.core.LocalNotesCheck",
    "inventoryIndexCheck" to "zone.hory.spotlight.core.InventoryIndexCheck",
    "inventorySearchIndexCheck" to "zone.hory.spotlight.platform.InventorySearchIndexCheck",
    "inventorySearchScreenCheck" to "zone.hory.spotlight.ui.InventorySearchScreenCheck",
    "adaptiveSearchCheck" to "zone.hory.spotlight.core.AdaptiveSearchCheck",
    "chatFontsCheck" to "zone.hory.spotlight.ui.ChatFontsCheckKt",
    "clipboardHistoryCheck" to "zone.hory.spotlight.platform.ClipboardHistoryCheck",
    "notificationHistoryCheck" to "zone.hory.spotlight.ui.NotificationHistoryCheck",
    "musicPreferencesCheck" to "zone.hory.spotlight.core.MusicPreferencesCheck",
    "musicNavigationCheck" to "zone.hory.spotlight.ui.MusicNavigationCheck",
    "nbtCompletionCheck" to "zone.hory.spotlight.core.NbtCompletionCheck",
    "clientItemStorageCheck" to "zone.hory.spotlight.platform.ClientItemStorageCheck",
    "itemVaultStorageCheck" to "zone.hory.spotlight.platform.ItemVaultStorageCheck",
    "encryptedChatCheck" to "zone.hory.spotlight.platform.EncryptedChatCheck",
    "verifiedSpotlightCheck" to "zone.hory.spotlight.platform.VerifiedSpotlightCheck",
    "plaintextReconnectGuardCheck" to "zone.hory.spotlight.platform.PlaintextReconnectGuardCheckKt",
    "bannerStoreCheck" to "zone.hory.spotlight.platform.BannerStoreCheck",
    "enchantsMenuLayoutCheck" to "zone.hory.spotlight.ui.EnchantsMenuLayoutCheck",
    "itemFactsCheck" to "zone.hory.spotlight.platform.ItemFactsCheck",
    "accessCheck" to "zone.hory.spotlight.platform.AccessCheck",
    "customCommandsCheck" to "zone.hory.spotlight.platform.CustomCommandsCheck",
    "headDatabaseCheck" to "zone.hory.spotlight.platform.HeadDatabaseCheck",
    "remoteHeadsCheck" to "zone.hory.spotlight.platform.NewRemoteHeadsCheck",
    "customEnchantmentsCheck" to "zone.hory.spotlight.platform.CustomEnchantmentsCheck",
    "enchantmentCompatibilityCheck" to "zone.hory.spotlight.ui.EnchantmentCompatibilityCheck",
).forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
        if (taskName == "remoteHeadsCheck" && project.hasProperty("liveHeads")) args("--live")
    }
    tasks.check { dependsOn(taskName) }
}

tasks.test {
    failOnNoDiscoveredTests = false
}

tasks.check {
    dependsOn(
        "coreCheck", "platformCheck", "paletteCheck", "requestedCoreCheck", "commandSuggestionCheck",
        "paletteShortcutCheck", "macroCheck", "macroRuntimeCheck", "themeCheck", "menuLayoutCheck",
        "macroCompletionCheck", "addLocationCheck", "nearestBlockSearchCheck", "blockHitActionsCheck",
        "paletteClickCheck", "extendedOptionsCheck", "runnerGamesCheck", "puzzleGamesCheck",
        "styledTextCheck", "creativeBannerCheck", "textEditorCheck", "colorPickerCheck",
        "regionSelectionCheck", "ingredientAllocationCheck", "recipeIndexCheck", "soundControlsCheck",
        "musicTracksCheck", "nowPlayingWidgetCheck", "themeLibraryCheck", "bannerPatternGridCheck",
        "serverPluginsCheck", "customCommandsCheck",
    )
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

// Run API-independent regression checks without compiling 26.x-only client fixtures.
val backportCheck = sourceSets.create("backportCheck") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}
kotlin.sourceSets.named("backportCheck") {
    kotlin.srcDir("src/test/kotlin")
    kotlin.include("zone/hory/spotlight/core/InventoryIndexCheck.kt", "zone/hory/spotlight/core/MiningEstimateCheck.kt",
        "zone/hory/spotlight/core/RegionMaterialsCheck.kt", "zone/hory/spotlight/core/BlockPaletteMathCheck.kt",
        "zone/hory/spotlight/core/LocalNotesCheck.kt", "zone/hory/spotlight/core/UtilityCalculatorsCheck.kt")
}
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileBackportCheckKotlin") {
    compilerOptions.freeCompilerArgs.add("-Xfriend-paths=" + layout.buildDirectory.dir("classes/kotlin/main").get().asFile.absolutePath)
}
listOf("InventoryIndexCheck", "MiningEstimateCheck", "RegionMaterialsCheck", "BlockPaletteMathCheck", "LocalNotesCheck", "UtilityCalculatorsCheckKt").forEach { name ->
    tasks.register<JavaExec>("backport$name") {
        group = "verification"
        dependsOn(tasks.named("backportCheckClasses"))
        classpath = backportCheck.runtimeClasspath
        mainClass.set("zone.hory.spotlight.core.$name")
        enableAssertions = true
    }
}

// Identical loader-independent code is compiled from one source tree.
kotlin.sourceSets.named("main") { kotlin.srcDir("../../core/src/main/kotlin") }

apply(from = "../../gradle/publishing.gradle")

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

tasks.register<JavaExec>("quickToolsCommandCheck") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.commands.QuickToolsCommandCheck")
    enableAssertions = true
}
tasks.check { dependsOn("quickToolsCommandCheck") }

// Compile on JDK 25; native headless checks use Minecraft's supported runtime.
mapOf(
    "clockInputCheck" to "zone.hory.spotlight.platform.ClockInputCheck",
    "contextToolsHeadlessCheck" to "zone.hory.spotlight.ui.ContextToolsHeadlessCheck",
    "confirmSpotlightCheck" to "zone.hory.spotlight.ui.ConfirmSpotlightCheck",
    "itemQuickEditCheck" to "zone.hory.spotlight.ui.ItemQuickEditCheck",
    "itemComponentDraftCheck" to "zone.hory.spotlight.platform.ItemComponentDraftCheck",
    "itemComponentRegistryCheck" to "zone.hory.spotlight.platform.ItemComponentRegistryCheck",
    "itemComponentFormsCheck" to "zone.hory.spotlight.ui.ItemComponentFormsCheck",
    "itemComponentEditorCheck" to "zone.hory.spotlight.ui.ItemComponentEditorCheck",
    "itemContainerDraftCheck" to "zone.hory.spotlight.platform.ItemContainerDraftCheck",
    "itemContainerEditorCheck" to "zone.hory.spotlight.ui.ItemContainerEditorCheck",
    "clockOverlayCheck" to "zone.hory.spotlight.ui.ClockOverlayCheck",
).forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
        javaLauncher.set(javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(project.property("java_version").toString().toInt()))
        })
    }
    tasks.check { dependsOn(taskName) }
}

tasks.register<JavaExec>("alarmScheduleCheck") {
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("zone.hory.spotlight.core.AlarmScheduleCheck")
    enableAssertions = true
}
tasks.check { dependsOn("alarmScheduleCheck") }
