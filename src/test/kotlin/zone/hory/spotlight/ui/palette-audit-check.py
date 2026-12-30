#!/usr/bin/env python3
"""Post-fix palette regression check, all ten targets; offline, no Gradle.

Run explicitly: python3 src/test/kotlin/zone/hory/spotlight/ui/palette-audit-check.py
Future invocation compiles extracted production Kotlin plus PaletteAuditCheck.kt,
then runs against cached named Minecraft 1.21.4 APIs. No downloads or project output.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from tempfile import TemporaryDirectory

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[6]
PACKAGE = Path('src/main/kotlin/zone/hory/spotlight')
CACHE = ROOT / '.gradle-user-home/caches'
CLIENT = 'zone.hory.spotlight.platform.SpotlightClient'
CUSTOM = 'zone.hory.spotlight.platform.CustomCommands'
SAFE = 'zone.hory.spotlight.platform.SafeMode'


def cut(text, start, stop):
    begin = text.index(start)
    return text[begin:text.index(stop, begin)]


def normalized(text):
    # Platform screen/connection APIs only; leave tested state transitions intact.
    text = text.replace('minecraft!!.setScreen', 'minecraft.setScreen')
    text = text.replace('minecraft.gui.setScreen', 'minecraft.setScreen')
    text = text.replace('minecraft!!.screen', 'minecraft.screen')
    text = text.replace('minecraft.gui.screen()', 'minecraft.screen')
    text = text.replace('minecraft!!.connection', 'minecraft.connection')
    text = text.replace('?.commandDispatcher()', '?.commands')
    return text.replace(CLIENT, 'SpotlightClient').replace(CUSTOM, 'CustomCommands').replace(SAFE, 'SafeMode')


def pieces(screen, client, custom):
    screen = screen.replace('.matchesOpenKey(event.key(), event.scancode())', '.matchesOpenKey(event)')
    init = '\n'.join(next(line.strip() for line in screen.splitlines() if f'var {name} =' in line)
                     for name in ('closeOnOpenKeyArmed', 'openingKeyReleased', 'openingCharacterPending'))
    press = cut(screen, 'val openKey = ', 'if (event.hasAltDown()')
    release = cut(screen, 'if (' + CLIENT + '.matchesOpenKey(event))', 'return super.keyReleased')
    character = cut(screen, 'if (closeOnOpenKeyArmed && openingCharacterPending', 'if (!input.isFocused)')
    tick = cut(screen, 'val generation = ' + CUSTOM + '.generation', 'if (actionRelayoutPending)')

    narrowed = cut(screen, 'state.within.mapNotNull { row ->', '} else when (state.stage)')

    bundle = cut(custom, 'data class CustomCommand(', 'private val dir:') + '''private val dir = Path.of("fixtures/commands")
    ''' + cut(custom, 'private val disabledFile:', 'fun run(command:')
    bundle += cut(custom, 'fun setEnabled(', 'private fun send(')
    bundle += '''private fun send(text: String) { recorded = text }
    private fun expandForClient(template: String, args: String) = expandTemplate(template, args, "Player", null, null)
    ''' + cut(custom, 'fun tick()', 'private fun expandForClient(') + '}\n'
    bundle += custom[custom.index('internal fun needsArgs'):]
    return {
        'init': init,
        'down': next(line.strip() for line in client.splitlines() if 'fun isOpenKeyDown()' in line),
        'press': press,
        'release': release,
        'character': character,
        'quantity': cut(screen, 'private fun quantityLimit()', 'private fun quantityValue()'),
        'lookup': cut(screen, 'private fun command(id:', 'private fun commandEntry('),
        'setQuery': cut(screen, 'private fun setQuery(', 'private fun queryChanged('),
        'selector': cut(screen, 'private fun openSelector(', 'private fun completeSlash('),
        'tick': tick,
        'narrowed': narrowed,
        'bundle': bundle,
    }


def source_contract(target):
    folder = ROOT / target['directory'] / PACKAGE
    screen = (folder / 'ui/SpotlightScreen.kt').read_text()
    client = (folder / 'platform/SpotlightClient.kt').read_text()
    spotlight = (folder / 'platform/Spotlight.kt').read_text()
    custom = (folder / 'platform/CustomCommands.kt').read_text()
    menu = (folder / 'ui/CommandMenuScreen.kt').read_text()
    p = pieces(screen, client, custom)
    assert 'openKeyMapping?.isDown == true' in p['down'], target['id']
    opens = re.findall(r'Spotlight\.open\(([^\n)]*)\)', client)
    assert opens.count('openedByKey = true, suppressOpeningCharacter = true') == 1, target['id']
    assert opens.count('openedByKey = true') == 1 and len(opens) == 2, target['id']
    assert re.search(r'while \(key.consumeClick\(\)\).*?Spotlight.open\(openedByKey = true\)', client, re.S)
    assert 'CustomCommands.tick()' in client and 'openKeyMapping = key' in client
    assert re.search(r'fun open\(parent: Screen\? = [^\n]*openedByKey: Boolean = false, suppressOpeningCharacter: Boolean = false\)', spotlight)
    assert 'SpotlightScreen(parent, openedByKey, suppressOpeningCharacter = suppressOpeningCharacter)' in spotlight
    assert 'suppressOpeningCharacter: Boolean = false' in screen
    assert 'openingKeyReleased = !suppressOpeningCharacter && !' + CLIENT + '.isOpenKeyDown()' in p['init']
    assert 'openingCharacterPending = suppressOpeningCharacter' in p['init']
    assert 'if (!openKey) openingCharacterPending = false' in p['press']
    assert 'openingCharacterPending = true' in p['press']
    assert 'openingKeyReleased = true; openingCharacterPending = false' in p['release']
    assert 'openingCharacterPending &&' in p['character'] and 'closeOnOpenKeyArmed = false' in p['character']
    assert 'Spotlight.stack(id).maxStackSize * 100' in p['quantity'] and '?: 0' in p['quantity']
    assert 'else 2304' in p['quantity']
    assert 'parseQuantity(input.value.ifBlank { "1" }, quantityLimit())' in screen
    assert 'else command(state.commandId)?.let { execute(it, quantity) }' in screen
    assert 'Spotlight.executeSlash("/give @s $id ${context.quantity}")' in (folder / 'commands/give.kt').read_text()
    menu_open = cut(screen, 'private fun openMenu()', 'private fun paletteMouse(')
    assert 'val selectorText = input.value' in menu_open and 'val selectorCursor = input.cursorPosition' in menu_open
    assert 'selectorSpan(selectorText, selectorCursor)' in menu_open
    assert 'openSelector(selectorText, selectorCursor)' in menu_open
    assert re.search(r'setScreen\(parent\)\s+action.run\(\)', menu)
    assert 'text: String = input.value, cursor: Int = input.cursorPosition' in p['selector']
    assert 'input.value != text' in p['selector'] and 'selectorSpan(text, cursor) ?: return false' in p['selector']
    assert 'setQuery(text.replaceRange(selector.first, selector.last + 1, value), selector.first + value.length)' in p['selector']
    assert all(token in p['setQuery'] for token in ('input.value = text', 'input.setCursorPosition(cursor)', 'input.setHighlightPos(cursor)', 'queryChanged(input.value)'))
    assert 'flow.edit(text)' in cut(screen, 'private fun queryChanged(', 'private fun command(id:')
    assert 'input.value = flow.state.query' in screen
    assert 'customCommandGeneration = ' + CUSTOM + '.generation' in screen
    assert 'customCommandGeneration != generation' in p['tick'] and 'refresh()' in p['tick']
    assert 'commands.filterNot { it.id.startsWith("custom:") }' in p['tick']
    assert SAFE + '.active' in p['tick'] and '.distinctBy { it.id }' in p['tick']
    assert 'check(all().any { it == c })' in p['bundle']
    assert p['bundle'].index('check(all().any { it == c })') < p['bundle'].index('if (ctx.text.isEmpty()')
    assert 'if (changed) generation++' in custom and 'val changed = active != loaded' in custom
    assert 'row.id.startsWith("custom:") -> command(row.id)?.takeUnless { activeFilters }?.let(commandEntry)' in p['narrowed']
    editor = (folder / 'ui/SelectorScreen.kt').read_text().split('private fun apply()')[1]
    assert editor.index('SelectorModel.parse(text)') < editor.index('EntitySelectorParser(')
    return {name: normalized(value) for name, value in p.items()}, (folder / 'ui/SelectorModel.kt').read_text()


def tool(name):
    candidates = sorted((ROOT / 'build/compatibility/jdk25').glob(f'**/bin/{name}'))
    found = str(candidates[-1]) if candidates else shutil.which(name)
    if not found:
        raise SystemExit(f'Missing local JDK tool: {name}')
    return found


def jar(group, name, version):
    paths = sorted((CACHE / 'modules-2/files-2.1' / group / name / version).glob(f'*/{name}-{version}.jar'))
    if not paths:
        raise SystemExit(f'Missing offline dependency: {group}:{name}:{version}')
    return paths[-1]


def native_contract(mc):
    classes = ['server.commands.GiveCommand', 'client.KeyMapping', 'client.gui.components.EditBox', 'client.Minecraft']
    code = subprocess.check_output([tool('javap'), '-p', '-c', '-constants', '-classpath', str(mc),
                                    *('net.minecraft.' + name for name in classes)], text=True, timeout=30)

    def method(name):
        return next(part for part in code.split('\n\n') if part.strip() and ' ' + name + '(' in part.splitlines()[0])

    assert re.search(r'getMaxStackSize:.*?bipush\s+100\s+\d+: imul.*?if_icmple', method('giveItem'), re.S)
    assert 'moveCursorToEnd:' in method('setValue')
    assert 'Screen.init:' in method('setScreen')
    assert 'clickCount:I' in method('consumeClick') and 'isDown:Z' in method('isDown')


def harness(p):
    init = p['init'].replace('private var ', 'var ')
    methods = '\n'.join(p[name].replace('private fun ', 'fun ') for name in ('quantity', 'lookup', 'setQuery', 'selector'))
    snapshot = cut((ROOT / PACKAGE / 'ui/SpotlightScreen.kt').read_text(), 'internal class SlashSnapshot(', 'class SpotlightScreen(')
    quantity = cut((ROOT / 'core' / PACKAGE / 'core/Core.kt').read_text(), 'fun parseQuantity(', 'private val PLAYER_NAME')
    return '''package zone.hory.spotlight.ui
import com.google.gson.*
import java.nio.file.*
import java.util.Locale
import net.minecraft.client.KeyMapping
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items

class CommandAccess(val menuSafe: Boolean, val minPermission: Int)
class Context(val text: String = "")
class SpotlightCommand(val id: String, val title: String, val description: String,
    val unavailable: () -> String?, val access: CommandAccess, val execute: (Context) -> Unit)
fun worldUnavailable(): String? = null
fun notifySpotlight(message: String) {}
var recorded = ""
object SafeMode { var active = false }
object Spotlight {
    var requestedCommandId: String? = null
    var requestedQuery: String? = null
    fun open(): Nothing = error("Unexpected stale prefill")
    val spotlightSettings: Spotlight get() = this
    var closeOnOpenKey = true
    fun stack(id: String): ItemStack = when (id) {
        "minecraft:diamond_sword" -> Items.DIAMOND_SWORD.defaultInstance
        "minecraft:ender_pearl" -> Items.ENDER_PEARL.defaultInstance
        "minecraft:stone" -> Items.STONE.defaultInstance
        else -> error("Unknown item: $id")
    }
    fun catalogEntry(id: String, activeFilters: Boolean): Entry? = null
}
object SpotlightClient {
    var openKeyMapping: KeyMapping? = null
''' + p['down'] + '\n}\n' + p['bundle'] + quantity + snapshot + '''
enum class PaletteStage { ROOT, QUANTITY }
class State {
    var give: String? = null
    var commandId = "spotlight:command_give"
    var itemId: String? = null
    var query = ""
    var stage = PaletteStage.ROOT
    var within = emptyList<Entry>()
}
class Flow { val state = State() }
data class Entry(val id: String, val detail: String)
class FixtureInput {
    private var cursor = 0
    val cursorPosition get() = cursor
    var highlight = 0
        private set
    var value = ""
        set(text) { field = text; cursor = text.length; highlight = text.length }
    fun setCursorPosition(cursor: Int) { this.cursor = cursor }
    fun setHighlightPos(cursor: Int) { highlight = cursor }
}
class FixtureConnection(var commands: Any = Any())
class FixtureMinecraft {
    private var currentScreen: Any? = null
    val screen get() = currentScreen
    var connection: FixtureConnection? = FixtureConnection()
    fun setScreen(next: Any?) {
        currentScreen = next
        if (next is PaletteHarness) next.input.value = next.flow.state.query
    }
}
class SelectorScreen(val parent: PaletteHarness, val original: String, val accept: (String) -> Unit)
class PaletteHarness(openedByKey: Boolean = false, suppressOpeningCharacter: Boolean = false) {
''' + init + '''
    val flow = Flow()
    val input = FixtureInput()
    val minecraft = FixtureMinecraft()
    val parent: Any? = null
    var changingInput = false
    var focusedInput = false
    var queryChanges = 0
    var removalGeneration = 0L
    var customCommandGeneration = -1L
    var commands = emptyList<SpotlightCommand>()
    var refreshes = 0
    init { minecraft.setScreen(this) }
    fun queryChanged(text: String) { flow.state.query = text; queryChanges++ }
    fun setFocused(input: FixtureInput) { focusedInput = input === this.input }
    fun refresh() { refreshes++ }
''' + methods + '''
    fun press(openKey: Boolean): Boolean {
''' + p['press'][p['press'].index('if (!openKey)'):] + '''return false
    }
    fun release(openKey: Boolean) {
''' + p['release'].replace('SpotlightClient.matchesOpenKey(event)', 'openKey') + '''
    }
    fun character(): Boolean {
''' + p['character'] + '''return false
    }
    fun refreshCustomCommands() {
''' + p['tick'] + '''
    }
    fun narrowed(rows: List<Entry>, activeFilters: Boolean = false): List<Entry> {
        val state = flow.state
        state.within = rows
        val liveEntries = emptyMap<String, Entry>()
        val commandEntry = { command: SpotlightCommand -> Entry(command.id, command.description) }
        return ''' + p['narrowed'] + '''
    }
}
'''


def main():
    assert __debug__, 'Run without -O: assertions are required'
    targets = json.loads((ROOT / 'targets/manifest.json').read_text())
    assert len(targets) == 10 and len({t['id'] for t in targets}) == 10
    reference, model = source_contract(targets[0])
    for target in targets:
        current, current_model = source_contract(target)
        for name in reference:
            assert current[name].split() == reference[name].split(), f"{target['id']}: extracted {name} differs"
        expected_model = model.replace('"seaprn"', '"seapr"') if target['id'].endswith('-1.20.1') else model
        assert current_model.split() == expected_model.split(), f"{target['id']}: selector model differs"
        print(target['id'], 'post-fix source parity passed', flush=True)
    loom = CACHE / 'fabric-loom'
    matches = sorted(loom.glob('minecraftMaven/net/minecraft/minecraft-merged/1.21.4-*/*.jar'))
    if not matches:
        raise SystemExit('Missing cached named Minecraft 1.21.4 jar')
    mc = matches[-1]
    native_contract(mc)
    compiler = [jar('org.jetbrains.kotlin', 'kotlin-' + name, '2.2.21')
                for name in ('compiler-embeddable', 'stdlib', 'reflect', 'daemon-embeddable')]
    compiler += [jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.8.0'), jar('org.jetbrains', 'annotations', '13.0')]
    libraries = json.loads((loom / '1.21.4/mojang_minecraft_info.json').read_text())['libraries']
    cp = os.pathsep.join(map(str, [mc, compiler[1]] + [jar(*lib['name'].split(':')) for lib in libraries if lib['name'].count(':') == 2]))

    # Classifiers have separate Gradle hash directories from their main jars.
    natives = [next((CACHE / 'modules-2/files-2.1/org.lwjgl' / name / '3.3.3').glob('*/' + name + '-3.3.3-natives-macos-arm64.jar'), None)
               for name in ('lwjgl', 'lwjgl-glfw')]
    if any(path is None for path in natives):
        raise SystemExit('Missing cached LWJGL 3.3.3 macOS ARM64 natives')
    with TemporaryDirectory(prefix='palette-audit-check-') as temporary:
        tmp = Path(temporary)
        generated = tmp / 'PaletteHarness.kt'
        generated.write_text(harness(reference))
        selector = tmp / 'SelectorModel.kt'
        selector.write_text(model)
        java = [tool('java'), '-Djava.awt.headless=true', '-Djava.io.tmpdir=' + temporary, '-cp']
        subprocess.run([*java, os.pathsep.join(map(str, compiler)), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-jvm-target', '21', '-classpath', cp, '-d', temporary,
                        str(generated), str(selector), str(ROOT / 'tests/audit/PaletteAuditCheck.kt')], cwd=tmp, check=True, timeout=60)
        subprocess.run([*java, os.pathsep.join([temporary, cp, *map(str, natives)]),
                        'zone.hory.spotlight.ui.PaletteAuditCheck'], cwd=tmp, check=True, timeout=60)


if __name__ == '__main__':
    main()
