#!/usr/bin/env python3
"""Offline targeted compile/check: python3 src/test/kotlin/zone/hory/spotlight/platform/region-audit-check.py [target-id ...]. No Gradle."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[7]
CACHE = ROOT / '.gradle-user-home/caches'
JAVA = next((ROOT / 'build/compatibility/jdk25').glob('**/bin/java'))
JAVAC = JAVA.with_name('javac')
MODULES = CACHE / 'modules-2/files-2.1'
PACKAGE = 'zone/hory/spotlight'
CHECK = Path(__file__).with_name('RegionAuditCheck.kt')


def jars(group, artifact, version='*'):
    return sorted((MODULES / group / artifact).glob(version + '/*/*.jar'))


compiler = jars('org.jetbrains.kotlin', 'kotlin-compiler-embeddable', '2.4.21')
for artifact in ('kotlin-stdlib', 'kotlin-reflect', 'kotlin-script-runtime', 'kotlin-daemon-embeddable'):
    compiler += jars('org.jetbrains.kotlin', artifact, '2.4.21')
compiler += jars('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.11.0')
compiler += jars('org.jetbrains', 'annotations', '26.0.2')
common = [Path(p) for p in (ROOT / 'build/block-palette-classpath.txt').read_text().strip().split(os.pathsep)
          if p.endswith('.jar') and 'minecraft-merged' not in p]
common += jars('org.lwjgl', 'lwjgl-glfw')
common += jars('org.spongepowered', 'mixin') + jars('net.fabricmc', 'sponge-mixin')


def run(args, cwd):
    subprocess.run([str(a) for a in args], cwd=cwd, check=True, timeout=90)


def compile_kotlin(sources, out, cp, friends, cwd):
    run([JAVA, '-XX:-UsePerfData', '-cp', os.pathsep.join(map(str, compiler)),
         'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect',
         '-jvm-target', '17', '-Xfriend-paths=' + ','.join(map(str, friends)),
         '-classpath', os.pathsep.join(map(str, cp)), '-d', out, *sources], cwd)


def mouse_check(source, tmp):
    """Execute the exact mixin body against input/session doubles, both platform branches."""
    sources = {
        'com/mojang/blaze3d/platform/InputConstants.java': '''package com.mojang.blaze3d.platform;
public class InputConstants { public static final int MOUSE_BUTTON_LEFT=0, MOUSE_BUTTON_RIGHT=1, MOD_CONTROL=2, RELEASE=0, PRESS=1; }''',
        'net/minecraft/client/MouseHandler.java': '''package net.minecraft.client;
public class MouseHandler { public boolean isMouseGrabbed() { return true; } }''',
        'net/minecraft/client/input/MouseButtonInfo.java': '''package net.minecraft.client.input;
public record MouseButtonInfo(int button, int modifiers) {}''',
        'net/minecraft/client/input/InputQuirks.java': '''package net.minecraft.client.input;
public class InputQuirks { public static boolean SIMULATE_RIGHT_CLICK_WITH_LONG_LEFT_CLICK; }''',
        'net/minecraft/client/Minecraft.java': '''package net.minecraft.client;
public class Minecraft {
 public static boolean ON_OSX; private static final Minecraft INSTANCE=new Minecraft();
 public static Minecraft getInstance() { return INSTANCE; }
 public Object screen; public Gui gui=new Gui(); public MouseHandler mouseHandler=new MouseHandler();
 public Window getWindow() { return new Window(); } public Object getOverlay() { return null; }
 public boolean isWindowActive() { return true; }
 public static class Window { public long handle() { return 1; } public long getWindow() { return 1; } }
 public static class Gui { public Object screen() { return null; } public Object overlay() { return null; } }
}''',
        'zone/hory/spotlight/platform/RegionSelection.java': '''package zone.hory.spotlight.platform;
public class RegionSelection {
 public static final RegionSelection INSTANCE=new RegionSelection();
 public final java.util.List<Integer> clicks=new java.util.ArrayList<>();
 public boolean active() { return true; } public void selectPoint(int button) { clicks.add(button); }
}''',
        'zone/hory/spotlight/mixin/MouseCheck.java': '''package zone.hory.spotlight.mixin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import zone.hory.spotlight.platform.RegionSelection;
public class MouseCheck extends RegionSelectionMouseMixin {
 public static void main(String[] args) throws Exception {
  var method=java.util.Arrays.stream(RegionSelectionMouseMixin.class.getDeclaredMethods())
    .filter(m -> m.getName().equals("spotlight$select")).findFirst().orElseThrow(); method.setAccessible(true);
  boolean modern=method.getParameterTypes()[1]==MouseButtonInfo.class;
  for (boolean mac : new boolean[]{false,true}) {
   Minecraft.ON_OSX=mac; InputQuirks.SIMULATE_RIGHT_CLICK_WITH_LONG_LEFT_CLICK=mac;
   for (int button : new int[]{0,1}) for (int mods : new int[]{0,2}) {
    var instance=new MouseCheck(); var clicks=RegionSelection.INSTANCE.clicks; clicks.clear();
    for (int action : new int[]{1,1,0,1,0}) {
     var ci=new CallbackInfo("onButton",true);
     int modifiers=action==0 ? 0 : mods; // Control released before physical mouse release.
     if (modern) method.invoke(instance,1L,new MouseButtonInfo(button,modifiers),action,ci);
     else method.invoke(instance,1L,button,action,modifiers,ci);
     assert ci.isCancelled();
    }
    int expected=mac && button==0 && mods==2 ? 1 : button;
    assert clicks.equals(java.util.List.of(expected,expected)) : clicks;
   }
  }
  System.out.println("MouseCheck passed: macOS/non-macOS, left/Control-left/right, repeat/release/repress");
 }
}''',
    }
    stub = tmp / 'mouse'
    paths = []
    for name, text in sources.items():
        path = stub / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        paths.append(path)
    cp = os.pathsep.join(map(str, common))
    run([JAVAC, '-proc:none', '-cp', cp, '-d', stub, source, *paths], tmp)
    run([JAVA, '-ea', '-cp', str(stub) + os.pathsep + cp,
         'zone.hory.spotlight.mixin.MouseCheck'], tmp)


ports = json.loads((ROOT / 'targets/manifest.json').read_text())
for port in ports:
    if sys.argv[1:] and port['id'] not in sys.argv[1:]:
        continue
    base = ROOT / port['directory']
    main = base / 'src/main'
    version = port['id'].split('-', 1)[1]
    if port['id'].startswith('fabric-'):
        game = CACHE / 'fabric-loom' / version / 'minecraft-merged.jar'
        if not version.startswith('26.'):
            game = next((CACHE / 'fabric-loom/minecraftMaven/net/minecraft/minecraft-merged').glob(version + '-*/*.jar'))
    else:
        game = next((base / 'build/moddev/artifacts').glob(port['id'].split('-')[0] + '-*[0-9].jar'))
    metadata = json.loads((CACHE / 'fabric-loom' / version / 'mojang_minecraft_info.json').read_text())
    libraries = []
    for library in metadata['libraries']:
        group, artifact, revision, *_ = library['name'].split(':')
        libraries += jars(group, artifact, revision)
    legacy = base / 'build/moddev/junit/legacyClasspath.txt'
    if legacy.exists():
        libraries += [Path(p) for p in legacy.read_text().splitlines()]
    friends = [base / 'build/classes/kotlin/main', base / 'build/classes/kotlin/test']
    cp = [game, *friends, base / 'build/classes/java/main', base / 'build/classes/java/test', *libraries, *common]
    ray = (main / ('kotlin/' + PACKAGE + '/platform/MacroTargeting.kt')).read_text()
    assert 'trace(from, to, ::loaded, { !level.isOutsideBuildHeight(it) })' in ray
    assert 'ChunkStatus.FULL, false)' in ray
    print('CHECK', port['id'], flush=True)
    with tempfile.TemporaryDirectory(prefix='spotlight-region-') as directory:
        tmp = Path(directory)
        out = tmp / 'classes'
        out.mkdir()
        check = CHECK.read_text()
        if not version.startswith('26.'):
            check = check.replace('            net.minecraft.core.registries.BuiltInRegistries.DATA_COMPONENT_INITIALIZERS\n'
                                  '                .build(net.minecraft.data.registries.VanillaRegistries.createWorldLookup()).forEach { it.apply() }\n', '')
        if version in ('26.1', '26.2'):
            check = check.replace('createWorldLookup()', 'createLookup()')
        old_keys = version in ('1.20.1', '1.21.1', '1.21.4')
        if old_keys:
            check = check.replace('import net.minecraft.client.input.KeyEvent\n', '')
            check = check.replace('screen.keyPressed(KeyEvent(InputConstants.KEY_RETURN, 0, modifiers, false))',
                                  'screen.keyPressed(InputConstants.KEY_RETURN, 0, modifiers)')
        press = 'button(name).onPress(KeyEvent(InputConstants.KEY_RETURN, 0, 0, false))'
        if old_keys:
            check = check.replace(press, 'button(name).onPress()')
        elif version in ('1.21.11', '26.1', '26.2', '26.3'):
            check = check.replace(', modifiers, false)', ', modifiers)').replace(', 0, false)', ', 0)')
        local_check = tmp / 'RegionAuditCheck.kt'
        local_check.write_text(check)
        sources = [main / ('kotlin/' + PACKAGE + '/ui/FillScreen.kt'),
                   main / ('kotlin/' + PACKAGE + '/platform/MacroTargeting.kt'),
                   CHECK.with_name('MacroTargeting.kt'), CHECK.with_name('RegionSelectionCheck.kt'), local_check]
        compile_kotlin(sources, out, cp, friends, tmp)
        if version not in ('26.3', '26.4'):
            run([JAVAC, '-proc:none', '-cp', os.pathsep.join(map(str, [out, *cp])), '-d', out,
                 main / ('java/' + PACKAGE + '/mixin/RegionSelectionMouseMixin.java')], tmp)
        if port['id'].startswith('fabric-'):
            run([JAVA, '-ea', '-XX:-UsePerfData', '-Djava.awt.headless=true', '-cp',
                 os.pathsep.join(map(str, [out, *cp])), 'zone.hory.spotlight.platform.RegionAuditCheck'], tmp)
        else:
            print('Compiled; native widget execution requires loader bootstrap:', port['id'], flush=True)
        if version not in ('26.3', '26.4'):
            mouse_check(main / ('java/' + PACKAGE + '/mixin/RegionSelectionMouseMixin.java'), tmp)
print('Region audit checks passed (Fabric runtime; Forge/NeoForge compile; GLFW mouse doubles)', flush=True)
