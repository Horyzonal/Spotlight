package zone.hory.spotlight.ui

import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import zone.hory.spotlight.platform.ContextTools

/** StorageScreen supplies the root native GuiGraphicsExtractor rendering signatures. */
class ContextToolsScreen(parent: Screen?, private val comparison: ContextTools.Comparison = ContextTools.comparison()) :
    StorageScreen(parent, "Item comparison") {
    private var baseline = ContextTools.Candidate(comparison.baselineSource, comparison.held)
    private var differencesOnly = false
    private var query = ""
    private var registry = false
    private var page = 0
    private var selected: ContextTools.Candidate? = null
    private var pickerSelection: ContextTools.Candidate? = null
    private var picking = true
    private var focusLabel = "Inventory"
    private var pickerScroll = 0
    private var detailsScroll = 0

    override fun init() {
        super.init()
        restoreContentScroll(if (picking) pickerScroll else detailsScroll)
        setInitialFocus()
    }

    override fun setInitialFocus() {
        val buttons = children().filterIsInstance<Button>()
        val button = buttons.firstOrNull { it.message.string == catalogText(focusLabel).string }
            ?: buttons.firstOrNull { it.message.string == catalogText(searchLabel()).string }
            ?: buttons.firstOrNull()
        button?.let { setInitialFocus(it); revealFocusedControl() }
    }

    private fun controls(vararg labels: String, action: (Int) -> Unit) {
        row(*labels) { index -> focusLabel = labels[index]; action(index) }
    }

    private fun searchLabel() = "Search: ${query.ifEmpty { "all" }}"
    private fun candidateLabel(candidate: ContextTools.Candidate) =
        "${candidate.name} · ${candidate.id} · ${candidate.source}"

    override fun onClose() {
        if (!picking) {
            detailsScroll = contentScroll()
            picking = true
            focusLabel = pickerSelection?.let { candidateLabel(it) } ?: searchLabel()
            rebuild()
        } else super.onClose()
    }

    override fun removed() {
        if (picking) pickerScroll = contentScroll() else detailsScroll = contentScroll()
        super.removed()
    }

    override fun tick() {
        super.tick()
        if (!comparison.isValid()) minecraft.gui.setScreen(null)
    }

    override fun build() {
        require(comparison.isValid()) { "World changed; reopen comparison" }
        check(picking || selected != null) { "Comparison requires a selected snapshot" }
        text("Captured on open")
        text("No equip or inventory changes · reopen to refresh")
        text("Baseline: ${candidateLabel(baseline)}")
        val target = selected
        if (!picking && target != null) {
            text("Compared: ${candidateLabel(target)}")
            controls("Copy summary", "Swap", if (differencesOnly) "Show all facts" else "Differences only") {
                require(comparison.isValid()) { "World changed; reopen comparison" }
                when (it) {
                    0 -> {
                        zone.hory.spotlight.platform.SpotlightClipboard.copy(summary(target).joinToString("\n"))
                        minecraft.gui.setScreen(null)
                        zone.hory.spotlight.platform.notifySpotlight("Summary copied")
                    }
                    1 -> { selected = baseline; baseline = target; rebuild() }
                    2 -> {
                        differencesOnly = !differencesOnly
                        focusLabel = if (differencesOnly) "Show all facts" else "Differences only"
                        rebuild()
                    }
                }
            }
            controls("Choose another item", "Back to picker") { onClose() }
            summary(target).drop(2).forEach { factText(it) }
            return
        }
        text("Choose compared snapshot · ${if (registry) "Registry defaults" else "Inventory"}")
        selected?.let { text("Compared: ${candidateLabel(it)}") }
        controls("Inventory", "Registry defaults") {
            if (registry != (it == 1)) { registry = it == 1; page = 0 }
            rebuild()
        }
        text(if (registry) "Registry defaults: no player modifications" else "Player inventory captured when opened")
        controls(searchLabel(), "Clear", "Back") {
            when (it) {
                0 -> prompt("Search comparison items", query, "Name, item ID or inventory slot") {
                    if (query != it) { query = it; page = 0 }
                    focusLabel = searchLabel()
                }
                1 -> { query = ""; page = 0; focusLabel = searchLabel(); rebuild() }
                2 -> onClose()
            }
        }
        val matches = comparison.candidates.filter { (it.source == "Registry default") == registry && it.matches(query) }
        val pages = ((matches.size + 11) / 12).coerceAtLeast(1)
        page = page.coerceIn(0, pages - 1)
        text("${matches.size} results · page ${page + 1}/$pages")
        controls("Previous", "Next") {
            page = (page + if (it == 0) -1 else 1).coerceIn(0, pages - 1)
            rebuild()
        }
        matches.drop(page * 12).take(12).forEach { candidate ->
            controls(candidateLabel(candidate)) {
                require(comparison.isValid()) { "World changed; reopen comparison" }
                pickerScroll = contentScroll()
                selected = candidate
                pickerSelection = candidate
                picking = false
                focusLabel = "Copy summary"
                rebuild()
            }
        }
        if (matches.isEmpty()) text("No matching items")
    }

    private fun summary(target: ContextTools.Candidate): List<String> = buildList {
        add("Baseline: ${candidateLabel(baseline)}")
        add("Compared: ${candidateLabel(target)}")
        add("Captured on open; default items exclude player modifications.")
        if (!differencesOnly) {
            add("Shared facts")
            addAll(baseline.facts.intersect(target.facts.toSet()).ifEmpty { setOf("None") })
        }
        add("Baseline only / different")
        addAll(baseline.facts.filterNot { it in target.facts }.ifEmpty { listOf("None") })
        add("Compared only / different")
        addAll(target.facts.filterNot { it in baseline.facts }.ifEmpty { listOf("None") })
    }

    private fun factText(value: String) {
        font.split(catalogText(value), 350).forEach { line ->
                    val plain = StringBuilder()
                    line.accept { _, _, codePoint -> plain.appendCodePoint(codePoint); true }
                    text(plain.toString())
                }
    }
}
