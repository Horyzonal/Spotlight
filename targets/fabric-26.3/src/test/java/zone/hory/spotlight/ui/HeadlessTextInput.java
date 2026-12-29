package zone.hory.spotlight.ui;

/** IME callbacks only; no native window exists in this fixture. */
public final class HeadlessTextInput extends com.mojang.blaze3d.platform.TextInputManager {
    public HeadlessTextInput() { super(null); }
    @Override public void onTextInputFocusChange(Object owner, boolean focused) {}
    @Override public void setTextInputArea(int x, int y, int width, int height) {}
}
