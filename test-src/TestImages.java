import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/** 生成测试用图片：一张英文、一张中文。 */
public class TestImages {
    public static void main(String[] args) throws Exception {
        String dir = args[0];

        BufferedImage en = new BufferedImage(900, 420, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = en.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, en.getWidth(), en.getHeight());
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font("Arial", Font.BOLD, 38));
        g.setColor(Color.BLACK);
        g.drawString("WELCOME", 60, 60);
        g.drawString("EXIT", 60, 170);
        g.drawString("NO PARKING", 60, 280);
        g.setFont(new Font("Arial", Font.PLAIN, 24));
        g.drawString("Please wait - Loading", 60, 370);
        g.dispose();
        ImageIO.write(en, "png", new File(dir, "test-image.png"));

        BufferedImage zh = new BufferedImage(900, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = zh.createGraphics();
        g2.setColor(Color.WHITE);
        g2.fillRect(0, 0, zh.getWidth(), zh.getHeight());
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setFont(new Font("Microsoft YaHei", Font.BOLD, 40));
        g2.setColor(Color.BLACK);
        g2.drawString("欢迎使用图片翻译", 60, 80);
        g2.drawString("出口 EXIT", 60, 160);
        g2.setFont(new Font("Microsoft YaHei", Font.PLAIN, 26));
        g2.drawString("禁止停车", 60, 240);
        g2.dispose();
        ImageIO.write(zh, "png", new File(dir, "test-chinese.png"));
        System.out.println("generated in " + dir);
    }
}
