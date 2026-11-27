import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Translate.java — 基于免费 LLM API 的命令行翻译工具（纯 JDK，无第三方依赖）
 * 数据源目录: https://github.com/open-free-llm-api/awesome-freellm-apis
 *
 * 编译: javac Translate.java
 * 用法:
 *   java Translate "Hello, world!"                  # 英->中 (自动检测方向)
 *   java Translate "你好世界" -t en                  # 中->英
 *   java Translate -f article.txt -o out.txt        # 翻译整个文件
 *   java Translate "Hello" --lang "英语 -> 日语"     # 自定义语言对
 *   java Translate --list                           # 列出支持的免费提供商
 *
 * 配置 Key（优先级: 命令行 -k > 提供商专属环境变量 > 通用 FREE_LLM_API_KEY）:
 *   set ZAI_API_KEY=你的Key     (Windows)
 *   export ZAI_API_KEY=你的Key  (Linux/macOS)
 *   set FREE_LLM_API_KEY=你的Key (通用兜底，未设置提供商专属 Key 时对任意提供商生效)
 */
public class Translate {

    /** 免费 LLM API 预设（均无需信用卡） */
    record Provider(String baseUrl, String defaultModel, String keyEnv, String getKeyUrl, String note) {}

    static final Map<String, Provider> PROVIDERS = new LinkedHashMap<>();
    static {
        PROVIDERS.put("zai", new Provider(
                "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash",
                "ZAI_API_KEY", "https://open.bigmodel.cn", "智谱 glm-4-flash 长期免费"));
        PROVIDERS.put("groq", new Provider(
                "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile",
                "GROQ_API_KEY", "https://console.groq.com/keys", "免费层 30 RPM / 14400 RPD"));
        PROVIDERS.put("llm7", new Provider(
                "https://api.llm7.io/v1", "glm-5.3-flash",
                "LLM7_API_KEY", "https://token.llm7.io", "1M 上下文, 60 RPM"));
        PROVIDERS.put("gemini", new Provider(
                "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash",
                "GEMINI_API_KEY", "https://aistudio.google.com/apikey", "Google 免费层"));
        PROVIDERS.put("openrouter", new Provider(
                "https://openrouter.ai/api/v1", "google/gemini-2.0-flash-exp:free",
                "OPENROUTER_API_KEY", "https://openrouter.ai/keys", "带 :free 后缀的模型免费"));
        PROVIDERS.put("mistral", new Provider(
                "https://api.mistral.ai/v1", "mistral-small-latest",
                "MISTRAL_API_KEY", "https://console.mistral.ai", "免费层需勾选 Beta plan"));
    }

    static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public static void main(String[] args) {
        // Windows 控制台 UTF-8 输出
        System.setOut(new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8));

        String text = null, file = null, target = null, source = null, langPair = null;
        String providerName = "zai", model = null, output = null, keyArg = null;
        boolean list = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-f", "--file" -> file = args[++i];
                case "-t", "--target" -> target = args[++i];
                case "-s", "--source" -> source = args[++i];
                case "--lang" -> langPair = args[++i];
                case "-p", "--provider" -> providerName = args[++i];
                case "-m", "--model" -> model = args[++i];
                case "-o", "--output" -> output = args[++i];
                case "-k", "--key" -> keyArg = args[++i];
                case "-l", "--list" -> list = true;
                default -> text = args[i];
            }
        }

        if (list) {
            System.out.println("可用免费提供商 (-p 参数):");
            PROVIDERS.forEach((name, p) -> {
                System.out.printf("  %-11s 模型: %s%n", name, p.defaultModel());
                System.out.printf("  %-11s Key: %s  (%s)%n", "", p.getKeyUrl(), p.note());
            });
            return;
        }

        try {
            if (file != null) {
                text = Files.readString(Path.of(file), StandardCharsets.UTF_8).trim();
            } else if (text != null && Files.isRegularFile(Path.of(text))) {
                text = Files.readString(Path.of(text), StandardCharsets.UTF_8).trim();
            }
        } catch (IOException e) {
            System.err.println("读取文件失败: " + file + " -> " + e.getMessage());
            System.exit(1);
            return;
        }
        if (text == null || text.isBlank()) {
            System.err.println("用法: java Translate <文本> | -f <文件> [--lang \"源 -> 目标\"] [-p 提供商] [-o 输出文件]");
            System.exit(1);
        }

        Provider p = PROVIDERS.get(providerName);
        if (p == null) {
            System.err.println("未知提供商: " + providerName + "（用 --list 查看）");
            System.exit(1);
        }
        // Key 的多级回退：命令行 -k > 提供商专属环境变量（如 ZAI_API_KEY）> 通用 FREE_LLM_API_KEY
        String apiKey = keyArg != null ? keyArg
                : firstNonBlank(System.getenv(p.keyEnv()), System.getenv("FREE_LLM_API_KEY"));
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("[提示] " + providerName + " 尚未配置 API Key:");
            System.err.println("  1. 到 " + p.getKeyUrl() + " 注册并获取（免费，无需信用卡）");
            System.err.println("  2. 设置环境变量 " + p.keyEnv() + "=你的Key，或用 -k 传入");
            System.exit(1);
        }

        String baseUrl = env("FREE_LLM_BASE_URL", p.baseUrl());
        String useModel = model != null ? model : env("FREE_LLM_MODEL", p.defaultModel());

        // 网络调用是唯一易失败的环节：统一转成简洁的错误提示，避免向用户暴露堆栈
        String result;
        try {
            result = translate(baseUrl, apiKey, useModel, text, source, target, langPair);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("翻译被中断: " + e.getMessage());
            System.exit(1);
            return;
        } catch (Exception e) {
            System.err.println("翻译失败: " + e.getMessage());
            System.exit(1);
            return;
        }

        if (output != null) {
            try {
                Files.writeString(Path.of(output), result + System.lineSeparator(), StandardCharsets.UTF_8);
                System.out.println("[完成] 已写入 " + output);
            } catch (IOException e) {
                System.err.println("写入输出文件失败: " + output + " -> " + e.getMessage());
                System.exit(1);
                return;
            }
        } else {
            System.out.println(result);
        }
    }

    /** 调用 OpenAI 兼容 chat/completions 接口完成翻译 */
    static String translate(String baseUrl, String apiKey, String model,
                            String text, String source, String target, String langPair) throws IOException, InterruptedException {
        String instruction;
        if (langPair != null) {
            instruction = "You are a professional translation engine. Translate the user's text from "
                    + langPair + ". Output ONLY the translated text.";
        } else if (source != null || target != null) {
            String src = source != null ? source : "auto-detected language";
            String tgt = target != null ? target : (isChinese(text) ? "Chinese" : "English");
            instruction = "You are a professional translation engine. Translate the user's text from "
                    + src + " to " + tgt + ". Output ONLY the translated text.";
        } else {
            instruction = isChinese(text)
                    ? "Translate Chinese to English. Output ONLY the translation."
                    : "Translate English to Chinese. Output ONLY the translation.";
        }

        String body = """
                {
                  "model": "%s",
                  "temperature": 0.2,
                  "messages": [
                    {"role": "system", "content": "%s"},
                    {"role": "user", "content": %s}
                  ]
                }
                """.formatted(model, jsonEscape(instruction), jsonEncode(text));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.replaceAll("/+$", "") + "/chat/completions"))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new RuntimeException("HTTP " + resp.statusCode() + ": "
                    + resp.body().substring(0, Math.min(500, resp.body().length())));
        }
        return extractContent(resp.body());
    }

    /** 从响应 JSON 中提取 choices[0].message.content（轻量解析，无第三方依赖） */
    static String extractContent(String json) {
        String marker = "\"content\":\"";
        int msgIdx = json.indexOf("\"message\"");
        int start = json.indexOf(marker, msgIdx >= 0 ? msgIdx : 0);
        if (start < 0) throw new RuntimeException("响应中未找到 content 字段: "
                + json.substring(0, Math.min(300, json.length())));
        start += marker.length();
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case 'n' -> sb.append('\n');
                    case 't' -> sb.append('\t');
                    case 'r' -> sb.append('\r');
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'u' -> {
                        sb.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                        i += 4;
                    }
                    default -> sb.append(n);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String jsonEncode(String s) { return "\"" + jsonEscape(s) + "\""; }

    static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    static boolean isChinese(String text) {
        return text.codePoints().anyMatch(cp -> cp >= 0x4E00 && cp <= 0x9FFF);
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? def : v;
    }

    /** 返回第一个非空字符串（全为空时返回 null），用于 Key 的多级回退 */
    static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }
}
