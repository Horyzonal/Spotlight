package zone.hory.spotlight;

public interface GuiGraphicsAccessor {
    int spotlight$mouseX();
    int spotlight$mouseY();
    void spotlight$mouseX(int x);
    void spotlight$mouseY(int y);
    void spotlight$viewport(float scale, int width, int height);
}
