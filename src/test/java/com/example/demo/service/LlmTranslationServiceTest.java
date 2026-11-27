package com.example.demo.service;

import com.example.demo.config.TranslationProperties;
import com.example.demo.model.TranslationOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 大模型翻译服务测试：解析健壮性、双预算分批、预处理跳过、重试拆批、
 * 跨批术语一致性与 lenient 部分失败，全部用本地桩服务离线验证。
 */
class LlmTranslationServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 本地桩返回：HTTP 状态码 + choices[0].message.content 原文。 */
    private record StubResponse(int status, String content) {
    }

    /** 内嵌 HTTP 桩，记录每次请求体，按请求序号返回预设响应。 */
    private static class Stub implements AutoCloseable {
        final HttpServer server;
        final List<String> bodies = new ArrayList<>();
        final AtomicInteger count = new AtomicInteger();

        Stub(Function<Integer, StubResponse> responder) throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (bodies) {
                    bodies.add(body);
                }
                StubResponse response = responder.apply(count.getAndIncrement());
                String json = "{\"choices\":[{\"message\":{\"content\":"
                        + quote(response.content()) + "}}]}";
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(response.status(), bytes.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        int requestCount() {
            return count.get();
        }

        List<String> bodies() {
            synchronized (bodies) {
                return List.copyOf(bodies);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }

        /** 把字符串按 JSON 规则转义后加引号（桩响应只含引号/反斜杠/换行）。 */
        private static String quote(String value) {
            return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", "\\n").replace("\r", "\\r") + "\"";
        }
    }

    private static LlmTranslationService service(String baseUrl) {
        TranslationProperties properties = new TranslationProperties();
        properties.setCloudEnabled(true);
        properties.setCloudApiKey("test-key");
        properties.setCloudBaseUrl(baseUrl);
        properties.setCloudModel("glm-4-flash");
        properties.setTimeoutSeconds(10);
        return new LlmTranslationService(properties, MAPPER);
    }

    private static String messageContent(String requestBody, int index) throws Exception {
        JsonNode root = MAPPER.readTree(requestBody);
        return root.path("messages").path(index).path("content").asText("");
    }

    private static String arr(String... items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.length; i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(items[i]).append('"');
        }
        return sb.append(']').toString();
    }

    @Test
    @DisplayName("parseArray：代码围栏、对象包裹、说明文字三种脏输出都能解析")
    void parseArrayTolerantFormats() {
        LlmTranslationService svc = service("http://unused");
        List<String> sources = List.of("a", "b");

        assertEquals(List.of("你好", "世界"),
                svc.parseArray("```json\n[\"你好\",\"世界\"]\n```", sources, "zh-CN"));
        assertEquals(List.of("你好", "世界"),
                svc.parseArray("好的，翻译如下：{\"translations\":[\"你好\",\"世界\"]}", sources, "zh-CN"));
        assertEquals(List.of("你好", "世界"),
                svc.parseArray("[\"**你好**\",\"Translation: 世界\"]", sources, "zh-CN"));
    }

    @Test
    @DisplayName("parseArray：条数不符与非法 JSON 抛异常，防止译文错位")
    void parseArrayRejectsMismatch() {
        LlmTranslationService svc = service("http://unused");
        assertThrows(RuntimeException.class,
                () -> svc.parseArray("[\"只有一个\"]", List.of("a", "b"), "zh-CN"));
        assertThrows(RuntimeException.class,
                () -> svc.parseArray("not json at all", List.of("a"), "zh-CN"));
    }

    @Test
    @DisplayName("parseArray：解析阶段即做术语兜底（旧译法白象交换被纠正）")
    void parseArrayAppliesGlossary() {
        LlmTranslationService svc = service("http://unused");
        assertEquals(List.of("白象礼物交换"),
                svc.parseArray("[\"白象交换\"]", List.of("White Elephant"), "zh-CN"));
    }

    @Test
    @DisplayName("splitBatches：行数上限与字符预算同时生效，超长行独占一批")
    void splitBatches() {
        List<String> twenty = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            twenty.add("a");
        }
        List<List<String>> batches = LlmTranslationService.splitBatches(twenty);
        assertEquals(3, batches.size());
        assertEquals(8, batches.get(0).size());
        assertEquals(8, batches.get(1).size());
        assertEquals(4, batches.get(2).size());

        List<List<String>> longBatches =
                LlmTranslationService.splitBatches(List.of("x".repeat(700), "short"));
        assertEquals(2, longBatches.size(), "超长行应独占一批，不与短行混合");
        assertEquals(700, longBatches.get(0).get(0).length());
    }

    @Test
    @DisplayName("translateCloud：预处理后送模型，纯符号与已中文行按原索引回填")
    void preprocessAndSkipUntranslatable() throws Exception {
        try (Stub stub = new Stub(i -> new StubResponse(200, arr("欢迎")))) {
            TranslationOutcome outcome = service(stub.baseUrl()).translateCloud(
                    List.of("  Ｗｅｌｃｏｍｅ  ", "123", "你好"), "eng", "zh-CN");

            assertEquals(List.of("欢迎", "123", "你好"), outcome.translations());
            assertEquals(1, stub.requestCount(), "只有 Welcome 需要送模型");
            assertEquals("[\"Welcome\"]", messageContent(stub.bodies().get(0), 1),
                    "模型收到的应是清洗后的文本");
        }
    }

    @Test
    @DisplayName("translateCloud：条数不符先整批重试，再对半拆批，最终逐条对齐")
    void retryThenSplitOnCountMismatch() throws Exception {
        try (Stub stub = new Stub(i -> i < 2
                ? new StubResponse(200, arr("合并译文"))
                : new StubResponse(200, arr(i == 2 ? "你好" : "世界")))) {

            TranslationOutcome outcome = service(stub.baseUrl())
                    .translateCloud(List.of("Hello", "World"), "eng", "zh-CN");

            assertEquals(List.of("你好", "世界"), outcome.translations());
            assertEquals(4, stub.requestCount(), "2 次整批重试 + 2 次单条拆批");
        }
    }

    @Test
    @DisplayName("translateCloud：HTTP 错误在严格模式下直接抛出")
    void strictModePropagatesHttpError() throws Exception {
        try (Stub stub = new Stub(i -> new StubResponse(500, "rate limited"))) {
            assertThrows(Exception.class, () -> service(stub.baseUrl())
                    .translateCloud(List.of("Hello"), "eng", "zh-CN"));
        }
    }

    @Test
    @DisplayName("translateCloudLenient：单批失败只置空该批，其余批次译文保留")
    void lenientKeepsSuccessfulBatches() throws Exception {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            texts.add("line" + i);
        }
        try (Stub stub = new Stub(i -> i == 0
                ? new StubResponse(500, "server error")
                : new StubResponse(200, arr("译文八", "译文九")))) {

            List<String> result = service(stub.baseUrl())
                    .translateCloudLenient(texts, "eng", "zh-CN");

            assertEquals(10, result.size());
            for (int i = 0; i < 8; i++) {
                assertNull(result.get(i), "第 " + i + " 行应留给上层兜底");
            }
            assertEquals("译文八", result.get(8));
            assertEquals("译文九", result.get(9));
        }
    }

    @Test
    @DisplayName("C 类：空译文行触发单行重试，重试成功则覆盖原空值")
    void blankItemRetriedIndividually() throws Exception {
        List<String> texts = List.of("Secret Santa", "Predictable");
        // 第一批：Secret Santa 返回空串（finish 的术语兜底对空串不生效）；
        // 单行重试返回正常译文
        try (Stub stub = new Stub(i -> i == 0
                ? new StubResponse(200, arr("", "可预测的"))
                : new StubResponse(200, arr("匿名互赠")))) {

            List<String> result = service(stub.baseUrl())
                    .translateCloud(texts, "eng", "zh-CN").translations();

            assertEquals(2, result.size());
            assertEquals("匿名互赠", result.get(0), "空译文应被单行重试结果覆盖");
            assertEquals("可预测的", result.get(1));
            assertEquals(2, stub.requestCount(), "只应额外发起 1 次单行重试");
        }
    }

    @Test
    @DisplayName("C 类：非术语表词条原样吐回（未翻译）时同样触发单行重试")
    void untranslatedItemRetriedIndividually() throws Exception {
        List<String> texts = List.of("Flux Blorp Kit");
        try (Stub stub = new Stub(i -> i == 0
                ? new StubResponse(200, arr("Flux Blorp Kit"))
                : new StubResponse(200, arr("炫光套件")))) {

            List<String> result = service(stub.baseUrl())
                    .translateCloud(texts, "eng", "zh-CN").translations();

            assertEquals(List.of("炫光套件"), result, "原样吐回的行应被单行重试覆盖");
            assertEquals(2, stub.requestCount());
        }
    }

    @Test
    @DisplayName("跨批一致性：前批确立的术语译法进入后批 system 提示")
    void consistencyHintsAddedToLaterBatch() throws Exception {
        List<String> texts = new ArrayList<>();
        texts.add("White Elephant");
        for (int i = 1; i <= 8; i++) {
            texts.add("body" + i);
        }
        texts.add("White Elephant");

        try (Stub stub = new Stub(i -> {
            if (i == 0) {
                String[] out = new String[8];
                out[0] = "白象礼物交换";
                for (int k = 1; k < 8; k++) {
                    out[k] = "正文" + k;
                }
                return new StubResponse(200, arr(out));
            }
            return new StubResponse(200, arr("正文8", "白象礼物交换"));
        })) {
            TranslationOutcome outcome = service(stub.baseUrl())
                    .translateCloud(texts, "eng", "zh-CN");

            assertEquals(10, outcome.translations().size());
            assertEquals(2, stub.requestCount());
            String secondSystem = messageContent(stub.bodies().get(1), 0);
            assertTrue(secondSystem.contains("(11)"), "后批应携带一致性规则：" + secondSystem);
            assertTrue(secondSystem.contains("白象礼物交换"), "后批应沿用前批译法：" + secondSystem);
        }
    }

    @Test
    @DisplayName("system 提示：数字/专名保留、禁止引号前缀等规则均下发")
    void systemPromptIncludesQualityRules() throws Exception {
        try (Stub stub = new Stub(i -> new StubResponse(200, arr("你好")))) {
            service(stub.baseUrl()).translateCloud(List.of("Hello"), "eng", "zh-CN");
            String system = messageContent(stub.bodies().get(0), 0);
            assertTrue(system.contains("brand names"));
            assertTrue(system.contains("never add prefixes"));
            assertTrue(system.contains("no linguistic content"));
            assertNotNull(system);
        }
    }
}
