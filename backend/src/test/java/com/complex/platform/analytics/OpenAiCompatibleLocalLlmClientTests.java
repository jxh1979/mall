package com.complex.platform.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class OpenAiCompatibleLocalLlmClientTests {

    @Test
    void disabledClientReturnsManualReviewFallbackWithoutNetworkCall() {
        OpenAiCompatibleLocalLlmClient client = new OpenAiCompatibleLocalLlmClient(
                new ObjectMapper(),
                false,
                "http://127.0.0.1:1234/v1",
                "local-model",
                Duration.ofMillis(50)
        );

        LocalLlmSuggestion suggestion = client.suggestQuality("ticket_call", "call_1", "redacted text");

        assertThat(suggestion.modelStatus()).isEqualTo("unavailable");
        assertThat(suggestion.summary()).contains("disabled");
    }

    @Test
    void enabledClientRejectsNonLoopbackBaseUrlWithoutNetworkCall() {
        OpenAiCompatibleLocalLlmClient client = new OpenAiCompatibleLocalLlmClient(
                new ObjectMapper(),
                true,
                "http://192.168.88.113:1234/v1",
                "local-model",
                Duration.ofMillis(50)
        );

        LocalLlmSuggestion suggestion = client.suggestQuality("ticket_call", "call_1", "redacted text");

        assertThat(suggestion.modelStatus()).isEqualTo("failed");
        assertThat(suggestion.summary()).contains("non_loopback_base_url");
    }

    @Test
    void enabledClientRejectsNonHttpLoopbackBaseUrlWithoutNetworkCall() {
        OpenAiCompatibleLocalLlmClient client = new OpenAiCompatibleLocalLlmClient(
                new ObjectMapper(),
                true,
                "ftp://127.0.0.1:1234/v1",
                "local-model",
                Duration.ofMillis(50)
        );

        LocalLlmSuggestion suggestion = client.suggestQuality("ticket_call", "call_1", "redacted text");

        assertThat(suggestion.modelStatus()).isEqualTo("failed");
        assertThat(suggestion.summary()).contains("non_loopback_base_url");
    }

    // 第 888 条 888-R1（PGM:532「P0 可引入本地 AI 大模型做辅助分析判断」；BSM:1634「AI 不可用时，照常由人工填写」）：通用的结构化建议方法。

    private final List<String> received = new CopyOnWriteArrayList<>();
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void suggestJsonReturnsTheFencedJsonAndCapsTheOutput() throws Exception {
        OpenAiCompatibleLocalLlmClient client = client(true, serve(200, "```json\n{\"items\":[{\"no\":1}]}\n```", 0));

        LocalLlmJson answer = client.suggestJson("只返回 JSON", "名称：某某酒");

        assertThat(answer.available()).isTrue();
        assertThat(answer.content().path("items").path(0).path("no").asInt()).isEqualTo(1);
        assertThat(answer.model()).isEqualTo("local-model");
        assertThat(client.available()).isTrue();
        assertThat(received).singleElement().satisfies(body -> assertThat(body).contains("\"max_tokens\":1024", "只返回 JSON", "名称：某某酒"));
    }

    @Test
    void suggestJsonReportsWhyTheModelGaveNothing() throws Exception {
        assertThat(client(true, serve(200, "抱歉，我不确定", 0)).suggestJson("", "x").reason()).isEqualTo("invalid_response");
        server.stop(0);
        assertThat(client(true, serve(500, "{}", 0)).suggestJson("", "x").reason()).isEqualTo("http_500");
        server.stop(0);
        assertThat(client(true, serve(200, "{}", 1500), Duration.ofMillis(500)).suggestJson("", "x").reason()).isEqualTo("timeout");
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        LocalLlmJson refused = client(true, "http://127.0.0.1:" + closed + "/v1").suggestJson("", "x");
        assertThat(refused.reason()).isEqualTo("connect_failed");
        assertThat(refused.available()).isFalse();
    }

    @Test
    void suggestJsonDoesNotCallOutWhenDisabledOrNotLoopback() throws Exception {
        String url = serve(200, "{}", 0);
        OpenAiCompatibleLocalLlmClient disabled = client(false, url);
        assertThat(disabled.suggestJson("", "x").reason()).isEqualTo("disabled");
        assertThat(disabled.available()).isFalse();
        OpenAiCompatibleLocalLlmClient remote = client(true, "http://192.168.88.113:1234/v1");
        assertThat(remote.suggestJson("", "x").reason()).isEqualTo("non_loopback_base_url");
        assertThat(remote.available()).isFalse();
        assertThat(received).isEmpty();
    }

    /** 时限放宽到 10 秒：机器忙时头一次请求可能超过半秒，只有超时那条另给短的。 */
    private OpenAiCompatibleLocalLlmClient client(boolean enabled, String url) {
        return client(enabled, url, Duration.ofSeconds(10));
    }

    private OpenAiCompatibleLocalLlmClient client(boolean enabled, String url, Duration timeout) {
        return new OpenAiCompatibleLocalLlmClient(new ObjectMapper(), enabled, url, "local-model", timeout);
    }

    /** 冒充本机模型：127.0.0.1 随机口，固定回一段正文。 */
    private String serve(int status, String content, long delayMillis) throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/chat/completions", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            byte[] body = new ObjectMapper().writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }
}
