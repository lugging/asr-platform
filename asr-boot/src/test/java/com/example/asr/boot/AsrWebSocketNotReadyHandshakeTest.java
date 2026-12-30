package com.example.asr.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Verifies API.md section 1 & 9 behavior when the model is not ready (`fail-fast-on-startup=false`
 * with a non-existent bundle directory):
 * - `/health` and `/stats` return HTTP 503
 * - `/status` returns HTTP 200 with `ready=false`, `status="error"` and `error` message
 * - WebSocket upgrade handshake on `/v1/asr/stream` is refused with HTTP 503
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AsrWebSocketNotReadyHandshakeTest {

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    @DynamicPropertySource
    static void registerUnreadyProperties(DynamicPropertyRegistry registry) {
        registry.add("asr.model.name", () -> "paraformer-zh");
        registry.add("asr.model.version", () -> "9.9.9");
        registry.add("asr.model.directory", () -> "/tmp/non-existent-asr-bundle-dir-99999");
        registry.add("asr.model.fail-fast-on-startup", () -> "false");
    }

    @Test
    void rejectsWebSocketHandshakeWithHttp503AndReportsNotReadyHttpEndpoints() throws Exception {
        HttpResponse<String> healthResp = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(healthResp.statusCode()).isEqualTo(503);

        HttpResponse<String> statsResp = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/stats")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(statsResp.statusCode()).isEqualTo(503);

        HttpResponse<String> statusResp = httpClient.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/status")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(statusResp.statusCode()).isEqualTo(200);
        JsonNode statusJson = mapper.readTree(statusResp.body());
        assertThat(statusJson.get("ready").asBoolean()).isFalse();
        assertThat(statusJson.get("status").asText()).isEqualTo("error");
        assertThat(statusJson.get("workers")).isEmpty();
        assertThat(statusJson.has("error")).isTrue();

        assertThatThrownBy(() -> httpClient.newWebSocketBuilder()
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + port + "/v1/asr/stream"),
                                new WebSocket.Listener() {})
                        .get())
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(WebSocketHandshakeException.class)
                .satisfies(ex -> {
                    WebSocketHandshakeException hs = (WebSocketHandshakeException) ex.getCause();
                    assertThat(hs.getResponse().statusCode()).isEqualTo(503);
                });
    }
}
