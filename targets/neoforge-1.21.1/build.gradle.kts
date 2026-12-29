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
    if (name.endsWith("Check")) {
        dependsOn(tasks.named("prepareNeoForgeTestFiles"))
        doFirst {
            val entrypoint = mainClass.get()
            val testTask = tasks.named<Test>("test").get()
            workingDir = testTask.workingDir
            systemProperties(testTask.systemProperties)
            systemProperty("production", "true")
            jvmArgs(testTask.jvmArgs)
            testTask.jvmArgumentProviders.forEach { jvmArgs(it.asArguments()) }
            mainClass.set("dev.spotlight.validation.NeoForgeCheckLauncher")
            setArgs(listOf(entrypoint) + args)
            if (name == "remoteHeadsCheck" && project.hasProperty("liveHeads")) args("--live")
        }
    }
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

val checks = mapOf(
    "adaptiveSearchCheck" to "dev.spotlight.core.AdaptiveSearchCheck",
    "coreCheck" to "dev.spotlight.core.CoreCheckKt",
    "platformCheck" to "dev.spotlight.platform.PlatformCheck",
    "paletteCheck" to "dev.spotlight.ui.PaletteFlowKt",
    "requestedCoreCheck" to "dev.spotlight.core.RequestedCoreCheck",
    "commandSuggestionCheck" to "dev.spotlight.platform.CommandSuggestionTreeCheck",
    "paletteShortcutCheck" to "dev.spotlight.ui.PaletteShortcutsCheck",
    "macroCheck" to "dev.spotlight.core.MacroCheck",
    "macroRuntimeCheck" to "dev.spotlight.platform.MacroRuntimeCheck",
    "themeCheck" to "dev.spotlight.core.ThemeCheck",
    "menuLayoutCheck" to "dev.spotlight.ui.MenuLayoutCheck",
    "macroCompletionCheck" to "dev.spotlight.core.MacroCompletionCheck",
    "addLocationCheck" to "dev.spotlight.ui.AddLocationCheck",
    "nearestBlockSearchCheck" to "dev.spotlight.platform.NearestBlockSearchCheck",
    "blockHitActionsCheck" to "dev.spotlight.platform.BlockHitActionsCheck",
    "paletteClickCheck" to "dev.spotlight.ui.PaletteClickCheck",
    "extendedOptionsCheck" to "dev.spotlight.platform.ExtendedOptionsCheck",
    "runnerGamesCheck" to "dev.spotlight.core.games.RunnerGamesCheck",
    "puzzleGamesCheck" to "dev.spotlight.core.games.PuzzleGamesCheck",
    "serverPluginsCheck" to "dev.spotlight.platform.ServerPluginsCheck",
    "styledTextCheck" to "dev.spotlight.core.StyledTextCheck",
    "creativeBannerCheck" to "dev.spotlight.platform.CreativeBannerCheck",
    "textEditorCheck" to "dev.spotlight.ui.TextEditorScreenCheck",
    "colorPickerCheck" to "dev.spotlight.core.ColorPickerCheck",
    "regionSelectionCheck" to "dev.spotlight.platform.RegionSelectionCheck",
    "ingredientAllocationCheck" to "dev.spotlight.core.IngredientAllocationCheck",
    "recipeIndexCheck" to "dev.spotlight.platform.RecipeIndexCheck",
    "soundControlsCheck" to "dev.spotlight.platform.SoundControlsCheck",
    "musicTracksCheck" to "dev.spotlight.platform.MusicTracksCheck",
    "nowPlayingWidgetCheck" to "dev.spotlight.ui.NowPlayingWidgetCheck",
    "themeLibraryCheck" to "dev.spotlight.core.ThemeLibraryCheck",
    "bannerPatternGridCheck" to "dev.spotlight.ui.BannerPatternGridCheck",
    "itemVaultStorageCheck" to "dev.spotlight.platform.ItemVaultStorageCheck",
    "plaintextReconnectGuardCheck" to "dev.spotlight.platform.PlaintextReconnectGuardCheckKt",
    "verifiedSpotlightCheck" to "dev.spotlight.platform.VerifiedSpotlightCheck",
    "bannerStoreCheck" to "dev.spotlight.platform.BannerStoreCheck",
    "enchantsMenuLayoutCheck" to "dev.spotlight.ui.EnchantsMenuLayoutCheck",
    "neoForgeHooksCheck" to "dev.spotlight.platform.NeoForgeHooksCheck",
    "musicPreferencesCheck" to "dev.spotlight.core.MusicPreferencesCheck",
    "musicNavigationCheck" to "dev.spotlight.ui.MusicNavigationCheck",
    "nbtCompletionCheck" to "dev.spotlight.core.NbtCompletionCheck",
    "clientItemStorageCheck" to "dev.spotlight.platform.ClientItemStorageCheck",
    "encryptedChatCheck" to "dev.spotlight.platform.EncryptedChatCheck",
    "itemFactsCheck" to "dev.spotlight.platform.ItemFactsCheck",
    "accessCheck" to "dev.spotlight.platform.AccessCheck",
    "customCommandsCheck" to "dev.spotlight.platform.CustomCommandsCheck",
    "headDatabaseCheck" to "dev.spotlight.platform.HeadDatabaseCheck",
    "remoteHeadsCheck" to "dev.spotlight.platform.NewRemoteHeadsCheck",
    "customEnchantmentsCheck" to "dev.spotlight.platform.CustomEnchantmentsCheck",
    "enchantmentCompatibilityCheck" to "dev.spotlight.ui.EnchantmentCompatibilityCheck",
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
            requireClass("dev.spotlight.commands.AboutKt")
            requireClass("dev.spotlight.ui.AboutScreen")
            requireEntry("assets/spotlight/textures/gui/pfp.png")
            val image = zip.getInputStream(zip.getEntry("assets/spotlight/textures/gui/pfp.png")).use { javax.imageio.ImageIO.read(it) }
            if (image == null || image.width != 800 || image.height != 800) throw GradleException("Spotlight profile image must be an 800x800 PNG")
            val dependencies = metadata.getArray("dependencies.spotlight")!!
            mapOf("minecraft" to "[1.21.1]", "neoforge" to "[21.1.265,21.2)", "kotlinforforge" to "[5.12.0,6)").forEach { (id, range) ->
                val dependency = (0 until dependencies.size()).map { dependencies.getTable(it) }.find { it.getString("modId") == id }
                if (dependency == null || dependency.getString("type") != "required" || dependency.getString("versionRange") != range || dependency.getString("side") != "CLIENT") throw GradleException("Release dependency missing or mismatched: $id")
            }
            requireClass("dev.spotlight.platform.SpotlightClient")
            val entrypoint = bytes("dev/spotlight/platform/SpotlightClient.class").toString(Charsets.ISO_8859_1)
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
listOf("animationTimingCheck" to "dev.spotlight.ui.AnimationTimingCheck", "renderingCompatibilityCheck" to "dev.spotlight.ui.RenderingCompatibilityCheck", "screenSmokeCheck" to "dev.spotlight.ui.ScreenSmokeCheck").forEach { (taskName, entrypoint) ->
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
    "paletteCalculationsCheck" to "dev.spotlight.core.PaletteCalculationsCheckKt",
    "inventoryIndexCheck" to "dev.spotlight.core.InventoryIndexCheck",
    "inventoryIndexFilesCheck" to "dev.spotlight.platform.InventoryIndexFilesCheck",
    "inventorySearchIndexCheck" to "dev.spotlight.platform.InventorySearchIndexCheck",
    "inventorySearchScreenCheck" to "dev.spotlight.ui.InventorySearchScreenCheck",
    "clientChestLibraryCheck" to "dev.spotlight.platform.ClientChestLibraryCheck",
    "miningEstimateCheck" to "dev.spotlight.core.MiningEstimateCheck",
    "regionMaterialsCheck" to "dev.spotlight.core.RegionMaterialsCheck",
    "blockPaletteMathCheck" to "dev.spotlight.core.BlockPaletteMathCheck",
    "blockPaletteCheck" to "dev.spotlight.platform.BlockPaletteCheck",
    "blockDropsCheck" to "dev.spotlight.platform.BlockDropsCheck",
    "localNotesCheck" to "dev.spotlight.core.LocalNotesCheck",
    "noteMarkdownCheck" to "dev.spotlight.core.NoteMarkdownCheck",
    "utilityCalculatorsCheck" to "dev.spotlight.core.UtilityCalculatorsCheckKt",
    "developerToolsCheck" to "dev.spotlight.platform.DeveloperToolsCheck",
    "diagnosticToolsCheck" to "dev.spotlight.platform.DiagnosticToolsCheck",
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
