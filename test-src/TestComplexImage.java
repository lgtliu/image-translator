import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** 生成复杂背景（渐变+网格图案）的测试图，用于验证 LaMa 修复分支。 */
public class TestComplexImage {
    public static void main(String[] args) throws Exception {
        int w = 900, h = 300;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        // 渐变背景
        g.setPaint(new GradientPaint(0, 0, new Color(30, 60, 120), w, h, new Color(180, 120, 90)));
        g.fillRect(0, 0, w, h);
        // 网格纹理，制造复杂背景
        g.setColor(new Color(255, 255, 255, 60));
        for (int x = 0; x < w; x += 40) g.drawLine(x, 0, x, h);
        for (int y = 0; y < h; y += 40) g.drawLine(0, y, w, y);
        // 白字
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font("Arial", Font.BOLD, 40));
        g.setColor(Color.WHITE);
        g.drawString("WELCOME", 60, 90);
        g.drawString("NO PARKING", 60, 200);
        g.dispose();
        ImageIO.write(img, "png", new File(args[0]));
        System.out.println(args[0]);
    }
}
