package zone.hory.spotlight.ui;

import java.lang.reflect.Field;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.joml.Matrix3x2fStack;
import sun.misc.Unsafe;

/** Native pose stack; drawing boundaries recorded, never submitted to a GPU. */
public final class RecordingGraphics extends GuiGraphicsExtractor {
    private Matrix3x2fStack testPose;
    public int clipDepth, maxClipDepth, outlines, tooltips;

    private RecordingGraphics() { super(null, null, 0, 0); }

    public static RecordingGraphics create() throws ReflectiveOperationException {
        Field access = Unsafe.class.getDeclaredField("theUnsafe");
        access.setAccessible(true);
        RecordingGraphics graphics = (RecordingGraphics) ((Unsafe) access.get(null)).allocateInstance(RecordingGraphics.class);
        graphics.testPose = new Matrix3x2fStack(16);
        return graphics;
    }

    @Override public Matrix3x2fStack pose() { return testPose; }
    @Override public void enableScissor(int left, int top, int right, int bottom) {
        if (right < left || bottom < top) throw new AssertionError("Inverted scissor");
        maxClipDepth = Math.max(maxClipDepth, ++clipDepth);
    }
    @Override public void disableScissor() {
        if (clipDepth <= 0) throw new AssertionError("Scissor underflow");
        clipDepth--;
    }
    @Override public void outline(int x, int y, int width, int height, int color) { outlines++; }
    @Override public void setTooltipForNextFrame(net.minecraft.client.gui.Font font, net.minecraft.network.chat.Component text, int x, int y) { tooltips++; }
    @Override public void setTooltipForNextFrame(net.minecraft.client.gui.Font font, net.minecraft.world.item.ItemStack stack, int x, int y) { tooltips++; }
}
