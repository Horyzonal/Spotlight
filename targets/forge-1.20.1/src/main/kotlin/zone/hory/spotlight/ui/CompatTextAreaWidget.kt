package zone.hory.spotlight.ui

import net.minecraft.client.gui.components.AbstractScrollWidget
import net.minecraft.network.chat.Component

internal abstract class CompatTextAreaWidget(x: Int, y: Int, width: Int, height: Int, label: Component) :
    AbstractScrollWidget(x, y, width, height, label) {
    protected val innerLeft get() = x + innerPadding()
    protected val innerTop get() = y + innerPadding()
    public override fun scrollAmount() = super.scrollAmount()
    public override fun setScrollAmount(amount: Double) = super.setScrollAmount(amount)
}

internal class CompatMultiLineEditBox(font: net.minecraft.client.gui.Font, x: Int, y: Int, width: Int, height: Int, hint: Component, label: Component) :
    net.minecraft.client.gui.components.MultiLineEditBox(font, x, y, width, height, hint, label) {
    public override fun scrollAmount() = super.scrollAmount()
    public override fun setScrollAmount(amount: Double) = super.setScrollAmount(amount)
}
