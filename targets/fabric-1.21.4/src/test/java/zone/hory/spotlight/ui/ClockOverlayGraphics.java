package zone.hory.spotlight.ui;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Vector3f;

/** noGPU: intercept only the renderer's fill/text boundaries, retaining native pose math. */
public final class ClockOverlayGraphics extends GuiGraphics {
    private PoseStack testPose;
    public List<Fill> fills;
    public List<Text> texts;
    public record Fill(float left, float top, float right, float bottom) {}
    public record Text(String value, float x, float y) {}
    private ClockOverlayGraphics() { super(null, null); }
    public static ClockOverlayGraphics create() throws Exception {
        ClockOverlayGraphics graphics = ContextHeadlessState.allocate(ClockOverlayGraphics.class);
        graphics.testPose = new PoseStack();
        graphics.fills = new ArrayList<>();
        graphics.texts = new ArrayList<>();
        return graphics;
    }
    @Override public PoseStack pose() { return testPose; }
    @Override public void fill(int left, int top, int right, int bottom, int color) {
        Vector3f a = testPose.last().pose().transformPosition(left, top, 0, new Vector3f());
        Vector3f b = testPose.last().pose().transformPosition(right, bottom, 0, new Vector3f());
        fills.add(new Fill(a.x, a.y, b.x, b.y));
    }
    @Override public int drawString(Font font, String value, int x, int y, int color, boolean shadow) {
        Vector3f point = testPose.last().pose().transformPosition(x, y, 0, new Vector3f());
        texts.add(new Text(value, point.x, point.y));
        return 0;
    }
}
