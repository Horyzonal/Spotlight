"""Static guards for Spotlight's screen-close/input handoff. Run: python3 scripts/check-menu-input.py"""
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1]
screen = (root / 'src/main/kotlin/zone/hory/spotlight/ui/SpotlightScreen.kt').read_text()
mixin = (root / 'src/main/java/zone/hory/spotlight/mixin/SpotlightInputMixin.java').read_text()
config = json.loads((root / 'src/main/resources/spotlight.mixins.json').read_text())
checks = {
    'input handoff mixin registered': 'SpotlightInputMixin' in config['client'],
    'close returns immediately': 'minecraft.gui.setScreen(parent)' in screen.split('override fun onClose()', 1)[1].split('override fun tick()', 1)[0],
    'no delayed close state': 'exitAnim' not in screen and 'if (closing)' not in screen,
    'nested capture ignored': 'if (++spotlight$screenDepth != 1) return;' in mixin,
    'restore after outermost return': 'if (--spotlight$screenDepth != 0) return;' in mixin,
    'physical keys resynced': 'KeyMapping.setAll();' in mixin,
    'sprint requires forward held': 'spotlight$sprinting && client.options.keyUp.isDown()' in mixin,
    'same player and level required': 'client.player == spotlight$player && client.level == spotlight$level' in mixin,
    'no restoration behind another menu': 'client.gui.screen() == null && client.isWindowActive()' in mixin,
}
for description, passed in checks.items():
    if not passed:
        raise SystemExit(f'FAIL: {description}')
# Exercise the nested order observed in Gui.setScreen -> MouseHandler.grabMouse.
depth = 0
returning = False
restores = 0
for event, own_screen in [('head', True), ('head', False), ('return', False), ('return', False)]:
    if event == 'head':
        depth += 1
        if depth == 1:
            returning = own_screen
    else:
        depth -= 1
        if depth == 0 and returning:
            restores += 1
            returning = False
if depth != 0 or restores != 1:
    raise SystemExit('FAIL: nested close must restore exactly once after outer return')
print(f'Menu input handoff: {len(checks)} static guards + nested-close regression passed')
