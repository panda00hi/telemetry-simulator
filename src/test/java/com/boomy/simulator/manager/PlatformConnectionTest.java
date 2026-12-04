package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.PlatformReq;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PlatformConnectionTest {
    final PlatformManager manager = new PlatformManager(new ObjectMapper());

    @Test void reportsEndpointAndBackendHintForHtmlResponse() throws Exception {
        String message = failure(200, "<html>frontend</html>");
        assertTrue(message.contains("/collectors"));
        assertTrue(message.contains("JSON"));
    }
    @Test void reportsUnauthorizedAndNotFoundWithEndpoint() throws Exception {
        assertTrue(failure(401,"{}").contains("HTTP 401"));
        assertTrue(failure(404,"{}").contains("HTTP 404"));
    }
    @Test void refusedConnectionGivesActionableErrorWithoutCredentials() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        var ex = assertThrows(IllegalArgumentException.class, () -> manager.load(new PlatformReq(
                "http://127.0.0.1:" + port,"secret-token","/collectors","/points",Map.of())));
        assertTrue(ex.getMessage().contains("127.0.0.1:" + port));
        assertTrue(ex.getMessage().contains("18880"));
        assertFalse(ex.getMessage().contains("secret-token"));
    }
    @Test
    @EnabledIfEnvironmentVariable(named="PHM_BASE_URL",matches=".+")
    void readsRealPhmCollectorsAndPoints() throws Exception {
        var assets = manager.load(new PlatformReq(System.getenv("PHM_BASE_URL"),null,
                "/api/v1/collectors/list","/api/v1/points/list",Map.of()));
        assertFalse(assets.collectors().isEmpty()); assertFalse(assets.points().isEmpty());
        assertTrue(assets.collectors().stream().allMatch(c -> c.type().equals("daq") || c.type().equals("plc")));
        assertTrue(assets.points().stream().allMatch(p -> assets.collectors().stream().anyMatch(c -> c.id().equals(p.collectorId()))));
        System.out.println("Real PHM assets: " + assets.collectors().size() + " collectors, " + assets.points().size() + " points");
    }
    @Test void retriesListSuffixBeforeQueryStringOn404() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/collectors/list", e -> {
            byte[] bytes = "{\"code\":200,\"data\":[{\"id\":1,\"code\":\"DAQ_1\",\"type\":\"daq\"}]}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200, bytes.length);
            e.getResponseBody().write(bytes);
            e.close();
        });
        server.createContext("/api/v1/points/list", e -> {
            assertEquals("collectorId=1", e.getRequestURI().getQuery());
            byte[] bytes = "{\"code\":200,\"data\":[{\"id\":10,\"collectorId\":1,\"code\":\"P1\"}]}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(200, bytes.length);
            e.getResponseBody().write(bytes);
            e.close();
        });
        server.createContext("/api/v1/points", e -> {
            byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(404, bytes.length);
            e.getResponseBody().write(bytes);
            e.close();
        });
        server.start();
        try {
            var assets = manager.load(new PlatformReq(
                    "http://127.0.0.1:" + server.getAddress().getPort(), null,
                    "/api/v1/collectors/list", "/api/v1/points?collectorId={collectorId}", Map.of()
            ));
            assertEquals(1, assets.collectors().size());
            assertEquals(1, assets.points().size());
            assertEquals("P1", assets.points().getFirst().code());
        } finally {
            server.stop(0);
        }
    }
    private String failure(int status, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/collectors", e -> { byte[] bytes=body.getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(status,bytes.length);e.getResponseBody().write(bytes);e.close(); });
        server.start();
        try {
            var ex = assertThrows(IllegalArgumentException.class, () -> manager.load(new PlatformReq(
                    "http://127.0.0.1:"+server.getAddress().getPort(),null,"/collectors","/points",Map.of())));
            return ex.getMessage();
        } finally { server.stop(0); }
    }
}
