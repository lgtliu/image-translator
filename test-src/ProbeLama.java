import ai.onnxruntime.*;
import java.nio.FloatBuffer;
import java.util.*;

/** 探测 LaMa 输入输出数值范围：造一张纯色图 + 中央 mask，观察输出。 */
public class ProbeLama {
    public static void main(String[] args) throws Exception {
        int h = 128, w = 128;
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (OrtSession session = env.createSession(args[0], new OrtSession.SessionOptions())) {
            // 构造 image: [1,3,128,128]，全 0.5（若模型期望 0-1 则是中灰；若期望 0-255 则接近黑）
            float[] image = new float[3 * h * w];
            Arrays.fill(image, 0.5f);
            // 构造 mask: [1,1,128,128]，中央 32x32 置 1，其余 0
            float[] mask = new float[h * w];
            for (int y = 48; y < 80; y++) {
                for (int x = 48; x < 80; x++) mask[y * w + x] = 1f;
            }
            long[] imgShape = {1, 3, h, w};
            long[] maskShape = {1, 1, h, w};
            try (OnnxTensor imgT = OnnxTensor.createTensor(env, FloatBuffer.wrap(image), imgShape);
                 OnnxTensor maskT = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask), maskShape)) {
                Map<String, OnnxTensorLike> inputs = new HashMap<>();
                inputs.put("image", imgT);
                inputs.put("mask", maskT);
                long t0 = System.currentTimeMillis();
                try (OrtSession.Result result = session.run(inputs)) {
                    float[][][][] out = (float[][][][]) result.get(0).getValue();
                    System.out.println("infer ms=" + (System.currentTimeMillis() - t0));
                    System.out.println("out dims=" + out.length + "," + out[0].length + ","
                            + out[0][0].length + "," + out[0][0][0].length);
                    float mn = Float.MAX_VALUE, mx = -Float.MAX_VALUE;
                    for (float[][] ch : out[0]) for (float[] row : ch) for (float v : row) {
                        if (v < mn) mn = v; if (v > mx) mx = v;
                    }
                    System.out.printf("min=%.3f max=%.3f%n", mn, mx);
                    System.out.printf("center px (r,g,b)=(%.3f,%.3f,%.3f)%n",
                            out[0][0][64][64], out[0][1][64][64], out[0][2][64][64]);
                    System.out.printf("corner px (r,g,b)=(%.3f,%.3f,%.3f)%n",
                            out[0][0][0][0], out[0][1][0][0], out[0][2][0][0]);
                }
            }
        }
    }
}
