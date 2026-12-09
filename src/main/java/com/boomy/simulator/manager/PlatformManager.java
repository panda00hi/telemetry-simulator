package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.Assets;
import com.boomy.simulator.model.Models.Collector;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.Point;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
public class PlatformManager {
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public Assets load(PlatformReq req) throws Exception {
        URI base = URI.create(req.baseUrl().replaceAll("/+$", "") + "/");
        String scheme = base.getScheme();
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || base.getHost() == null || base.getUserInfo() != null) {
            throw new IllegalArgumentException("平台地址必须是 http/https 地址，认证请填写 Token");
        }
        Map<String, String> m = req.mapping();
        JsonNode collectors = read(base, req.collectorsPath(), req.bearerToken(), m.getOrDefault("collectorsRoot", "/data"));
        List<Collector> cs = new ArrayList<>();
        HashSet<String> ids = new HashSet<>();
        HashSet<String> codes = new HashSet<>();
        for (JsonNode node : collectors) {
            String id = value(node, m, "collectorId", "/id", true);
            String code = value(node, m, "collectorCode", "/code", true);
            String rawType = value(node, m, "collectorType", "/type", true);
            String type = rawType.equals(m.getOrDefault("daqType", "daq")) ? "daq"
                    : rawType.equals(m.getOrDefault("plcType", "plc")) ? "plc" : "unsupported";
            if (!ids.add(id) || !codes.add(code)) throw new IllegalArgumentException("平台采集器 ID 或 code 重复");
            cs.add(new Collector(id, code, value(node, m, "collectorName", "/name", false), type));
        }
        List<Point> ps = new ArrayList<>();
        HashSet<String> pointCodes = new HashSet<>();
        if (req.pointsPath().contains("{collectorId}")) {
            for (Collector c : cs) {
                // IDs used in query strings are encoded rather than interpreted as URL syntax.
                String encoded = URLEncoder.encode(c.id(), StandardCharsets.UTF_8);
                addPoints(ps, read(base, req.pointsPath().replace("{collectorId}", encoded), req.bearerToken(),
                        m.getOrDefault("pointsRoot", "/data")), m, c.id(), pointCodes);
            }
        } else {
            addPoints(ps, read(base, req.pointsPath(), req.bearerToken(), m.getOrDefault("pointsRoot", "/data")), m, null, pointCodes);
        }
        if (ps.stream().anyMatch(p -> !ids.contains(p.collectorId()))) {
            throw new IllegalArgumentException("测点关联了未知采集器，请检查 pointCollectorId 映射");
        }
        return new Assets(cs, ps, System.currentTimeMillis());
    }

    private void addPoints(List<Point> out, JsonNode rows, Map<String, String> m, String owner, HashSet<String> codes) {
        for (JsonNode n : rows) {
            String code = value(n, m, "pointCode", "/code", true);
            if (!codes.add(code)) throw new IllegalArgumentException("平台测点 code 重复: " + code);
            out.add(new Point(value(n, m, "pointId", "/id", true), owner == null
                    ? value(n, m, "pointCollectorId", "/collectorId", true) : owner, code,
                    value(n, m, "pointName", "/name", false), value(n, m, "pointDataType", "/dataType", false),
                    value(n, m, "pointUnit", "/unit", false)));
        }
    }

    public JsonNode readList(PlatformReq request, String path, String root) throws Exception {
        URI base = URI.create(request.baseUrl().replaceAll("/+$", "") + "/");
        String scheme = base.getScheme();
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || base.getHost() == null || base.getUserInfo() != null) {
            throw new IllegalArgumentException("Invalid platform URL");
        }
        return read(base, path, request.bearerToken(), root);
    }

    private JsonNode read(URI base, String path, String token, String root) throws Exception {
        URI uri = base.resolve(path.startsWith("/") ? path : "./" + path);
        if (!base.getScheme().equals(uri.getScheme()) || !base.getAuthority().equals(uri.getAuthority())) {
            throw new IllegalArgumentException("查询接口必须位于同一平台地址下");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET();
        if (token != null && !token.isBlank()) builder.header("Authorization", "Bearer " + token);
        String endpoint = uri.getScheme() + "://" + uri.getAuthority() + uri.getPath();
        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException e) {
            throw new IllegalArgumentException("平台请求超时: " + endpoint + "，请检查平台服务与网络");
        } catch (ConnectException e) {
            throw new IllegalArgumentException("无法连接平台: " + endpoint + "，请检查服务是否启动、IP和端口；PHM本地默认端口为18880");
        } catch (IOException e) {
            throw new IllegalArgumentException("平台网络或TLS连接失败: " + endpoint + "，请检查地址、网络和证书");
        }
        if (response.statusCode() == 404) {
            // 兼容容错：若请求路径未带 /list 导致 404，尝试在 ?query 之前自动追加 /list 重试
            int queryIdx = path.indexOf('?');
            String pathOnly = queryIdx >= 0 ? path.substring(0, queryIdx) : path;
            String queryPart = queryIdx >= 0 ? path.substring(queryIdx) : "";
            if (!pathOnly.endsWith("/list")) {
                String retryPath = (pathOnly.endsWith("/") ? pathOnly + "list" : pathOnly + "/list") + queryPart;
                try {
                    URI retryUri = base.resolve(retryPath.startsWith("/") ? retryPath : "./" + retryPath);
                    if (base.getScheme().equals(retryUri.getScheme()) && base.getAuthority().equals(retryUri.getAuthority())) {
                        HttpRequest.Builder retryBuilder = HttpRequest.newBuilder(retryUri).timeout(Duration.ofSeconds(15)).GET();
                        if (token != null && !token.isBlank()) retryBuilder.header("Authorization", "Bearer " + token);
                        HttpResponse<String> retryResp = http.send(retryBuilder.build(), HttpResponse.BodyHandlers.ofString());
                        if (retryResp.statusCode() == 200) {
                            response = retryResp;
                            endpoint = retryUri.getScheme() + "://" + retryUri.getAuthority() + retryUri.getPath();
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        if (response.statusCode() != 200) {
            String hint = switch (response.statusCode()) {
                case 401, 403 -> "，请检查 Bearer Token 与访问权限";
                case 404 -> "，请检查接口路径和平台端口（PHM默认18880）";
                default -> "，请检查平台服务状态";
            };
            throw new IllegalArgumentException("平台接口 HTTP " + response.statusCode() + ": " + endpoint + hint);
        }
        JsonNode body;
        try {
            body = mapper.readTree(response.body());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("平台返回非JSON内容: " + endpoint + "，请确认填写的是后端接口地址，而不是前端页面地址");
        }
        if (body == null) throw new IllegalArgumentException("平台接口返回空内容: " + endpoint);
        if (body.has("code") && body.get("code").isNumber() && body.get("code").intValue() != 200) {
            throw new IllegalArgumentException("平台返回业务错误 code=" + body.get("code").asText() + ": " + endpoint);
        }
        JsonNode rows = body.at(root);
        if (!rows.isArray()) throw new IllegalArgumentException("响应列表位置不是数组: " + endpoint + " → " + root + "（不支持自动翻页，请使用完整列表接口）");
        if (rows.size() > 20000) throw new IllegalArgumentException("单次资产列表不能超过 20000 条");
        return rows;
    }

    private String value(JsonNode node, Map<String, String> m, String key, String fallback, boolean required) {
        JsonNode v = node.at(m.getOrDefault(key, fallback));
        if (v.isContainerNode()) throw new IllegalArgumentException("字段必须为标量: " + key);
        String text = v.isMissingNode() || v.isNull() ? "" : v.asText();
        if (required && text.isBlank()) throw new IllegalArgumentException("缺失映射字段: " + key);
        return text;
    }
}
