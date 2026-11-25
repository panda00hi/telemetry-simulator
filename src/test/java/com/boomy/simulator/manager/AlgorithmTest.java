package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.AlgorithmModels.SendReq;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import com.boomy.simulator.model.Models.BrokerReq;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.time.Duration;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class AlgorithmTest {
    final ObjectMapper mapper = new ObjectMapper();

    static final class Fixture implements AutoCloseable {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        Fixture() throws Exception {
            route("/collectors", "[{\"id\":1,\"code\":\"DAQ_A\",\"type\":\"daq\"},{\"id\":2,\"code\":\"PLC_A\",\"type\":\"plc\"}]");
            route("/points", "[{\"id\":1,\"collectorId\":1,\"code\":\"P\"},{\"id\":2,\"collectorId\":2,\"code\":\"PLC_P\"}]");
            route("/devices", "[{\"id\":1,\"code\":\"DEV_A\",\"name\":\"Motor\"},{\"id\":2,\"code\":\"DEV_B\",\"name\":\"Furnace\"}]");
            route("/components", "[{\"id\":1,\"deviceId\":1,\"code\":\"COMP_A\"},{\"id\":2,\"deviceId\":2,\"code\":\"COMP_B\"}]");
            route("/features", "[" +
                    "{\"id\":20,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":1,\"code\":\"F_PEAK\",\"points\":[{\"id\":1}]}," +
                    "{\"id\":10,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":0,\"code\":\"F_RMS\",\"points\":[{\"id\":1}]}," +
                    "{\"id\":30,\"deviceId\":2,\"componentId\":2,\"algorithmCode\":\"PROCESS_ANALYSIS_V1\",\"seq\":0,\"code\":\"GY_TEMP\",\"points\":[{\"id\":2}]}" +
                    "]");
            server.start();
        }

        void route(String path, String json) {
            server.createContext(path, e -> {
                byte[] bytes = ("{\"code\":200,\"data\":" + json + "}").getBytes(StandardCharsets.UTF_8);
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });
        }

        PlatformReq platform() {
            return new PlatformReq("http://127.0.0.1:" + server.getAddress().getPort(), null, "/collectors", "/points", Map.of());
        }

        CatalogReq request() {
            return new CatalogReq(platform(), "/devices", "/components", "/features");
        }

        public void close() {
            server.stop(0);
        }
    }

    Plan plan(AlgorithmManager algorithms, Fixture f, int delay) throws Exception {
        var catalog = algorithms.load(f.request());
        var group = catalog.groups().stream().filter(g -> g.algorithmCode().equals("ALG_A")).findFirst().orElseThrow();
        return new Plan(catalog.id(), group.key(), "ALG_SIM", delay, true, true, 0, 0,
                List.of(new Rule("20", "peak", "1", 0.0), new Rule("10", "rms", "1", 0.0)), 95.0);
    }

    Plan plcPlan(AlgorithmManager algorithms, Fixture f, int delay) throws Exception {
        var catalog = algorithms.load(f.request());
        var group = catalog.groups().stream().filter(g -> g.algorithmCode().equals("PROCESS_ANALYSIS_V1")).findFirst().orElseThrow();
        return new Plan(catalog.id(), group.key(), "ALG_SIM", delay, true, false, 0, 0,
                List.of(new Rule("30", "manual", null, 42.5)), 88.0);
    }

    RunReq raw(Plan plan, long count) {
        return new RunReq("DAQ_A", "daq", 10, 1000, 10, 0, count,
                "phm/v1/collector/{collectorCode}/telemetry/up", List.of(new Signal("P", "constant", 3, 0, 0, 0, 0, 0, 1, 1, 10)), plan);
    }

    @Test
    void usesPlatformFeatureIdentityOrderAndExactRawTs() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            Plan plan = plan(algorithms, f, 0);
            var input = mapper.readTree("{\"ts\":1791600000000001,\"fields\":[\"P\"],\"values\":[[-3,4]]}");
            var packets = algorithms.packets(plan, "DAQ_A", input);

            assertEquals(1, packets.size());
            assertEquals("process/v1/algorithm/ALG_SIM/jx/result/up", packets.getFirst().topic());

            var root = mapper.valueToTree(packets.getFirst().payload());
            assertTrue(root.isArray());
            assertEquals(1, root.size());
            assertEquals("DEV_A", root.at("/0/deviceCode").asText());

            var component = root.at("/0/components/0");
            assertEquals("COMP_A", component.at("/componentCode").asText());
            assertEquals("ALG_A", component.at("/algorithmCode").asText());
            assertEquals(1791600000000001L, component.at("/ts").asLong());
            assertEquals(95.0, component.at("/score").asDouble());
            assertEquals(0, component.at("/healthState").asInt());
            assertEquals(0, component.at("/faultAlarmFlag").asInt());

            var features = component.at("/features");
            assertEquals(Math.sqrt(12.5), features.get(0).asDouble(), 1e-10);
            assertEquals(4.0, features.get(1).asDouble());

            assertThrows(IllegalArgumentException.class, () -> algorithms.packets(plan, "OTHER", input));
            assertThrows(IllegalArgumentException.class, () -> algorithms.packets(plan, "DAQ_A", mapper.readTree("{\"ts\":1,\"fields\":[\"OTHER\"],\"values\":[[1]]}")));
        }
    }

    @Test
    void plcProcessAlgorithmRoutesToGyAndOmitsHealthState() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            Plan plan = plcPlan(algorithms, f, 0);
            var input = mapper.readTree("{\"ts\":1791600000000002,\"fields\":[\"PLC_P\"],\"values\":[[55.0]]}");
            var packets = algorithms.packets(plan, "PLC_A", input);

            assertEquals(1, packets.size());
            assertEquals("process/v1/algorithm/ALG_SIM/gy/result/up", packets.getFirst().topic());

            var root = mapper.valueToTree(packets.getFirst().payload());
            assertTrue(root.isArray());
            var component = root.at("/0/components/0");
            assertEquals("DEV_B", root.at("/0/deviceCode").asText());
            assertEquals("COMP_B", component.at("/componentCode").asText());
            assertEquals("PROCESS_ANALYSIS_V1", component.at("/algorithmCode").asText());
            assertEquals(1791600000000002L, component.at("/ts").asLong());
            assertEquals(88.0, component.at("/score").asDouble());
            assertEquals(42.5, component.at("/features/0").asDouble());

            assertTrue(component.path("healthState").isMissingNode(), "工艺算法严禁携带 healthState");
            assertTrue(component.path("faultAlarmFlag").isMissingNode(), "工艺算法严禁携带 faultAlarmFlag");
        }
    }

    @Test
    void linkedMqttPublishesUnifiedAlgorithmResultAndRetainsReceipts() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                Plan p = plan(algorithms, f, 100);
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                manager.start(List.of(raw(p, 2)));
                await(() -> manager.status().pendingAlgorithms() == 0 && manager.status().runs().getFirst().state().equals("stopped"));

                // 2 raw telemetry packets + 2 unified algorithm result packets = 4 packets
                assertEquals(4, peer.packets.size());
                Map<Long, Integer> occurrences = new HashMap<>();
                for (String body : peer.packets) {
                    JsonNode node = mapper.readTree(body);
                    long ts = node.isArray() ? node.at("/0/components/0/ts").asLong() : node.get("ts").asLong();
                    occurrences.merge(ts, 1, Integer::sum);
                }
                assertEquals(2, occurrences.size());
                assertTrue(occurrences.values().stream().allMatch(n -> n == 2));
                assertTrue(manager.batches().stream().allMatch(b -> b.featurePublished() && b.diagPublished() && b.state().equals("confirmed")));
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void manualReplayUsesStoredRawAndCannotDoubleSend() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                manager.start(List.of(raw(null, 1)));
                await(() -> !manager.batches().isEmpty());

                Plan plan = plan(algorithms, f, 100);
                var batch = manager.batches().getFirst();
                SendReq req = new SendReq(batch.id(), plan);

                var preview = manager.previewAlgorithm(req);
                assertEquals(1, preview.size());
                assertEquals(batch.ts(), mapper.valueToTree(preview.getFirst().payload()).at("/0/components/0/ts").asLong());
                assertEquals(1, peer.packets.size());

                manager.sendAlgorithm(req);
                assertThrows(IllegalArgumentException.class, () -> manager.sendAlgorithm(req));
                await(() -> manager.status().pendingAlgorithms() == 0);
                // 1 raw + 1 algo = 2 packets
                assertEquals(2, peer.packets.size());
                assertThrows(IllegalArgumentException.class, () -> manager.sendAlgorithm(new SendReq("unknown", plan)));
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void stoppingCollectorCancelsPendingDelayedAlgorithms() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                Plan p = plan(algorithms, f, 1000);
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                manager.start(List.of(raw(p, 1)));
                await(() -> manager.status().pendingAlgorithms() == 1);
                assertThrows(IllegalArgumentException.class, () -> manager.start(List.of(raw(null, 1))));
                manager.stop(List.of("DAQ_A"));
                await(() -> manager.status().pendingAlgorithms() == 0);
                assertEquals(1, peer.packets.size());
                assertEquals("cancelled", manager.batches().getFirst().state());
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void pushAllPublishesBothMechanicalAndProcessPackets() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                var receipt = manager.pushAll(new com.boomy.simulator.model.AlgorithmModels.PushAllReq(
                        catalog.id(), "ALG_SIM_TEST", "all", null, null, 0, 0, 95.0, 90.0, "normal", false, 1793870000000000L
                ));
                assertEquals(2, receipt.packets().size());
                assertEquals(2, peer.packets.size());
                assertEquals(2, receipt.totalGroups());
                assertEquals(1, receipt.mechanicalGroups());
                assertEquals(1, receipt.processGroups());

                boolean hasJx = false, hasGy = false;
                for (String body : peer.packets) {
                    JsonNode node = mapper.readTree(body);
                    assertTrue(node.isArray());
                    String algo = node.at("/0/components/0/algorithmCode").asText();
                    if ("ALG_A".equals(algo)) {
                        hasJx = true;
                        assertEquals(0, node.at("/0/components/0/healthState").asInt());
                        assertEquals(0, node.at("/0/components/0/faultAlarmFlag").asInt());
                        assertEquals(95.0, node.at("/0/components/0/score").asDouble());
                    } else if ("PROCESS_ANALYSIS_V1".equals(algo)) {
                        hasGy = true;
                        assertTrue(node.at("/0/components/0/healthState").isMissingNode());
                        assertTrue(node.at("/0/components/0/faultAlarmFlag").isMissingNode());
                        assertEquals(90.0, node.at("/0/components/0/score").asDouble());
                    }
                }
                assertTrue(hasJx && hasGy);
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void loopPublishesPeriodicallyAndStops() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                var loop = manager.startLoop(new com.boomy.simulator.model.AlgorithmModels.LoopReq(
                        catalog.id(), "ALG_LOOP", 80, 0, 0, 95.0, 90.0, "normal", false
                ));
                assertTrue(loop.running());
                await(() -> manager.loopStatus().packetsSent() >= 2);
                var stopped = manager.stopLoop();
                assertFalse(stopped.running());
                assertFalse(manager.loopStatus().running());
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void defaultBaselineCatalogLoadsAll86GroupsAnd765Features() {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper));
        var catalog = algorithms.defaultCatalog();
        assertNotNull(catalog);
        assertEquals(86, catalog.groups().size());
        int totalFeatures = catalog.groups().stream().mapToInt(g -> g.features().size()).sum();
        assertEquals(765, totalFeatures);
        long mechGroups = catalog.groups().stream().filter(g -> !"plc".equalsIgnoreCase(g.sourceType()) && !g.algorithmCode().contains("PROCESS")).count();
        long gyGroups = catalog.groups().stream().filter(g -> "plc".equalsIgnoreCase(g.sourceType()) || g.algorithmCode().contains("PROCESS")).count();
        assertEquals(39, mechGroups);
        assertEquals(47, gyGroups);
    }

    @Test
    void componentFaultConfigAppliesAndFollowsTimingLifecycle() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());

            var faultA = new com.boomy.simulator.model.AlgorithmModels.ComponentFaultConfig(3, 1, 5, 10, 25.0);
            var faultB = new com.boomy.simulator.model.AlgorithmModels.ComponentFaultConfig(null, null, 0, 15, 38.0);

            var req = new com.boomy.simulator.model.AlgorithmModels.PushAllReq(
                    catalog.id(), "ALG_SIM", "all", null, null, null, 0, 0, 95.0, 90.0, "normal", false, 1793870000000000L,
                    Map.of("COMP_A", faultA, "COMP_B", faultB)
            );

            // t = 0s: COMP_A 尚未到达 5s 延迟 -> 正常; COMP_B 立即生效 -> 异常 (严格无 healthState/faultAlarmFlag)
            var packetsT0 = algorithms.buildAllPackets(req, 1793870000000000L, 0L);
            for (var p : packetsT0) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(0, root.at("/0/components/0/healthState").asInt(), "t=0时未到5s延迟，应为正常");
                    assertEquals(0, root.at("/0/components/0/faultAlarmFlag").asInt());
                    assertEquals(95.0, root.at("/0/components/0/score").asDouble());
                } else if (p.topic().contains("/gy/")) {
                    assertTrue(root.at("/0/components/0/healthState").isMissingNode());
                    assertTrue(root.at("/0/components/0/faultAlarmFlag").isMissingNode());
                    assertEquals(38.0, root.at("/0/components/0/score").asDouble());
                }
            }

            // t = 6s: COMP_A 处于触发期 (5s~15s) -> 报警 faultAlarmFlag=1, healthState=3, score=25.0
            var packetsT6 = algorithms.buildAllPackets(req, 1793870000006000L, 6L);
            for (var p : packetsT6) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(3, root.at("/0/components/0/healthState").asInt());
                    assertEquals(1, root.at("/0/components/0/faultAlarmFlag").asInt());
                    assertEquals(25.0, root.at("/0/components/0/score").asDouble());
                }
            }

            // t = 20s: COMP_A (5s+10s=15s) 和 COMP_B (0s+15s=15s) 均已超过持续时间 -> 自动自愈恢复正常
            var packetsT20 = algorithms.buildAllPackets(req, 1793870000020000L, 20L);
            for (var p : packetsT20) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(0, root.at("/0/components/0/healthState").asInt(), "超过持续时间后应自愈恢复");
                    assertEquals(0, root.at("/0/components/0/faultAlarmFlag").asInt());
                    assertEquals(95.0, root.at("/0/components/0/score").asDouble());
                } else if (p.topic().contains("/gy/")) {
                    assertTrue(root.at("/0/components/0/healthState").isMissingNode());
                    assertEquals(90.0, root.at("/0/components/0/score").asDouble());
                }
            }
        }
    }

    void await(BooleanSupplier condition) {
        assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
            while (!condition.getAsBoolean()) Thread.sleep(10);
        });
    }
}
