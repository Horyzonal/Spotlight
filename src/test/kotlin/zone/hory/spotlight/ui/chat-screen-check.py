#!/usr/bin/env python3
"""Offline Round7 #89–91: execute extracted chat UI methods; verify cached native APIs.

Run: python3 src/test/kotlin/zone/hory/spotlight/ui/chat-screen-check.py
Requires a local JDK, cached Kotlin compiler/Minecraft jars. Never invokes Gradle.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[7]
HERE = Path(__file__).resolve().parent
CACHE = ROOT / '.gradle-user-home/caches'


def tool(name):
    candidates = list(Path.home().glob(f'.local/wax/Cellar/openjdk@25/*/libexec/openjdk.jdk/Contents/Home/bin/{name}'))
    found = str(candidates[-1]) if candidates else shutil.which(name)
    if not found:
        raise SystemExit(f'Missing local JDK tool: {name}')
    return found


def jar(group, artifact, version='*'):
    paths = sorted((CACHE / 'modules-2/files-2.1' / group / artifact).glob(f'{version}/*/{artifact}-*.jar'))
    paths = [p for p in paths if not p.name.endswith(('-sources.jar', '-javadoc.jar'))]
    if not paths:
        raise SystemExit(f'Missing offline dependency: {group}:{artifact}:{version}')
    return paths[-1]


def block(source, marker):
    start = source.index(marker)
    brace = source.index('{', start)
    depth = 1
    end = brace + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


def native_contract(target, base, modern):
    loader, version = target['id'].split('-', 1)
    loom = CACHE / 'fabric-loom'
    if loader != 'fabric':
        paths = sorted((base / 'build/moddev/artifacts').glob(loader + '-*[0-9].jar'))
    elif version.startswith('26.'):
        paths = [loom / version / 'minecraft-client.jar']
    else:
        paths = sorted(loom.glob('minecraftMaven/net/minecraft/minecraft-merged/' + version + '-*/*.jar'))
    if not paths or not paths[-1].is_file():
        raise SystemExit(f"Missing cached native jar: {target['id']}")
    classes = ['components.EditBox', 'components.events.ContainerEventHandler',
               'components.events.GuiEventListener', 'screens.Screen']
    code = subprocess.check_output([tool('javap'), '-p', '-c', '-classpath', str(paths[-1]),
                                   *('net.minecraft.client.gui.' + c for c in classes)], text=True, timeout=30)

    def method(name):
        return next(m for m in code.split('\n\n') if m.strip() and ' ' + name + '(' in m.splitlines()[0])

    # Fixture behavior must match the cached widget, not an idealized setValue.
    assert 'String.substring:' in method('setValue') and 'onValueChange:' in method('setValue')
    assert re.search(r'aload_1\s+\d+: invokeinterface [^\n]*Consumer.accept:', method('onValueChange'))
    assert 'setHighlightPos:' in method('moveCursorTo')
    for name in ('setFocused', 'setCursorPosition'):
        assert not re.search('highlightPos|setHighlightPos|moveCursorTo', method(name))
    assert all(s in method('insertText') for s in ('cursorPos:I', 'highlightPos:I', 'Math.min:', 'Math.max:', 'StringBuilder.replace:'))
    signatures = code.split('public interface net.minecraft.client.gui.components.events.GuiEventListener', 1)[1]
    if modern:
        assert 'mouseClicked(net.minecraft.client.input.MouseButtonEvent, boolean)' in signatures
        assert 'mouseReleased(net.minecraft.client.input.MouseButtonEvent)' in signatures
        assert 'mouseDragged(net.minecraft.client.input.MouseButtonEvent, double, double)' in signatures
    else:
        assert 'mouseClicked(double, double, int)' in signatures
        assert 'mouseReleased(double, double, int)' in signatures
        assert 'mouseDragged(double, double, int, double, double)' in signatures
    assert 'mouseMoved(double, double)' in signatures


def harness(source):
    modern = 'import net.minecraft.client.input.KeyEvent' in source
    popup = block(source, '    private fun openEmojiPopup()')
    close = block(source, '    private fun closeEmojiPopup()')
    insert = block(source, '    private fun insertEmoji(')
    restore = block(source, '    private fun restoreInput()')
    responder = block(source, '        input.setResponder {')
    assert 'input.value = drafts.value\n        drafts.edit(input.value)' in source
    assert 'if (event.isEscape) { closeEmojiPopup(); return true }' in source
    assert 'input.setMaxLength(256)' in source
    declarations = block(source, 'internal class ChatDrafts(')
    methods = [popup, close, insert, restore]
    methods += [block(source, '    override fun ' + name + '(') for name in
                ('mouseClicked', 'mouseReleased', 'mouseDragged', 'mouseMoved', 'mouseScrolled')]
    # Only the pre-transport input validation is included.
    send_value = re.search(r'        val text = drafts.value.trim\(\)', source)[0]
    send_limit = next(line for line in source.splitlines() if 'require(text.length <= 256' in line)
    adapter = '''
    fun click(x: Double, y: Double, b: Int) = mouseClicked(MouseButtonEvent(x, y, b), false)
    fun release(x: Double, y: Double, b: Int) = mouseReleased(MouseButtonEvent(x, y, b))
    fun drag(x: Double, y: Double, b: Int) = mouseDragged(MouseButtonEvent(x, y, b), 3.0, 0.0)
''' if modern else '''
    fun click(x: Double, y: Double, b: Int) = mouseClicked(x, y, b)
    fun release(x: Double, y: Double, b: Int) = mouseReleased(x, y, b)
    fun drag(x: Double, y: Double, b: Int) = mouseDragged(x, y, b, 3.0, 0.0)
'''
    scroll_args = 'x, y, 0.0, -1.0' if 'horizontal: Double' in methods[-1] else 'x, y, -1.0'
    code = 'import java.util.UUID\nimport kotlin.math.sign\n' + declarations + '''
internal class ChatHarness : FixtureScreen() {
    val drafts = ChatDrafts(null)
    var input = EditBox()
    var updatingInput = false
    var emojiOpen = false
    var emojiQuery = ""
    var emojiSelected = 0
    var emojiOffset = 0
    var emojiColumns = 1
    var emojiRows = 1
    var emojiCellWidth = 1
    lateinit var emojiSearch: EditBox
    val emojiCells = mutableListOf<Widget>()
    val font = 0
    val contentLeft = 152
    val contentWidth = 320
    val left = 8
    val top = 8
    val panelWidth = 464
    val panelHeight = 324
    val messagesTop = 80
    val messagesBottom = 284
    var tabOffset = 0
    var scroll = 0
    var followLatest = true
    val rows = listOf(Row(500))
    var tabRebuilds = 0
    fun rebuildTabs() { tabRebuilds++ }
    fun refreshEmoji() {}
    fun emojiResults() = emojiEntries()
    fun syncConnection() = false
    init {
        val currentInput = input
''' + responder + '''
    }
    fun checkSendValue() {
''' + send_value + '\n' + send_limit + '''
    }
'''
    for name in ('emojiPopupWidth', 'emojiPopupHeight', 'emojiPopupLeft', 'emojiPopupTop'):
        code += next(line for line in source.splitlines() if 'private val ' + name + ' ' in line) + '\n'
    code += source[source.index('    private fun emojiMaxOffset('):source.index('    private fun emojiResults(')]
    code += '\n'.join(method.replace('private fun ', 'fun ') for method in methods)
    code += adapter + f'    fun scroll(x: Double, y: Double) = mouseScrolled({scroll_args})\n' + '}\n'
    return code


def main():
    assert __debug__, 'Run without -O: assertions are required'
    targets = json.loads((ROOT / 'targets/manifest.json').read_text())
    assert len(targets) == 10
    compiler = jar('org.jetbrains.kotlin', 'kotlin-compiler-embeddable', '2.2.21')
    stdlib = jar('org.jetbrains.kotlin', 'kotlin-stdlib', '2.2.21')
    dependencies = [compiler, stdlib, jar('org.jetbrains.kotlin', 'kotlin-script-runtime', '2.2.21'),
                    jar('org.jetbrains.kotlin', 'kotlin-reflect', '2.2.21'),
                    jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.10.2'),
                    jar('org.jetbrains', 'annotations')]
    cp = os.pathsep.join(map(str, dependencies))
    for target in targets:
        base = ROOT / target['directory']
        source = (base / 'src/main/kotlin/zone/hory/spotlight/ui/ChatScreen.kt').read_text()
        native_contract(target, base, 'import net.minecraft.client.input.KeyEvent' in source)
        with tempfile.TemporaryDirectory(prefix='chat-screen-check-') as temporary:
            directory = Path(temporary)
            generated = directory / 'ChatHarness.kt'
            generated.write_text(harness(source))
            output = directory / 'classes'
            subprocess.run([tool('java'), '-cp', cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                            '-no-stdlib', '-no-reflect', '-nowarn', '-classpath', os.pathsep.join(map(str, [stdlib, dependencies[-1]])),
                            '-d', str(output), str(generated), str(ROOT / 'tests/audit/ChatScreenCheck.kt')], check=True, timeout=60)
            print(target['id'], flush=True)
            subprocess.run([tool('java'), '-cp', os.pathsep.join(map(str, [output, stdlib])), 'ChatScreenCheckKt'], check=True, timeout=15)
    print('10/10 targets passed; cached native contracts + extracted UI methods; no Gradle/network/client/transport.')


if __name__ == '__main__':
    main()
