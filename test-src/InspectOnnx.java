import ai.onnxruntime.*;
import java.util.Map;

/** 打印 ONNX 模型的输入输出规格，用于确认 LaMa 的张量接口。 */
public class InspectOnnx {
    public static void main(String[] args) throws Exception {
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        try (OrtSession session = env.createSession(args[0], new OrtSession.SessionOptions())) {
            System.out.println("=== INPUTS ===");
            for (Map.Entry<String, NodeInfo> e : session.getInputInfo().entrySet()) {
                TensorInfo ti = (TensorInfo) e.getValue().getInfo();
                System.out.printf("name=%s info=%s%n", e.getKey(), ti.toString());
            }
            System.out.println("=== OUTPUTS ===");
            for (Map.Entry<String, NodeInfo> e : session.getOutputInfo().entrySet()) {
                TensorInfo ti = (TensorInfo) e.getValue().getInfo();
                System.out.printf("name=%s info=%s%n", e.getKey(), ti.toString());
            }
        }
    }
}
