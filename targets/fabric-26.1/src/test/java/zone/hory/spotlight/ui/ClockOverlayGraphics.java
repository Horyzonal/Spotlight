package zone.hory.spotlight.ui;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.joml.Matrix3x2fStack;
import org.joml.Vector2f;

/** noGPU: intercept only the renderer's fill/text boundaries, retaining native pose math. */
public final class ClockOverlayGraphics extends GuiGraphicsExtractor {
    private Matrix3x2fStack testPose;
    public List<Fill> fills;
    public List<Text> texts;
    public record Fill(float left, float top, float right, float bottom) {}
    public record Text(String value, float x, float y) {}
    private ClockOverlayGraphics() { super(null, null, 0, 0); }
    public static ClockOverlayGraphics create() throws Exception {
        ClockOverlayGraphics graphics = ContextHeadlessState.allocate(ClockOverlayGraphics.class);
        graphics.testPose = new Matrix3x2fStack(16);
        graphics.fills = new ArrayList<>();
        graphics.texts = new ArrayList<>();
        return graphics;
    }
    @Override public Matrix3x2fStack pose() { return testPose; }
    @Override public void fill(int left, int top, int right, int bottom, int color) {
        Vector2f a = testPose.transformPosition(left, top, new Vector2f());
        Vector2f b = testPose.transformPosition(right, bottom, new Vector2f());
        fills.add(new Fill(a.x, a.y, b.x, b.y));
    }
    @Override public void text(Font font, String value, int x, int y, int color, boolean shadow) {
        Vector2f point = testPose.transformPosition(x, y, new Vector2f());
        texts.add(new Text(value, point.x, point.y));
    }
}
