package com.example.demo.tool;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code freellm-translate/java/Translate.java}（原 Python 工具 translate.py 的纯 JDK 等价实现）
 * 的功能验证测试。
 *
 * <p>该工具位于 Maven 工程之外（保持单文件、可 {@code javac} 直接编译的分发形态），
 * 因此测试采用两层验证：</p>
 * <ol>
 *   <li><b>方法级</b>：测试内用系统编译器把 Translate.java 编译到临时目录，
 *       通过 {@link URLClassLoader} + 反射调用静态方法
 *       （isChinese / jsonEscape / extractContent / translate）；</li>
 *   <li><b>进程级</b>：以子进程方式运行 CLI，验证 --list、参数校验、
 *       缺 Key 提示与退出码等可观察行为。</li>
 * </ol>
 *
 * <p>网络路径用 JDK 内置 {@link HttpServer} 起本地桩服务验证，全程离线、确定性强。
 * 注意：子进程 stderr 使用平台默认字符集，断言只匹配 ASCII 子串以避免编码干扰。</p>
 */
class FreeLlmTranslateCliTest {

    /** 编译产物目录（@BeforeAll 生成，全部测试共享）。 */
    static Path classesDir;
    /** 加载 Translate（默认包）类的独立类加载器。 */
    static ClassLoader translateLoader;

    @BeforeAll
    static void compileTranslate() throws Exception {
        Path src = Path.of("freellm-translate", "java", "Translate.java");
        if (!Files.exists(src)) {
            src = Path.of("..", "freellm-translate", "java", "Translate.java");
        }
        assumeTrue(Files.exists(src), "找不到 Translate.java 源文件");

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assumeTrue(compiler != null, "需要 JDK 运行测试（javac 不可用）");
        classesDir = Files.createTempDirectory("translate-cli-classes");
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int rc = compiler.run(null, null, errBytes,
                "-encoding", "UTF-8", "-d", classesDir.toString(), src.toString());
        if (rc != 0) {
            fail("Translate.java 编译失败：\n" + errBytes.toString(StandardCharsets.UTF_8));
        }
        translateLoader = new URLClassLoader(new URL[]{classesDir.toUri().toURL()});
    }

    // ==================== 方法级验证（反射） ====================

    /** 反射调用 Translate 的静态方法（默认包 + 包级私有，需 setAccessible）。 */
    private static Object invoke(String method, Class<?>[] paramTypes, Object... args) throws Exception {
        Class<?> cls = Class.forName("Translate", true, translateLoader);
        Method m = cls.getDeclaredMethod(method, paramTypes);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    /** 反射调用并返回业务异常（供“应抛异常”的断言使用）。 */
    private static Throwable invokeForCause(String method, Class<?>[] paramTypes, Object... args) {
        try {
            invoke(method, paramTypes, args);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        } catch (Exception e) {
            return e;
        }
    }

    private static final Class<?>[] STR7 = {
            String.class, String.class, String.class, String.class,
            String.class, String.class, String.class
    };

    @Test
    @DisplayName("isChinese：按 CJK 统一表意文字区段判断方向")
    void isChineseDetectsDirection() throws Exception {
        assertTrue((Boolean) invoke("isChinese", new Class<?>[]{String.class}, "你好世界"));
        assertEquals(Boolean.FALSE, invoke("isChinese", new Class<?>[]{String.class}, "Hello world"));
    }

    @Test
    @DisplayName("jsonEscape：引号/反斜杠/控制字符按 JSON 规范转义")
    void jsonEscapeHandlesSpecialChars() throws Exception {
        assertEquals("a\\\"b\\\\c\\nd\\te",
                invoke("jsonEscape", new Class<?>[]{String.class}, "a\"b\\c\nd\te"));
        // 0x01 等 < 0x20 的字符转成 \\u0001
        assertEquals("\\u0001x", invoke("jsonEscape", new Class<?>[]{String.class}, "\u0001x"));
    }

    @Test
    @DisplayName("extractContent：解析 choices[0].message.content 及转义序列")
    void extractContentParsesEscapes() throws Exception {
        // 原始 JSON 中含反斜杠转义：换行、引号、反斜杠、以及 u 加四位十六进制（城）
        String json = "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                + "\"content\":\"你好\\n世界 \\\"q\\\" \\\\ 中\\u57ce\"}}]}";
        assertEquals("你好\n世界 \"q\" \\ 中城",
                invoke("extractContent", new Class<?>[]{String.class}, json));
    }

    @Test
    @DisplayName("extractContent：缺少 content 字段时抛出可读异常")
    void extractContentRejectsMissingContent() {
        Throwable cause = invokeForCause("extractContent", new Class<?>[]{String.class},
                "{\"choices\":[{\"message\":{\"role\":\"assistant\"}}]}");
        assertTrue(cause instanceof RuntimeException);
        assertTrue(cause.getMessage().contains("content"));
    }

    @Test
    @DisplayName("translate：POST chat/completions，鉴权/模型/指令/文本均按预期组装")
    void translateCallsChatCompletionsAndReturnsContent() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            path.set(ex.getRequestURI().getPath());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = "{\"choices\":[{\"message\":{\"content\":\"你好世界\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (var out = ex.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
            // 1) 无语言参数：英文自动译中文
            String result = (String) invoke("translate", STR7,
                    base, "test-key", "glm-4-flash", "Hello world", null, null, null);
            assertEquals("你好世界", result);
            assertEquals("/v1/chat/completions", path.get(), "baseUrl 末尾斜杠应被规整");
            assertEquals("Bearer test-key", auth.get());
            assertTrue(body.get().contains("\"model\": \"glm-4-flash\""));
            assertTrue(body.get().contains("Translate English to Chinese"));
            assertTrue(body.get().contains("\"content\": \"Hello world\""));

            // 2) 中文输入自动译英文
            invoke("translate", STR7, base, "test-key", "glm-4-flash", "你好", null, null, null);
            assertTrue(body.get().contains("Translate Chinese to English"));

            // 3) --lang 自定义语言对进入 system 指令
            invoke("translate", STR7, base, "test-key", "glm-4-flash", "hi", "english", "japanese", null);
            assertTrue(body.get().contains("from english to japanese"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("translate：HTTP 非 200 时抛出带状态码的异常")
    void translateRejectsNon200() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            byte[] resp = "rate limited".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, resp.length);
            try (var out = ex.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            Throwable cause = invokeForCause("translate", STR7,
                    base, "test-key", "glm-4-flash", "Hello", null, null, null);
            assertTrue(cause instanceof RuntimeException, "应抛 RuntimeException，实际：" + cause);
            assertTrue(cause.getMessage().startsWith("HTTP 500"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("firstNonBlank：Key 多级回退的取值规则")
    void firstNonBlankFallback() throws Exception {
        assertEquals("a", invoke("firstNonBlank",
                new Class<?>[]{String.class, String.class}, "a", "b"));
        assertEquals("b", invoke("firstNonBlank",
                new Class<?>[]{String.class, String.class}, "", "b"));
        assertNull(invoke("firstNonBlank",
                new Class<?>[]{String.class, String.class}, " ", null));
    }

    // ==================== 进程级验证（CLI 行为） ====================

    private record CliResult(int exitCode, String stdout, String stderr) {}

    /** 以子进程运行 Translate CLI 并收集输出。 */
    private static CliResult runCli(String... args) throws Exception {
        String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        List<String> command = Stream.concat(
                Stream.of(Path.of(System.getProperty("java.home"), "bin", exe).toString(),
                        "-cp", classesDir.toString(), "Translate"),
                Arrays.stream(args)).toList();
        Process p = new ProcessBuilder(command).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(90, TimeUnit.SECONDS), "CLI 子进程超时");
        return new CliResult(p.exitValue(), out, err);
    }

    @Test
    @DisplayName("CLI --list：列出全部 6 家免费提供商与默认模型")
    void cliListShowsAllProviders() throws Exception {
        CliResult r = runCli("--list");
        assertEquals(0, r.exitCode());
        for (String expected : new String[]{"zai", "groq", "llm7", "gemini", "openrouter", "mistral",
                "glm-4-flash", "https://open.bigmodel.cn", "https://console.groq.com/keys"}) {
            assertTrue(r.stdout().contains(expected), "--list 输出缺少 " + expected);
        }
    }

    @Test
    @DisplayName("CLI 未知提供商：报错并以退出码 1 结束")
    void cliUnknownProviderFails() throws Exception {
        CliResult r = runCli("hello", "-p", "nosuch");
        assertEquals(1, r.exitCode());
        assertTrue(r.stderr().contains("nosuch"), "错误提示应包含提供商名");
    }

    @Test
    @DisplayName("CLI 缺少待译文本：打印用法并以退出码 1 结束")
    void cliMissingTextPrintsUsage() throws Exception {
        CliResult r = runCli();
        assertEquals(1, r.exitCode());
        assertTrue(r.stderr().contains("java Translate"), "应输出用法说明");
    }

    @Test
    @DisplayName("CLI 未配置 Key：提示注册地址与环境变量名，而非发起请求")
    void cliMissingKeyShowsHint() throws Exception {
        // -k 传空串，等价于未配置；不应有任何网络请求
        CliResult r = runCli("hello", "-p", "groq", "-k", "");
        assertEquals(1, r.exitCode());
        assertTrue(r.stderr().contains("GROQ_API_KEY"));
        assertTrue(r.stderr().contains("https://console.groq.com/keys"));
    }

    @Test
    @DisplayName("CLI 读取文件失败：友好报错而非堆栈")
    void cliMissingFileFailsGracefully() throws Exception {
        CliResult r = runCli("-f", "no_such_file_for_test.txt");
        assertEquals(1, r.exitCode());
        assertTrue(r.stderr().contains("no_such_file_for_test.txt"));
    }
}
