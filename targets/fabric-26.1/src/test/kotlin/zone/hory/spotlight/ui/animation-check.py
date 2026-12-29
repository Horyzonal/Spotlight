#!/usr/bin/env python3
"""Offline focused compile/check. --sync copies canonical timing; default rejects drift.

Main's shared-file report can invoke --parity-only. No Gradle files are changed.
Fixtures check adapter behavior/pose balance, not Minecraft rendering or linkage.
"""
import argparse
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[6]
REL = Path("src/main/kotlin/zone/hory/spotlight")
CANONICAL = ROOT / "shared/src/main/kotlin/zone/hory/spotlight/core/AnimationTiming.kt"
BACKPORTS = ("1.20.1", "1.21.1", "1.21.11", "1.21.4", "26.1", "26.2", "26.3",
             "forge-1.20.1", "main", "neoforge-1.21.1")
ROOTS = [ROOT] + [ROOT / "build/backports" / name for name in BACKPORTS]


def run(*args):
    subprocess.run([str(arg) for arg in args], check=True, timeout=60)


def jar(group, artifact, version):
    directory = Path.home() / ".gradle/caches/modules-2/files-2.1" / group / artifact / version
    matches = list(directory.glob(f"*/{artifact}-{version}.jar"))
    if len(matches) != 1:
        raise SystemExit(f"Expected one cached {artifact} {version}: {matches}")
    return matches[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sync", action="store_true", help="Explicitly replace local timing copies")
    parser.add_argument("--parity-only", action="store_true")
    parser.add_argument("--compiler-version", default="2.4.21")
    args = parser.parse_args()
    canonical = CANONICAL.read_bytes()
    for root in ROOTS:
        target = root / REL / "core/AnimationTiming.kt"
        if args.sync:
            target.write_bytes(canonical)
        if target.read_bytes() != canonical:
            raise SystemExit(f"Timing drift: {target}")
    print("AnimationTiming parity: root + 10 backports", flush=True)
    if args.parity_only:
        return
    version = args.compiler_version
    stdlib = jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    annotations = jar("org.jetbrains", "annotations", "13.0")
    compiler = [jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", version), stdlib,
                jar("org.jetbrains.kotlin", "kotlin-script-runtime", version), annotations,
                jar("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4")]
    if version == "2.0.21":
        compiler.append(jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"))
    classpath = ":".join(map(str, [stdlib, annotations]))
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="animation-check-", dir=build) as directory:
        temp = Path(directory)
        platform = temp / "Platform.kt"
        platform.write_text('''package zone.hory.spotlight.platform
class Settings(var animations: Boolean = true, var animationSpeed: Int = 100)
object Spotlight { var spotlightSettings: Settings? = null }
''')
        graphics = temp / "Graphics.kt"
        graphics.write_text('''package net.minecraft.client.gui
class Pose {
    var depth = 0
    fun pushMatrix() { depth++ }
    fun popMatrix() { check(depth > 0); depth-- }
    fun pushPose() { depth++ }
    fun popPose() { check(depth > 0); depth-- }
    fun translate(x: Float, y: Float) {}
    fun translate(x: Float, y: Float, z: Float) {}
}
class GuiGraphics { private val p = Pose(); fun pose() = p }
class GuiGraphicsExtractor { private val p = Pose(); fun pose() = p }
''')
        screen = temp / "Screen.kt"
        screen.write_text("package net.minecraft.client.gui.screens\nopen class Screen\n")
        theme = temp / "Theme.kt"
        theme.write_text('''package zone.hory.spotlight.ui
object SpotlightTheme {
    var entranceAlpha = 1f; private set
    fun setEntranceAlpha(value: Float) { entranceAlpha = value }
}
''')
        for index, root in enumerate(ROOTS):
            print(f"Kotlin {version}: {root.relative_to(ROOT) or '.'}", flush=True)
            menu = root / REL / "ui/MenuEntrance.kt"
            source = menu.read_text()
            graphics_type = "GuiGraphicsExtractor" if "import net.minecraft.client.gui.GuiGraphicsExtractor" in source else "GuiGraphics"
            uses_speed = "spotlightSettings?.animationSpeed" in (root / REL / "ui/Anim.kt").read_text()
            fixture = temp / "AdapterCheck.kt"
            fixture.write_text('''package zone.hory.spotlight.ui
import zone.hory.spotlight.platform.Settings
import zone.hory.spotlight.platform.Spotlight
fun main() {
    AnimationTimingCheck.main(emptyArray())
    Spotlight.spotlightSettings = Settings(animations = false)
    val value = AnimFloat()
    value.animate(1f)
    check(value.value == 1f && !value.active)
    val entrance = ScreenEntrance()
    entrance.tick()
    check(entrance.alpha == 1f && entrance.offsetY == 0f)
    val curtain = CurtainEntrance()
    curtain.tick()
    check(curtain.done && curtain.contentAlpha == 1f && curtain.rowAlpha(5) == 1f && curtain.rowOffset(5) == 0f)
    val exit = CurtainExit()
    exit.tick()
    check(exit.done && exit.contentAlpha == 0f && exit.curtain == 0f && exit.wire == 0f)
    check(StaggerReveal().alpha(5) == 1f && StaggerReveal().offset(5) == 0f)
    Spotlight.spotlightSettings = Settings()
    val running = AnimFloat()
    running.animate(1f)
    Spotlight.spotlightSettings!!.animations = false
    running.tick()
    check(running.value == 1f && !running.active)
    Spotlight.spotlightSettings = Settings()
    val g = net.minecraft.client.gui.GRAPHICS()
    val menu = MenuEntrance()
    menu.begin(g)
    val depth = g.pose().depth
    val alpha = SpotlightTheme.entranceAlpha
    menu.begin(g)
    check(g.pose().depth == depth && SpotlightTheme.entranceAlpha == alpha)
    menu.end(g)
    check(g.pose().depth == depth && SpotlightTheme.entranceAlpha == alpha)
    menu.end(g)
    check(g.pose().depth == 0 && SpotlightTheme.entranceAlpha == 1f)
    menu.end(g)
    check(g.pose().depth == 0)
    Spotlight.spotlightSettings!!.animations = false
    val disabledMenu = MenuEntrance()
    disabledMenu.begin(g); disabledMenu.begin(g); disabledMenu.end(g); disabledMenu.end(g)
    check(g.pose().depth == 0 && SpotlightTheme.entranceAlpha == 1f)
    Spotlight.spotlightSettings = Settings(animationSpeed = 50)
    check(animationSpeed == SLOW)
    Spotlight.spotlightSettings!!.animationSpeed = 200
    check(animationSpeed == FAST)
    Spotlight.spotlightSettings = null
    check(animationSpeed == 1f)
    println("Animation adapters/menu nesting passed")
}
'''.replace("GRAPHICS", graphics_type).replace("SLOW", "0.5f" if uses_speed else "1f").replace("FAST", "2f" if uses_speed else "1f"))
            output = temp / f"classes-{index}"
            run("java", "-cp", ":".join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                "-no-stdlib", "-no-reflect", "-classpath", classpath, "-jvm-target", "17", "-d", output,
                root / REL / "core/AnimationTiming.kt", root / REL / "ui/Anim.kt", menu,
                Path(__file__).with_name("AnimationTimingCheck.kt"), platform, graphics, screen, theme, fixture)
            run("java", "-cp", f"{output}:{classpath}", "zone.hory.spotlight.ui.AdapterCheckKt")
    print("All 11 focused animation compiles/checks passed", flush=True)


if __name__ == "__main__":
    main()
