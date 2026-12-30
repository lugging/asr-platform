package com.example.asr.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.asr.client.AsrStreamClientCodec;
import com.example.asr.client.AsrStreamClientConfig;
import com.example.asr.client.AsrStreamClientConfig.AuthMode;
import com.example.asr.client.AsrStreamClientListener;
import com.example.asr.client.AsrWebSocketClient;
import com.example.asr.client.ClientTranscriptResult;
import com.example.asr.core.stream.StreamEvent;
import com.example.asr.core.stream.StreamProtocolException;
import com.example.asr.core.stream.StreamSampleFormat;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end live tests verifying full WebSocket protocol compliance with API.md:
 * - `/health`, `/status`, `/stats` HTTP endpoints
 * - Bearer header & `?token=` query authentication (`unauthorized` + 1008)
 * - Max concurrency limit (`server_busy` + 1013) & immediate slot release on abrupt disconnect
 * - Main `/v1/asr/stream` (`ready` -> `partial` -> `final` -> `complete` -> 1000)
 * - Official `/` compat endpoint (`float32`, no `ready`, trailing `Done!` -> 1000)
 * - `config` frame validation (`bad_config` / `bad_message` + 1003), 8kHz resampling, `float32` mode
 * - Odd-byte chunk carry-over & half-sample at `Done` (`decode_error` + 1011)
 * - Empty text heartbeat frames (`""`), Ping/Pong keepalive & silence segmentation (`segment 0, 1`)
 * - Oversized frame rejection (`1009` without JSON error)
 * - `AsrWebSocketClient` SDK automatic exponential-backoff reconnection & fail-fast on 1008/1003
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AsrWebSocketLiveTest {

    private static final String TEST_TOKEN = "secret-test-token-2026";
    private static final int MAX_MESSAGE_SIZE = 16384;

    @TempDir
    static Path modelRootDir;

    @LocalServerPort
    private int port;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void prepareModelBundle() throws IOException {
        Path v1Dir = modelRootDir.resolve("1.0.0");
        Files.createDirectories(v1Dir);
        Files.write(v1Dir.resolve("model.onnx"), buildMinimalOnnxModel(560, 6));
        Files.writeString(
                v1Dir.resolve("tokens.json"),
                "[\"<blank>\", \"<s>\", \"</s>\", \"你\", \"好\", \"世界\"]",
                StandardCharsets.UTF_8);

        StringBuilder zeros = new StringBuilder();
        StringBuilder ones = new StringBuilder();
        for (int i = 0; i < 560; i++) {
            if (i > 0) {
                zeros.append(' ');
                ones.append(' ');
            }
            zeros.append("0.0");
            ones.append("1.0");
        }
        String mvn = "<Nnet>\n<AddShift> 560 560\n<LearnRateCoef> 0 [ " + zeros + " ]\n"
                + "<Rescale> 560 560\n<LearnRateCoef> 0 [ " + ones + " ]\n</Nnet>\n";
        Files.writeString(v1Dir.resolve("am.mvn"), mvn, StandardCharsets.UTF_8);
        Files.writeString(
                v1Dir.resolve("config.yaml"),
                "frontend_conf:\n  fs: 16000\n  lfr_m: 7\n  lfr_n: 6\nmodel_conf:\n  predictor_bias: 0\n",
                StandardCharsets.UTF_8);
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("asr.model.name", () -> "paraformer-zh");
        registry.add("asr.model.version", () -> "1.0.0");
        registry.add("asr.model.directory", () -> modelRootDir.toString());
        registry.add("asr.model.verify-checksum", () -> "false");
        registry.add("asr.model.warmup-enabled", () -> "true");
        registry.add("asr.websocket.auth-tokens[0]", () -> TEST_TOKEN);
        registry.add("asr.websocket.max-connections", () -> "2");
        registry.add("asr.websocket.max-message-size", () -> String.valueOf(MAX_MESSAGE_SIZE));
        registry.add("asr.websocket.max-queue-size", () -> "4");
        registry.add("asr.websocket.endpoint.rule2-min-trailing-silence", () -> "0.6");
        registry.add("asr.websocket.endpoint.partial-interval-seconds", () -> "0.15");
    }

    @Test
    void healthStatusAndStatsEndpointsMatchApiSpec() throws Exception {
        HttpResponse<String> healthResp = httpGet("/health");
        assertThat(healthResp.statusCode()).isEqualTo(200);
        JsonNode health = mapper.readTree(healthResp.body());
        assertThat(health.get("status").asText()).isEqualTo("ok");
        assertThat(health.has("active_connections")).isTrue();

        HttpResponse<String> statusResp = httpGet("/status");
        assertThat(statusResp.statusCode()).isEqualTo(200);
        JsonNode status = mapper.readTree(statusResp.body());
        assertThat(status.get("status").asText()).isEqualTo("ready");
        assertThat(status.get("ready").asBoolean()).isTrue();
        assertThat(status.path("concurrency").path("max_connections").asInt()).isEqualTo(2);
        assertThat(status.path("workers").isArray()).isTrue();
        assertThat(status.path("workers")).isNotEmpty();

        HttpResponse<String> statsResp = httpGet("/stats");
        assertThat(statsResp.statusCode()).isEqualTo(200);
        JsonNode stats = mapper.readTree(statsResp.body());
        assertThat(stats.get("max_connections").asInt()).isEqualTo(2);
        assertThat(stats.has("connections")).isTrue();
        assertThat(stats.has("errors")).isTrue();
    }

    @Test
    void rejectsMissingOrInvalidTokenWithUnauthorizedErrorAnd1008() throws Exception {
        RawSessionResult noToken = runRawSession(wsUrl("/v1/asr/stream"), null, ws -> {});
        assertThat(noToken.closeCode()).isEqualTo(1008);
        assertThat(noToken.jsonMessages()).hasSize(1);
        assertThat(noToken.jsonMessages().get(0).get("type").asText()).isEqualTo("error");
        assertThat(noToken.jsonMessages().get(0).get("code").asText()).isEqualTo("unauthorized");
        assertThat(noToken.jsonMessages().get(0).get("is_final").asBoolean()).isTrue();

        RawSessionResult wrongToken = runRawSession(wsUrl("/v1/asr/stream"), "wrong-token", ws -> {});
        assertThat(wrongToken.closeCode()).isEqualTo(1008);
        assertThat(wrongToken.jsonMessages().get(0).get("code").asText()).isEqualTo("unauthorized");

        // Query token & Bearer header both succeed
        byte[] pcm = buildSineInt16Pcm(16000, 0.4);
        AsrStreamClientConfig queryCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .authMode(AuthMode.QUERY_PARAM)
                .build();
        try (AsrWebSocketClient client = new AsrWebSocketClient(queryCfg, null)) {
            client.connect();
            sendInChunks(client, pcm, 3200);
            ClientTranscriptResult res = client.finishAndAwait();
            assertThat(res.fullText()).isNotEmpty();
            assertThat(res.closeCode()).isEqualTo(1000);
        }
    }

    @Test
    void streamsRealtimePartialsFinalAndCompleteWithKeepalives() throws Exception {
        byte[] pcm = buildSineInt16Pcm(16000, 0.8); // 800ms
        List<String> eventTypes = new CopyOnWriteArrayList<>();
        CountDownLatch readyLatch = new CountDownLatch(1);

        AsrStreamClientConfig cfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .heartbeatInterval(Duration.ofMillis(120))
                .build();

        AsrStreamClientListener listener = new AsrStreamClientListener() {
            @Override
            public void onReady(StreamEvent ready) {
                eventTypes.add("ready");
                readyLatch.countDown();
            }

            @Override
            public void onPartial(StreamEvent partial) {
                if (!partial.text().isEmpty()) {
                    eventTypes.add("partial");
                }
            }

            @Override
            public void onFinal(StreamEvent finalSegment) {
                eventTypes.add("final");
            }

            @Override
            public void onComplete(StreamEvent complete) {
                eventTypes.add("complete");
            }
        };

        try (AsrWebSocketClient client = new AsrWebSocketClient(cfg, listener)) {
            client.connect();
            assertThat(readyLatch.await(3, TimeUnit.SECONDS)).isTrue();

            int chunkBytes = 16000 * 2 * 200 / 1000; // 200ms chunks
            for (int off = 0; off < pcm.length; off += chunkBytes) {
                byte[] slice = Arrays.copyOfRange(pcm, off, Math.min(pcm.length, off + chunkBytes));
                client.sendAudio(slice);
                client.sendHeartbeat(); // explicit empty text frame keepalive
                Thread.sleep(180L);
            }
            eventTypes.add("done_sent");
            ClientTranscriptResult result = client.finishAndAwait();

            assertThat(result.fullText()).isNotEmpty();
            assertThat(result.durationSeconds()).isBetween(0.79, 0.81);
            assertThat(result.segments()).hasSize(1);
            assertThat(eventTypes.get(0)).isEqualTo("ready");
            assertThat(eventTypes.indexOf("partial")).isGreaterThan(0);
            assertThat(eventTypes.indexOf("partial")).isLessThan(eventTypes.indexOf("done_sent"));
            assertThat(eventTypes).contains("final", "complete");
        }
    }

    @Test
    void supports8kResamplingFloat32ConfigAndOddByteChunks() throws Exception {
        byte[] pcm16k = buildSineInt16Pcm(16000, 0.5);

        // Odd 333-byte chunks (splits 2-byte samples across frames)
        AsrStreamClientConfig oddCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .build();
        String refText;
        try (AsrWebSocketClient client = new AsrWebSocketClient(oddCfg, null)) {
            client.connect();
            sendInChunks(client, pcm16k, 333);
            refText = client.finishAndAwait().fullText();
        }
        assertThat(refText).isNotEmpty();

        // 8kHz input with config frame -> ready echoes sample_rate = 8000
        byte[] pcm8k = buildSineInt16Pcm(8000, 0.5);
        List<StreamEvent> readyCapture = Collections.synchronizedList(new ArrayList<>());
        AsrStreamClientConfig cfg8k = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .sampleRate(8000)
                .build();
        try (AsrWebSocketClient client = new AsrWebSocketClient(cfg8k, new AsrStreamClientListener() {
            @Override
            public void onReady(StreamEvent ready) {
                readyCapture.add(ready);
            }
        })) {
            client.connect();
            sendInChunks(client, pcm8k, 1600);
            ClientTranscriptResult res8k = client.finishAndAwait();
            assertThat(res8k.fullText()).isEqualTo(refText);
            assertThat(readyCapture).hasSize(1);
            assertThat(readyCapture.get(0).sampleRate()).isEqualTo(8000);
        }

        // float32 config on main endpoint
        float[] floatSamples = new float[8000];
        for (int i = 0; i < floatSamples.length; i++) {
            floatSamples[i] = (float) (Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0) * 0.25);
        }
        byte[] floatBytes = AsrStreamClientCodec.floatsToLittleEndianBytes(floatSamples);
        AsrStreamClientConfig floatCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .sampleFormat(StreamSampleFormat.FLOAT32)
                .build();
        try (AsrWebSocketClient client = new AsrWebSocketClient(floatCfg, null)) {
            client.connect();
            sendInChunks(client, floatBytes, 4000);
            ClientTranscriptResult resFloat = client.finishAndAwait();
            assertThat(resFloat.fullText()).isEqualTo(refText);
        }
    }

    @Test
    void cutsMultipleSegmentsAtTrailingSilenceAndHandlesEmptyDone() throws Exception {
        byte[] speech = buildSineInt16Pcm(16000, 0.4);
        byte[] silence = new byte[16000 * 2]; // 1.0s digital silence (> rule2 0.6s)
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        combined.writeBytes(speech);
        combined.writeBytes(silence);
        combined.writeBytes(speech);

        AsrStreamClientConfig cfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .build();
        try (AsrWebSocketClient client = new AsrWebSocketClient(cfg, null)) {
            client.connect();
            sendInChunks(client, combined.toByteArray(), 3200);
            ClientTranscriptResult res = client.finishAndAwait();
            assertThat(res.segments()).hasSize(2);
            assertThat(res.segments().get(0).segment()).isEqualTo(0);
            assertThat(res.segments().get(1).segment()).isEqualTo(1);
        }

        // Empty stream (Done without audio)
        try (AsrWebSocketClient client = new AsrWebSocketClient(cfg, null)) {
            client.connect();
            ClientTranscriptResult emptyRes = client.finishAndAwait();
            assertThat(emptyRes.fullText()).isEmpty();
            assertThat(emptyRes.segments()).isEmpty();
            assertThat(emptyRes.durationSeconds()).isEqualTo(0.0d);
        }
    }

    @Test
    void officialCompatEndpointSpeaksFloat32WithoutReadyAndAppendsDoneBang() throws Exception {
        float[] samples = new float[8000];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (float) (Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0) * 0.25);
        }
        byte[] floatBytes = AsrStreamClientCodec.floatsToLittleEndianBytes(samples);
        List<String> seenTypes = Collections.synchronizedList(new ArrayList<>());

        AsrStreamClientConfig compatCfg = AsrStreamClientConfig.builder(wsUri("/"))
                .authToken(TEST_TOKEN)
                .compatEndpoint(true)
                .build();
        try (AsrWebSocketClient client = new AsrWebSocketClient(compatCfg, new AsrStreamClientListener() {
            @Override
            public void onReady(StreamEvent ready) {
                seenTypes.add("ready");
            }

            @Override
            public void onFinal(StreamEvent finalSegment) {
                seenTypes.add("final");
            }

            @Override
            public void onComplete(StreamEvent complete) {
                seenTypes.add("complete");
            }

            @Override
            public void onCompatDone() {
                seenTypes.add("Done!");
            }
        })) {
            client.connect();
            sendInChunks(client, floatBytes, 4000);
            ClientTranscriptResult res = client.finishAndAwait();
            assertThat(res.compatDoneReceived()).isTrue();
            assertThat(res.fullText()).isNotEmpty();
            assertThat(seenTypes).doesNotContain("ready");
            assertThat(seenTypes).containsSequence("final", "complete", "Done!");
        }
    }

    @Test
    void enforcesProtocolErrorsIncompleteSampleAndMaxMessageSize1009() throws Exception {
        // 1. Bad config -> 1003
        RawSessionResult badCfg = runRawSession(wsUrl("/v1/asr/stream"), TEST_TOKEN, ws ->
                ws.sendText("{\"type\":\"config\",\"sample_rate\":\"invalid\"}", true).join());
        assertThat(badCfg.closeCode()).isEqualTo(1003);
        assertThat(badCfg.jsonMessages().get(0).get("code").asText()).isEqualTo("bad_config");

        // 2. Config after audio -> ready, then bad_message + 1003
        byte[] audioChunk = buildSineInt16Pcm(16000, 0.1);
        RawSessionResult cfgAfterAudio = runRawSession(wsUrl("/v1/asr/stream"), TEST_TOKEN, ws -> {
            ws.sendBinary(ByteBuffer.wrap(audioChunk), true).join();
            ws.sendText("{\"type\":\"config\",\"sample_rate\":8000}", true).join();
        });
        assertThat(cfgAfterAudio.closeCode()).isEqualTo(1003);
        assertThat(cfgAfterAudio.jsonMessages().stream().map(n -> n.get("type").asText()).toList())
                .containsExactly("ready", "error");
        assertThat(cfgAfterAudio.jsonMessages().get(1).get("code").asText()).isEqualTo("bad_message");

        // 3. Incomplete sample (odd byte count for int16) before Done -> decode_error + 1011
        byte[] oddTotal = Arrays.copyOf(audioChunk, audioChunk.length + 1);
        RawSessionResult halfSample = runRawSession(wsUrl("/v1/asr/stream"), TEST_TOKEN, ws -> {
            ws.sendBinary(ByteBuffer.wrap(oddTotal), true).join();
            ws.sendText("Done", true).join();
        });
        assertThat(halfSample.closeCode()).isEqualTo(1011);
        JsonNode lastMsg = halfSample.jsonMessages().get(halfSample.jsonMessages().size() - 1);
        assertThat(lastMsg.get("type").asText()).isEqualTo("error");
        assertThat(lastMsg.get("code").asText()).isEqualTo("decode_error");

        // 4. Single frame > max_message_size (16384) -> closed with 1009 without JSON error
        byte[] oversized = new byte[MAX_MESSAGE_SIZE + 512];
        RawSessionResult tooBig = runRawSession(wsUrl("/v1/asr/stream"), TEST_TOKEN, ws -> {
            try {
                ws.sendBinary(ByteBuffer.wrap(oversized), true).join();
            } catch (RuntimeException ignored) {
                // Transport may reset immediately upon 1009
            }
        });
        assertThat(tooBig.closeCode()).isIn(1009, 1006);
        assertThat(tooBig.jsonMessages().stream().map(n -> n.get("type").asText()))
                .doesNotContain("error");
    }

    @Test
    void enforcesMaxConnections1013ReleasesOnAbruptDisconnectAndAutoReconnectsClient() throws Exception {
        // Hold 2 active connections (max-connections = 2)
        CompletableFuture<WebSocket> holder1Close = new CompletableFuture<>();
        CompletableFuture<WebSocket> holder2Close = new CompletableFuture<>();
        CountDownLatch holdersReady = new CountDownLatch(2);

        WebSocket ws1 = openHoldingConnection(holdersReady, holder1Close);
        WebSocket ws2 = openHoldingConnection(holdersReady, holder2Close);
        assertThat(holdersReady.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            // Immediate 3rd raw connection gets server_busy + 1013
            RawSessionResult busy = runRawSession(wsUrl("/v1/asr/stream"), TEST_TOKEN, ws -> {});
            assertThat(busy.closeCode()).isEqualTo(1013);
            assertThat(busy.jsonMessages().get(0).get("code").asText()).isEqualTo("server_busy");

            // Now launch AsrWebSocketClient with auto-reconnect while slots are full,
            // and abruptly disconnect ws1 (without Done) 250ms later to free a slot!
            AtomicInteger reconnectHooks = new AtomicInteger(0);
            CompletableFuture.delayedExecutor(250, TimeUnit.MILLISECONDS).execute(ws1::abort);

            byte[] pcm = buildSineInt16Pcm(16000, 0.4);
            AsrStreamClientConfig reconnectingCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                    .authToken(TEST_TOKEN)
                    .reconnectEnabled(true)
                    .maxReconnectAttempts(6)
                    .initialReconnectBackoff(Duration.ofMillis(120))
                    .maxReconnectBackoff(Duration.ofMillis(500))
                    .build();

            try (AsrWebSocketClient client = new AsrWebSocketClient(reconnectingCfg, new AsrStreamClientListener() {
                @Override
                public void onReconnecting(int attempt, long delayMillis, Throwable cause) {
                    reconnectHooks.incrementAndGet();
                }
            })) {
                client.connect();
                sendInChunks(client, pcm, 3200);
                ClientTranscriptResult recovered = client.finishAndAwait();
                assertThat(recovered.fullText()).isNotEmpty();
                assertThat(recovered.reconnectCount()).isGreaterThanOrEqualTo(1);
                assertThat(reconnectHooks.get()).isGreaterThanOrEqualTo(1);
            }

            // Non-retryable 1008 fails fast with 0 reconnects
            AsrStreamClientConfig badAuthCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                    .authToken("invalid-token")
                    .reconnectEnabled(true)
                    .maxReconnectAttempts(4)
                    .build();
            AtomicInteger badAuthRetries = new AtomicInteger(0);
            try (AsrWebSocketClient badClient = new AsrWebSocketClient(badAuthCfg, new AsrStreamClientListener() {
                @Override
                public void onReconnecting(int attempt, long delayMillis, Throwable cause) {
                    badAuthRetries.incrementAndGet();
                }
            })) {
                badClient.connect();
                assertThatThrownBy(badClient::finishAndAwait)
                        .isInstanceOf(StreamProtocolException.class)
                        .satisfies(ex -> assertThat(((StreamProtocolException) ex).wireCode()).isEqualTo("unauthorized"));
                assertThat(badAuthRetries.get()).isEqualTo(0);
            }
        } finally {
            ws1.abort();
            ws2.abort();
            waitUntilActiveConnectionsZero();
        }
    }

    @Test
    void recoversSeamlesslyFromMidStreamTransportDropWithoutLosingOrDuplicatingAudio() throws Exception {
        byte[] fullPcm = buildSineInt16Pcm(16000, 0.6); // 600ms

        // Baseline without disconnect
        AsrStreamClientConfig baseCfg = AsrStreamClientConfig.builder(wsUri("/v1/asr/stream"))
                .authToken(TEST_TOKEN)
                .sampleRate(16000)
                .alwaysSendConfigFrame(true)
                .reconnectEnabled(true)
                .initialReconnectBackoff(Duration.ofMillis(80))
                .build();
        ClientTranscriptResult baseline;
        try (AsrWebSocketClient cleanClient = new AsrWebSocketClient(baseCfg, null)) {
            cleanClient.connect();
            sendInChunks(cleanClient, fullPcm, 3200);
            baseline = cleanClient.finishAndAwait();
        }

        // Now stream first half, inject mid-stream transport drop, stream second half, and finish!
        int mid = fullPcm.length / 2;
        AtomicInteger reconnectedCount = new AtomicInteger(0);
        try (AsrWebSocketClient dropClient = new AsrWebSocketClient(baseCfg, new AsrStreamClientListener() {
            @Override
            public void onReconnected(int attempt) {
                reconnectedCount.incrementAndGet();
            }
        })) {
            dropClient.connect();
            sendInChunks(dropClient, Arrays.copyOfRange(fullPcm, 0, mid), 3200);
            dropClient.simulateTransportDropForTesting();
            sendInChunks(dropClient, Arrays.copyOfRange(fullPcm, mid, fullPcm.length), 3200);
            ClientTranscriptResult recovered = dropClient.finishAndAwait();

            assertThat(reconnectedCount.get()).isEqualTo(1);
            assertThat(recovered.reconnectCount()).isEqualTo(1);
            assertThat(recovered.fullText()).isEqualTo(baseline.fullText());
            assertThat(recovered.durationSeconds()).isEqualTo(baseline.durationSeconds());
        }
    }

    private void waitUntilActiveConnectionsZero() throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            JsonNode stats = mapper.readTree(httpGet("/stats").body());
            if (stats.path("connections").path("active").asLong() == 0L) {
                return;
            }
            Thread.sleep(50L);
        }
    }

    private WebSocket openHoldingConnection(CountDownLatch readyLatch, CompletableFuture<WebSocket> closeSignal) {
        return httpClient.newWebSocketBuilder()
                .header("Authorization", "Bearer " + TEST_TOKEN)
                .buildAsync(wsUri("/v1/asr/stream"), new WebSocket.Listener() {
                    private final StringBuilder sb = new StringBuilder();

                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        sb.append(data);
                        if (last) {
                            if (sb.toString().contains("\"ready\"")) {
                                readyLatch.countDown();
                            }
                            sb.setLength(0);
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        closeSignal.complete(webSocket);
                        return null;
                    }
                })
                .join();
    }

    private static void sendInChunks(AsrWebSocketClient client, byte[] data, int chunkSize) {
        for (int off = 0; off < data.length; off += chunkSize) {
            client.sendAudio(Arrays.copyOfRange(data, off, Math.min(data.length, off + chunkSize)));
        }
    }

    private record RawSessionResult(List<JsonNode> jsonMessages, int closeCode) {}

    @FunctionalInterface
    private interface RawSessionAction {
        void execute(WebSocket ws) throws Exception;
    }

    private RawSessionResult runRawSession(String url, String bearerToken, RawSessionAction action) throws Exception {
        List<JsonNode> messages = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<Integer> closedCode = new CompletableFuture<>();
        WebSocket.Builder builder = httpClient.newWebSocketBuilder();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        WebSocket ws = builder.buildAsync(URI.create(url), new WebSocket.Listener() {
            private final StringBuilder sb = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket) {
                webSocket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                sb.append(data);
                if (last) {
                    String raw = sb.toString();
                    sb.setLength(0);
                    if (!raw.isBlank() && !StreamEvent.OFFICIAL_DONE_TEXT.equals(raw)) {
                        try {
                            messages.add(mapper.readTree(raw));
                        } catch (IOException ignored) {
                            // Ignore non-JSON
                        }
                    }
                }
                webSocket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                closedCode.complete(statusCode);
                return null;
            }

            @Override
            public void onError(WebSocket webSocket, Throwable error) {
                closedCode.complete(1006);
            }
        }).get(5, TimeUnit.SECONDS);

        try {
            action.execute(ws);
            int code = closedCode.get(5, TimeUnit.SECONDS);
            return new RawSessionResult(messages, code);
        } finally {
            ws.abort();
        }
    }

    private HttpResponse<String> httpGet(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET()
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String wsUrl(String path) {
        return "ws://127.0.0.1:" + port + path;
    }

    private URI wsUri(String path) {
        return URI.create(wsUrl(path));
    }

    private static byte[] buildSineInt16Pcm(int sampleRate, double seconds) {
        int frames = (int) Math.round(sampleRate * seconds);
        ByteBuffer buf = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            short val = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 10000);
            buf.putShort(val);
        }
        return buf.array();
    }

    private static byte[] buildMinimalOnnxModel(int featureDim, int vocabSize) {
        float[] bias = new float[vocabSize];
        bias[3] = 10.0f;
        byte[] wTensor = tensorProto("W_zero", new long[]{featureDim, vocabSize}, new float[featureDim * vocabSize]);
        byte[] bTensor = tensorProto("logit_bias", new long[]{1, 1, vocabSize}, bias);

        byte[] n1 = nodeProto("MatMul", new String[]{"speech", "W_zero"}, new String[]{"proj"}, "n1");
        byte[] n2 = nodeProto("Add", new String[]{"proj", "logit_bias"}, new String[]{"logits"}, "n2");
        byte[] n3 = nodeProto("Identity", new String[]{"speech_lengths"}, new String[]{"token_num"}, "n3");

        Proto g = new Proto();
        g.bytes(1, n1).bytes(1, n2).bytes(1, n3)
                .str(2, "g")
                .bytes(5, wTensor).bytes(5, bTensor)
                .bytes(11, valueInfo("speech", 1, new Object[]{"B", "T", featureDim}))
                .bytes(11, valueInfo("speech_lengths", 6, new Object[]{"B"}))
                .bytes(12, valueInfo("logits", 1, new Object[]{"B", "T", vocabSize}))
                .bytes(12, valueInfo("token_num", 6, new Object[]{"B"}));

        Proto opset = new Proto().str(1, "").varint(2, 13);
        return new Proto().varint(1, 8).str(2, "test").bytes(7, g.arr()).bytes(8, opset.arr()).arr();
    }

    private static byte[] tensorProto(String name, long[] dims, float[] vals) {
        Proto p = new Proto();
        for (long d : dims) {
            p.varint(1, d);
        }
        ByteBuffer raw = ByteBuffer.allocate(vals.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vals) {
            raw.putFloat(v);
        }
        return p.varint(2, 1).str(8, name).bytes(9, raw.array()).arr();
    }

    private static byte[] nodeProto(String op, String[] in, String[] out, String name) {
        Proto p = new Proto();
        for (String s : in) {
            p.str(1, s);
        }
        for (String s : out) {
            p.str(2, s);
        }
        return p.str(3, name).str(4, op).arr();
    }

    private static byte[] valueInfo(String name, int elemType, Object[] dims) {
        Proto shape = new Proto();
        for (Object d : dims) {
            Proto dim = new Proto();
            if (d instanceof Number n) {
                dim.varint(1, n.longValue());
            } else {
                dim.str(2, d.toString());
            }
            shape.bytes(1, dim.arr());
        }
        Proto tt = new Proto().varint(1, elemType).bytes(2, shape.arr());
        Proto tp = new Proto().bytes(1, tt.arr());
        return new Proto().str(1, name).bytes(2, tp.arr()).arr();
    }

    private static final class Proto {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Proto varint(int f, long v) {
            raw((long) f << 3);
            raw(v);
            return this;
        }

        Proto str(int f, String s) {
            return bytes(f, s.getBytes(StandardCharsets.UTF_8));
        }

        Proto bytes(int f, byte[] b) {
            raw(((long) f << 3) | 2L);
            raw(b.length);
            out.writeBytes(b);
            return this;
        }

        private void raw(long v) {
            while ((v & ~0x7FL) != 0L) {
                out.write((int) ((v & 0x7FL) | 0x80L));
                v >>>= 7;
            }
            out.write((int) v);
        }

        byte[] arr() {
            return out.toByteArray();
        }
    }
}
