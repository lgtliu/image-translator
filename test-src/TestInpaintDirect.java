import ai.onnxruntime.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.FloatBuffer;
import java.util.*;
import javax.imageio.ImageIO;

/** 直接测试 LaMa inpaint：跳过所有业务层，看模型原始输出。 */
public class TestInpaintDirect {
    public static void main(String[] args) throws Exception {
        BufferedImage src = ImageIO.read(new File(args[0]));
        int w = src.getWidth(), h = src.getHeight();
        int rw = (w / 8) * 8, rh = (h / 8) * 8;
        float scale = Math.min((float) rw / w, (float) rh / h);

        BufferedImage scaled = new BufferedImage(rw, rh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, rw, rh, null);
        g.dispose();

        float[] image = new float[3 * rh * rw];
        int idx = 0;
        for (int c = 0; c < 3; c++) for (int y = 0; y < rh; y++) for (int x = 0; x < rw; x++) {
            int rgb = scaled.getRGB(x, y);
            int v = c == 0 ? (rgb >> 16) & 0xFF : c == 1 ? (rgb >> 8) & 0xFF : rgb & 0xFF;
            image[idx++] = v / 255f;
        }

        // 整块 mask 覆盖文字区域（WELCOME 和 NO PARKING 大致位置）
        float[] mask = new float[rh * rw];
        for (Rectangle box : java.util.List.of(new Rectangle(50, 40, 250, 60), new Rectangle(50, 150, 300, 60))) {
            int x0 = (int) (box.x * scale), y0 = (int) (box.y * scale);
            int x1 = (int) ((box.x + box.width) * scale), y1 = (int) ((box.y + box.height) * scale);
            for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) mask[y * rw + x] = 1f;
        }

        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (OrtSession session = env.createSession(args[1], new OrtSession.SessionOptions())) {
            try (OnnxTensor it = OnnxTensor.createTensor(env, FloatBuffer.wrap(image), new long[]{1,3,rh,rw});
                 OnnxTensor mt = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), new long[]{1,1,rh,rw})) {
                Map<String, OnnxTensorLike> inputs = new HashMap<>();
                inputs.put("image", it); inputs.put("mask", mt);
                long t0 = System.currentTimeMillis();
                try (OrtSession.Result r = session.run(inputs)) {
                    float[][][][] out = (float[][][][]) r.get(0).getValue();
                    System.out.println("infer ms=" + (System.currentTimeMillis() - t0));
                    BufferedImage result = new BufferedImage(rw, rh, BufferedImage.TYPE_INT_RGB);
                    for (int y = 0; y < rh; y++) for (int x = 0; x < rw; x++) {
                        int rr = Math.round(out[0][0][y][x] * 255);
                        int gg = Math.round(out[0][1][y][x] * 255);
                        int bb = Math.round(out[0][2][y][x] * 255);
                        result.setRGB(x, y, new Color(clamp(rr),clamp(gg),clamp(bb)).getRGB());
                    }
                    ImageIO.write(result, "png", new File(args[2]));
                    System.out.println("saved " + args[2]);
                }
            }
        }
    }
    static int clamp(int v) { return Math.max(0, Math.min(255, v)); }
}
