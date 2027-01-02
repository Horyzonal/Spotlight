import java.util.zip.ZipFile
import java.io.DataInputStream

buildscript {
    repositories { mavenCentral() }
    dependencies { classpath("org.tomlj:tomlj:1.1.1") }
}

plugins {
    id("net.neoforged.moddev")
    id("org.jetbrains.kotlin.jvm")
}

repositories {
    mavenCentral()
    maven {
        name = "KotlinForForge"
        url = uri("https://thedarkcolour.github.io/KotlinForForge/")
        content { includeGroup("thedarkcolour") }
    }
}

dependencies {
    implementation("thedarkcolour:kotlinforforge-neoforge:${project.property("kotlinforforge_version")}")
}

base { archivesName.set("spotlight-neoforge-mc${project.property("minecraft_version")}") }
java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }
kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=21")
}
tasks.withType<JavaCompile>().configureEach {
    options.release.set(project.property("java_version").toString().toInt())
}
tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("META-INF/neoforge.mods.toml") { expand("version" to project.version) }
}

neoForge {
    version = project.property("neoforge_version").toString()
    addModdingDependenciesTo(sourceSets.test.get())
    mods {
        create("spotlight") { sourceSet(sourceSets.main.get()) }
    }
    unitTest {
        enable()
        testedMod = mods.getByName("spotlight")
    }
    runs {
        create("client") {
            client()
            gameDirectory = project.file("run/neoforge-${project.property("minecraft_version")}")
            if (project.hasProperty("clientDebug")) jvmArgument("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5005")
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                jvmArgument("-Dspotlight.visualPing=$ping")
            }
        }
        create("client2") {
            client()
            gameDirectory = project.file("run/client2")
            if (project.hasProperty("clientDebug")) jvmArgument("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:5006")
            if (project.hasProperty("visualPing")) {
                val ping = project.property("visualPing").toString().toInt()
                if (ping < 0) throw GradleException("visualPing must be non-negative")
                jvmArgument("-Dspotlight.visualPing=$ping")
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name.endsWith("Check") && name !in setOf("timingToolsCheck", "clockPreferencesCheck", "alarmScheduleCheck", "contextToolsMathCheck")) {
        dependsOn(tasks.named("prepareNeoForgeTestFiles"))
        doFirst {
            val entrypoint = mainClass.get()
            val testTask = tasks.named<Test>("test").get()
            workingDir = testTask.workingDir
            systemProperties(testTask.systemProperties)
            systemProperty("production", "true")
            jvmArgs(testTask.jvmArgs)
            testTask.jvmArgumentProviders.forEach { jvmArgs(it.asArguments()) }
            mainClass.set("zone.hory.spotlight.validation.NeoForgeCheckLauncher")
            setArgs(listOf(entrypoint) + args)
            if (name == "remoteHeadsCheck" && project.hasProperty("liveHeads")) args("--live")
        }
    }
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

val checks = mapOf(
    "adaptiveSearchCheck" to "zone.hory.spotlight.core.AdaptiveSearchCheck",
    "coreCheck" to "zone.hory.spotlight.core.CoreCheckKt",
    "platformCheck" to "zone.hory.spotlight.platform.PlatformCheck",
    "paletteCheck" to "zone.hory.spotlight.ui.PaletteFlowKt",
    "requestedCoreCheck" to "zone.hory.spotlight.core.RequestedCoreCheck",
    "commandSuggestionCheck" to "zone.hory.spotlight.platform.CommandSuggestionTreeCheck",
    "paletteShortcutCheck" to "zone.hory.spotlight.ui.PaletteShortcutsCheck",
    "macroCheck" to "zone.hory.spotlight.core.MacroCheck",
    "macroRuntimeCheck" to "zone.hory.spotlight.platform.MacroRuntimeCheck",
    "themeCheck" to "zone.hory.spotlight.core.ThemeCheck",
    "menuLayoutCheck" to "zone.hory.spotlight.ui.MenuLayoutCheck",
    "macroCompletionCheck" to "zone.hory.spotlight.core.MacroCompletionCheck",
    "addLocationCheck" to "zone.hory.spotlight.ui.AddLocationCheck",
    "nearestBlockSearchCheck" to "zone.hory.spotlight.platform.NearestBlockSearchCheck",
    "blockHitActionsCheck" to "zone.hory.spotlight.platform.BlockHitActionsCheck",
    "paletteClickCheck" to "zone.hory.spotlight.ui.PaletteClickCheck",
    "extendedOptionsCheck" to "zone.hory.spotlight.platform.ExtendedOptionsCheck",
    "runnerGamesCheck" to "zone.hory.spotlight.core.games.RunnerGamesCheck",
    "puzzleGamesCheck" to "zone.hory.spotlight.core.games.PuzzleGamesCheck",
    "serverPluginsCheck" to "zone.hory.spotlight.platform.ServerPluginsCheck",
    "styledTextCheck" to "zone.hory.spotlight.core.StyledTextCheck",
    "creativeBannerCheck" to "zone.hory.spotlight.platform.CreativeBannerCheck",
    "textEditorCheck" to "zone.hory.spotlight.ui.TextEditorScreenCheck",
    "colorPickerCheck" to "zone.hory.spotlight.core.ColorPickerCheck",
    "regionSelectionCheck" to "zone.hory.spotlight.platform.RegionSelectionCheck",
    "ingredientAllocationCheck" to "zone.hory.spotlight.core.IngredientAllocationCheck",
    "recipeIndexCheck" to "zone.hory.spotlight.platform.RecipeIndexCheck",
    "soundControlsCheck" to "zone.hory.spotlight.platform.SoundControlsCheck",
    "musicTracksCheck" to "zone.hory.spotlight.platform.MusicTracksCheck",
    "nowPlayingWidgetCheck" to "zone.hory.spotlight.ui.NowPlayingWidgetCheck",
    "themeLibraryCheck" to "zone.hory.spotlight.core.ThemeLibraryCheck",
    "bannerPatternGridCheck" to "zone.hory.spotlight.ui.BannerPatternGridCheck",
    "itemVaultStorageCheck" to "zone.hory.spotlight.platform.ItemVaultStorageCheck",
    "plaintextReconnectGuardCheck" to "zone.hory.spotlight.platform.PlaintextReconnectGuardCheckKt",
    "verifiedSpotlightCheck" to "zone.hory.spotlight.platform.VerifiedSpotlightCheck",
    "bannerStoreCheck" to "zone.hory.spotlight.platform.BannerStoreCheck",
    "enchantsMenuLayoutCheck" to "zone.hory.spotlight.ui.EnchantsMenuLayoutCheck",
    "neoForgeHooksCheck" to "zone.hory.spotlight.platform.NeoForgeHooksCheck",
    "quickToolsCommandCheck" to "zone.hory.spotlight.commands.QuickToolsCommandCheck",
    "clockInputCheck" to "zone.hory.spotlight.platform.ClockInputCheck",
    "contextToolsHeadlessCheck" to "zone.hory.spotlight.ui.ContextToolsHeadlessCheck",
    "confirmSpotlightCheck" to "zone.hory.spotlight.ui.ConfirmSpotlightCheck",
    "itemComponentDraftCheck" to "zone.hory.spotlight.platform.ItemComponentDraftCheck",
    "itemComponentRegistryCheck" to "zone.hory.spotlight.platform.ItemComponentRegistryCheck",
    "itemQuickEditCheck" to "zone.hory.spotlight.ui.ItemQuickEditCheck",
    "itemComponentFormsCheck" to "zone.hory.spotlight.ui.ItemComponentFormsCheck",
    "itemComponentEditorCheck" to "zone.hory.spotlight.ui.ItemComponentEditorCheck",
    "itemContainerDraftCheck" to "zone.hory.spotlight.platform.ItemContainerDraftCheck",
    "itemContainerEditorCheck" to "zone.hory.spotlight.ui.ItemContainerEditorCheck",
    "clockOverlayCheck" to "zone.hory.spotlight.ui.ClockOverlayCheck",
    "musicPreferencesCheck" to "zone.hory.spotlight.core.MusicPreferencesCheck",
    "musicNavigationCheck" to "zone.hory.spotlight.ui.MusicNavigationCheck",
    "nbtCompletionCheck" to "zone.hory.spotlight.core.NbtCompletionCheck",
    "clientItemStorageCheck" to "zone.hory.spotlight.platform.ClientItemStorageCheck",
    "encryptedChatCheck" to "zone.hory.spotlight.platform.EncryptedChatCheck",
    "itemFactsCheck" to "zone.hory.spotlight.platform.ItemFactsCheck",
    "accessCheck" to "zone.hory.spotlight.platform.AccessCheck",
    "customCommandsCheck" to "zone.hory.spotlight.platform.CustomCommandsCheck",
    "headDatabaseCheck" to "zone.hory.spotlight.platform.HeadDatabaseCheck",
    "remoteHeadsCheck" to "zone.hory.spotlight.platform.NewRemoteHeadsCheck",
    "customEnchantmentsCheck" to "zone.hory.spotlight.platform.CustomEnchantmentsCheck",
    "enchantmentCompatibilityCheck" to "zone.hory.spotlight.ui.EnchantmentCompatibilityCheck",
 )
checks.forEach { (taskName, entrypoint) ->
    tasks.register<JavaExec>(taskName) {
        group = "verification"
        dependsOn(tasks.testClasses)
        classpath = sourceSets.test.get().runtimeClasspath
        mainClass.set(entrypoint)
        enableAssertions = true
    }
    tasks.named("check") { dependsOn(taskName) }
}
tasks.named<Test>("test") { failOnNoDiscoveredTests = false }
tasks.withType<Jar>().configureEach {
    isReproducibleFileOrder = true
    isPreserveFileTimestamps = false
}
tasks.jar { from("LICENSE", "THIRD_PARTY_NOTICES", "docs/licenses/clientcommands-LICENSE.txt") }

tasks.register("releaseCheck") {
    group = "verification"
    description = "Validate release contents, licenses, entrypoints and Mixin classes."
    dependsOn(tasks.jar, tasks.testClasses)
    inputs.file(tasks.jar.flatMap { it.archiveFile })
    doLast {
        val archive = tasks.jar.get().archiveFile.get().asFile
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            fun requireEntry(name: String) { if (name !in names) throw GradleException("Release JAR missing $name") }
            fun bytes(name: String): ByteArray = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
            fun requireClass(name: String) = requireEntry(name.replace('.', '/') + ".class")
            listOf("META-INF/neoforge.mods.toml", "LICENSE", "THIRD_PARTY_NOTICES").forEach(::requireEntry)
            listOf("LICENSE", "THIRD_PARTY_NOTICES").forEach { if (!bytes(it).contentEquals(project.file(it).readBytes())) throw GradleException("Release JAR changed $it") }
            sourceSets.main.get().output.resourcesDir?.takeIf { it.exists() }?.let { dir ->
                dir.walkTopDown().filter { it.isFile }.forEach { requireEntry(it.relativeTo(dir).invariantSeparatorsPath) }
            }
            val unwanted = names.filter { name ->
                name.startsWith("net/minecraft/") || name.startsWith("net/fabricmc/") || name.startsWith("kotlin/") || name.startsWith("thedarkcolour/") || name == "fabric.mod.json" || name.endsWith(".jar") ||
                Regex("dev/.*Check(?:Kt)?(?:\\$.*)?\\.class").matches(name) ||
                Regex(".*(?:^|/)(?:\\.DS_Store|\\._[^/]*|\\.gradle|\\.kotlin|\\.idea|\\.vscode|build|bin|run|logs|crash-reports|\\.env(?:\\..*)?)(?:/.*)?").matches(name) ||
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
                if (content.contains("-agentlib:jdwp") || content.contains("-Xrunjdwp") || content.contains("net/fabricmc/") || Regex("net/minecraft/class_\\d+").containsMatchIn(content)) unwanted.add(name)
            }
            if (unwanted.isNotEmpty()) throw GradleException("Release JAR contains development or Minecraft files: $unwanted")
            val metadata = zip.getInputStream(zip.getEntry("META-INF/neoforge.mods.toml")).use { org.tomlj.Toml.parse(it) }
            if (metadata.hasErrors()) throw GradleException("Invalid NeoForge metadata: ${metadata.errors()}")
            val mod = metadata.getArray("mods")!!.getTable(0)
            if (metadata.getString("modLoader") != "kotlinforforge" || metadata.getString("loaderVersion") != "[5.12,6)" || metadata.getString("license") != "MIT" || mod.getString("modId") != "spotlight" || mod.getString("version") != project.version.toString() || mod.getString("authors") != "Horyzon" || mod.getString("displayTest") != "IGNORE_ALL_VERSION") throw GradleException("Release metadata loader, version, license, authors or client compatibility mismatch")
            if (mod.getString("displayURL") != "https://codeberg.org/horyzon/Spotlight/" || mod.getString("modUrl") != "https://codeberg.org/horyzon/Spotlight/") throw GradleException("Spotlight homepage or repository metadata mismatch")
            requireClass("zone.hory.spotlight.commands.AboutKt")
            requireClass("zone.hory.spotlight.ui.AboutScreen")
            requireEntry("assets/spotlight/textures/gui/pfp.png")
            val image = zip.getInputStream(zip.getEntry("assets/spotlight/textures/gui/pfp.png")).use { javax.imageio.ImageIO.read(it) }
            if (image == null || image.width != 800 || image.height != 800) throw GradleException("Spotlight profile image must be an 800x800 PNG")
            val dependencies = metadata.getArray("dependencies.spotlight")!!
            mapOf("minecraft" to "[1.21.1]", "neoforge" to "[21.1.265,21.2)", "kotlinforforge" to "[5.12.0,6)").forEach { (id, range) ->
                val dependency = (0 until dependencies.size()).map { dependencies.getTable(it) }.find { it.getString("modId") == id }
                if (dependency == null || dependency.getString("type") != "required" || dependency.getString("versionRange") != range || dependency.getString("side") != "CLIENT") throw GradleException("Release dependency missing or mismatched: $id")
            }
            requireClass("zone.hory.spotlight.platform.SpotlightClient")
            val entrypoint = bytes("zone/hory/spotlight/platform/SpotlightClient.class").toString(Charsets.ISO_8859_1)
            if (!entrypoint.contains("Lnet/neoforged/fml/common/Mod;") || !entrypoint.contains("Lnet/neoforged/api/distmarker/Dist;") || !entrypoint.contains("CLIENT") || !entrypoint.contains("spotlight")) throw GradleException("Release entrypoint must declare @Mod(value = \"spotlight\", dist = Dist.CLIENT)")
            names.filter { it.endsWith(".class") }.forEach { name ->
                DataInputStream(zip.getInputStream(zip.getEntry(name))).use { data ->
                    if (data.readInt() != 0xCAFEBABE.toInt()) throw GradleException("Invalid class: $name")
                    data.readUnsignedShort()
                    if (data.readUnsignedShort() != 65) throw GradleException("Class must target Java 21: $name")
                }
            }
            val mixins = metadata.getArray("mixins")
            if (mixins == null || mixins.size() != 2 || (0 until mixins.size()).map { mixins.getTable(it).getString("config")!! }.sorted() != listOf("spotlight-optional.mixins.json", "spotlight.mixins.json")) throw GradleException("Release mixin registration mismatch")
            (0 until mixins.size()).forEach { index ->
                val name = mixins.getTable(index).getString("config")!!
                requireEntry(name)
                @Suppress("UNCHECKED_CAST")
                val config = groovy.json.JsonSlurper().parse(bytes(name).inputStream(), "UTF-8") as Map<String, Any>
                listOf("mixins", "client", "server").forEach { side ->
                    (config[side] as? List<*>)?.forEach { item -> requireClass(if (config["package"] != null) "${config["package"]}.$item" else item.toString()) }
                }
                (config["plugin"] as? String)?.let(::requireClass)
                (config["refmap"] as? String)?.let(::requireEntry)
            }
            logger.lifecycle("Release JAR validated: ${archive.name} (${names.size} entries)")
        }
    }
}
tasks.named("check") { dependsOn("releaseCheck") }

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

listOf(
    "itemNbtSchemaCheck" to "zone.hory.spotlight.core.ItemNbtSchemaCheck",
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
listOf(
    "completionPopupCheck" to "zone.hory.spotlight.ui.CompletionPopupFilter",
    "itemNbtEditorCheck" to "zone.hory.spotlight.platform.ItemNbtInputGuard",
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
