package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.boomy.simulator.model.AlgorithmModels.SubscribeReq;
import com.boomy.simulator.model.Models.PlatformReq;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

@Component
@RequiredArgsConstructor
public class VerificationManager {
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Semaphore slots = new Semaphore(8);

    public SseEmitter subscribe(SubscribeReq req) {
        if (req.clientId() == null || req.clientId().isBlank() || req.clientId().length() > 128) {
            throw new IllegalArgumentException("clientId 不能为空且不能超过 128 字符");
        }
        if (req.channel() == null || req.channel().isBlank()) {
            throw new IllegalArgumentException("订阅通道不能为空，支持: points, features, overview");
        }

        String ch = req.channel().trim().toLowerCase(Locale.ROOT);
        HttpRequest request;
        if ("overview".equals(ch)) {
            String query = "clientId=" + encode(req.clientId());
            request = request(req.platform(), "/api/v1/stream/overview?" + query).header("Accept", "text/event-stream").build();
        } else if ("daq-points".equals(ch)) {
            if (req.ids() == null || req.ids().isEmpty() || req.ids().size() > 6 || req.ids().stream().anyMatch(x -> x == null || x <= 0)) {
                throw new IllegalArgumentException("daq-points 通道需要提供 1～6 个有效 DAQ 测点 ID");
            }
            String q = "clientId=" + encode(req.clientId())
                    + "&ids=" + encode(String.join(",", req.ids().stream().map(String::valueOf).toList()));
            request = request(req.platform(), "/api/v1/stream/daq-points?" + q).header("Accept", "text/event-stream").build();
        } else if ("points".equals(ch) || "features".equals(ch)) {
            StringBuilder q = new StringBuilder("clientId=").append(encode(req.clientId()));
            Long compId = req.componentId();
            if ((compId == null || compId <= 0) && (req.ids() == null || req.ids().isEmpty())) {
                compId = 1L; // 默认订阅首个工业部件 (H202)，确保满足平台严格校验
            }
            if (compId != null && compId > 0) {
                q.append("&componentId=").append(compId);
            }
            if (req.ids() != null && !req.ids().isEmpty()) {
                if (req.ids().size() > 1000 || req.ids().stream().anyMatch(x -> x == null || x <= 0)) {
                    throw new IllegalArgumentException("订阅ID列表无效");
                }
                q.append("&ids=").append(encode(String.join(",", req.ids().stream().map(String::valueOf).toList())));
            }
            if ("features".equals(ch) && req.sourceType() != null && !req.sourceType().isBlank() && !"all".equalsIgnoreCase(req.sourceType())) {
                q.append("&sourceType=").append(encode(req.sourceType().toLowerCase(Locale.ROOT)));
            }
            request = request(req.platform(), "/api/v1/stream/" + ch + "?" + q).header("Accept", "text/event-stream").build();
        } else {
            throw new IllegalArgumentException("订阅通道无效: " + req.channel() + "，支持: points, daq-points, features, overview");
        }

        SseEmitter emitter = new SseEmitter(31 * 60 * 1000L);
        AtomicReference<InputStream> stream = new AtomicReference<>();
        Runnable close = () -> {
            InputStream input = stream.getAndSet(null);
            if (input != null) try { input.close(); } catch (Exception ignored) {}
        };

        if (!slots.tryAcquire()) throw new IllegalArgumentException("最多8个验证连接，请关闭旧连接");
        Thread thread = Thread.ofVirtual().name("sse-verification").unstarted(() -> {
            try {
                HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
                stream.set(response.body());
                if (response.statusCode() != 200) throw new IllegalArgumentException("主系统 SSE HTTP " + response.statusCode() + "，请核对参数与认证");
                if (!response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream")) throw new IllegalArgumentException("平台未返回 SSE，请检查后端地址");
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String event = "message", line;
                    StringBuilder data = new StringBuilder();
                    while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (!data.isEmpty()) {
                                emitter.send(SseEmitter.event().name(event).data(data.toString()));
                                data.setLength(0);
                            }
                            event = "message";
                        } else if (line.startsWith("event:")) {
                            event = line.substring(6).stripLeading();
                        } else if (line.startsWith("data:")) {
                            if (!data.isEmpty()) data.append('\n');
                            data.append(line.substring(5).stripLeading());
                            if (data.length() > 8388608) throw new IllegalArgumentException("SSE单帧超过8MB");
                        } else if (line.startsWith(":")) {
                            emitter.send(SseEmitter.event().comment("heartbeat"));
                        }
                    }
                }
                emitter.complete();
            } catch (Exception e) {
                try {
                    emitter.send(SseEmitter.event().name("RELAY_ERROR").data(mapper.writeValueAsString(Map.of("message", e instanceof IllegalArgumentException ? e.getMessage() : "主系统 SSE 已断开，请检查平台并重连"))));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(e);
                }
            } finally {
                close.run();
                slots.release();
            }
        });
        emitter.onCompletion(() -> { close.run(); thread.interrupt(); });
        emitter.onTimeout(() -> { close.run(); thread.interrupt(); });
        emitter.onError(e -> { close.run(); thread.interrupt(); });
        thread.start();
        return emitter;
    }

    public JsonNode lookup(LookupReq req) throws Exception {
        var response = http.send(request(req.platform(), "/api/v1/point-data/packet?pointId=" + req.pointId() + "&ts=" + req.ts()).timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalArgumentException("主系统来源回查 HTTP " + response.statusCode());
        JsonNode root = mapper.readTree(response.body());
        if (root.path("code").asInt() != 200) throw new IllegalArgumentException("主系统来源包查询失败，请核对 pointId 与微秒 ts");
        return root.get("data");
    }

    private HttpRequest.Builder request(PlatformReq p, String path) {
        String baseStr = (p != null && p.baseUrl() != null && !p.baseUrl().isBlank()) ? p.baseUrl().replaceAll("/+$", "") : "http://127.0.0.1:18880";
        String cleanPath = path.startsWith("/") ? path : "/" + path;
        URI uri = URI.create(baseStr + cleanPath);
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) throw new IllegalArgumentException("无效平台地址");
        var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(31)).GET();
        if (p != null && p.bearerToken() != null && !p.bearerToken().isBlank()) builder.header("Authorization", "Bearer " + p.bearerToken());
        return builder;
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
