package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.ComponentFaultConfig;
import com.boomy.simulator.model.AlgorithmModels.ControlConfig;
import com.boomy.simulator.model.AlgorithmModels.Feature;
import com.boomy.simulator.model.AlgorithmModels.LoopReq;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.AlgorithmModels.SendReq;
import com.boomy.simulator.model.Models.BrokerReq;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
            route("/components", "[{\"id\":1,\"deviceId\":1,\"code\":\"COMP_A\",\"subsystemCode\":\"SUB_A\",\"subsystemName\":\"Subsystem A\"},{\"id\":2,\"deviceId\":2,\"code\":\"COMP_B\",\"subsystemCode\":\"SUB_B\",\"subsystemName\":\"Subsystem B\"}]");
            route("/features", "[" +
                    "{\"id\":20,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":1,\"type\":\"vibration\",\"code\":\"F_PEAK\",\"points\":[{\"id\":1}]}," +
                    "{\"id\":10,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":0,\"type\":\"vibration\",\"code\":\"F_RMS\",\"points\":[{\"id\":1}]}," +
                    "{\"id\":30,\"deviceId\":2,\"componentId\":2,\"algorithmCode\":\"PROCESS_ANALYSIS_V1\",\"type\":\"process\",\"code\":\"GY_TEMP\",\"points\":[{\"id\":2}]}" +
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
    void uses1128FormatWithExplicitCodePairingAndExactRawTs() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            Plan plan = plan(algorithms, f, 0);
            var input = mapper.readTree("{\"ts\":1791600000000001,\"fields\":[\"P\"],\"values\":[[-3,4]]}");
            var packets = algorithms.packets(plan, "DAQ_A", input);

            assertEquals(1, packets.size());
            assertEquals("process/v1/algorithm/ALG_SIM/jx/result/up", packets.getFirst().topic());

            var root = mapper.valueToTree(packets.getFirst().payload());
            assertTrue(root.isObject());
            var component = root.at("/SUB_A/COMP_A");
            assertEquals(1791600000000001L, component.at("/timestamp").asLong());
            assertEquals(95.0, component.at("/jx_score").asDouble());
            assertEquals(0.0, component.at("/dq_score").asDouble());
            assertEquals(0, component.at("/health_state").asInt());
            assertEquals(0, component.at("/fault_alarm_flag").asInt());
            assertEquals(10000, component.at("/data_len").asInt());

            var vibVals = component.at("/vib_feature");
            assertEquals(2, vibVals.size());
            assertTrue(component.path("vib_feature_code_lst").isMissingNode(), "1128 报文不应包含 *_code_lst");
            assertEquals(Math.sqrt(12.5), vibVals.get(0).asDouble(), 1e-4);
            assertEquals(4.0, vibVals.get(1).asDouble());

            assertEquals(2, component.at("/correlate_v2v_name_lst").size());
            assertEquals(2, component.at("/correlate_v2v").size());
            assertEquals(1.0, component.at("/correlate_v2v/0/0").asDouble());
            assertEquals(1, component.at("/top10_v2v").size());

            assertThrows(IllegalArgumentException.class, () -> algorithms.packets(plan, "OTHER", input));
            assertThrows(IllegalArgumentException.class, () -> algorithms.packets(plan, "DAQ_A", mapper.readTree("{\"ts\":1,\"fields\":[\"OTHER\"],\"values\":[[1]]}")));
        }
    }

    @Test
    void plcProcessAlgorithmRoutesToGy1128AndOmitsHealthState() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            Plan plan = plcPlan(algorithms, f, 0);
            var input = mapper.readTree("{\"ts\":1791600000000002,\"fields\":[\"PLC_P\"],\"values\":[[55.0]]}");
            var packets = algorithms.packets(plan, "PLC_A", input);

            assertEquals(1, packets.size());
            assertEquals("process/v1/algorithm/ALG_SIM/gy/result/up", packets.getFirst().topic());

            var root = mapper.valueToTree(packets.getFirst().payload());
            assertTrue(root.isObject());
            var component = root.at("/SUB_B/COMP_B");
            assertEquals(1791600000000002L, component.at("/timestamp").asLong());
            assertEquals(88.0, component.at("/gy_score").asDouble());
            assertEquals(42.5, component.at("/gy_feature/0").asDouble());
            assertTrue(component.path("gy_feature_code_lst").isMissingNode(), "1128 报文不应包含 gy_feature_code_lst");

            assertTrue(component.path("health_state").isMissingNode(), "工艺算法严禁携带 health_state");
            assertTrue(component.path("fault_alarm_flag").isMissingNode(), "工艺算法严禁携带 fault_alarm_flag");
            assertTrue(component.path("healthState").isMissingNode());
            assertTrue(component.path("faultAlarmFlag").isMissingNode());

            var imp = root.at("/SUB_B/feature_importance");
            assertEquals(1791600000000002L, imp.at("/timestamp").asLong());
            assertTrue(imp.at("/feature_name_lst").isArray());
            assertTrue(imp.at("/feature_importance_lst").isArray());
        }
    }

    @Test
    void linkedMqttPublishes1128AlgorithmResultAndRetainsReceipts() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                Plan p = plan(algorithms, f, 100);
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                manager.start(List.of(raw(p, 2)));
                await(() -> manager.status().pendingAlgorithms() == 0 && manager.status().runs().getFirst().state().equals("stopped"));

                assertEquals(4, peer.packets.size());
                Map<Long, Integer> occurrences = new HashMap<>();
                for (String body : peer.packets) {
                    JsonNode node = mapper.readTree(body);
                    long ts = node.has("ts") ? node.get("ts").asLong() : node.at("/SUB_A/COMP_A/timestamp").asLong();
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
                assertEquals(batch.ts(), mapper.valueToTree(preview.getFirst().payload()).at("/SUB_A/COMP_A/timestamp").asLong());
                assertEquals(1, peer.packets.size());

                manager.sendAlgorithm(req);
                assertThrows(IllegalArgumentException.class, () -> manager.sendAlgorithm(req));
                await(() -> manager.status().pendingAlgorithms() == 0);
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
    void pushAllPublishesJxGyAndControl1128Packets() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                var receipt = manager.pushAll(new PushAllReq(
                        catalog.id(), "ALG_SIM_TEST", "all", null, null, null, null, 0, 0, 95.0, 1.5, 90.0,
                        "normal", false, true, true, new ControlConfig(1, null, null, null, null, 32), 1793870000000000L, null
                ));
                assertEquals(3, receipt.packets().size());
                assertEquals(3, peer.packets.size());
                assertEquals(3, receipt.totalGroups());
                assertEquals(1, receipt.mechanicalGroups());
                assertEquals(1, receipt.processGroups());
                assertEquals(1, receipt.controlGroups());

                boolean hasJx = false, hasGy = false, hasCtrl = false;
                for (String body : peer.packets) {
                    JsonNode node = mapper.readTree(body);
                    assertTrue(node.isObject());
                    if (node.has("SUB_A")) {
                        hasJx = true;
                        var comp = node.at("/SUB_A/COMP_A");
                        assertEquals(0, comp.at("/health_state").asInt());
                        assertEquals(0, comp.at("/fault_alarm_flag").asInt());
                        assertEquals(95.0, comp.at("/jx_score").asDouble());
                        assertEquals(1.5, comp.at("/dq_score").asDouble());
                        assertEquals(2, comp.at("/vib_feature").size());
                        assertTrue(comp.path("vib_feature_code_lst").isMissingNode());
                    } else if (node.has("SUB_B")) {
                        hasGy = true;
                        var comp = node.at("/SUB_B/COMP_B");
                        assertTrue(comp.at("/health_state").isMissingNode());
                        assertTrue(comp.at("/fault_alarm_flag").isMissingNode());
                        assertEquals(90.0, comp.at("/gy_score").asDouble());
                        assertEquals(1, comp.at("/gy_feature").size());
                        assertTrue(comp.path("gy_feature_code_lst").isMissingNode());
                        assertEquals("PLC_P", node.at("/SUB_B/feature_importance/feature_name_lst/0").asText());
                        assertEquals(1.0, node.at("/SUB_B/feature_importance/feature_importance_lst/0").asDouble());
                    } else if (node.has("process_ctrl")) {
                        hasCtrl = true;
                        var ctrl = node.at("/process_ctrl/FTGT_process");
                        assertEquals(1, ctrl.at("/ctrl_para_state").asInt());
                        assertEquals(4, ctrl.at("/ctrl_para_name").size());
                        assertEquals(32, ctrl.at("/ctrl_para_template_sample_weight").size());
                    }
                }
                assertTrue(hasJx && hasGy && hasCtrl);

                // Standalone control mode
                var ctrlReceipt = manager.pushAll(new PushAllReq(
                        catalog.id(), "ALG_SIM_TEST", "control", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                        "normal", false, true, true, null, 1793870000001000L, null
                ));
                assertEquals(1, ctrlReceipt.packets().size());
                assertEquals("process/v1/algorithm/ALG_SIM_TEST/control/result/up", ctrlReceipt.topics().getFirst());
                assertEquals(1, ctrlReceipt.controlGroups());
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void loopPublishesAllThreeTracksPeriodicallyAndStops() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                var loop = manager.startLoop(new LoopReq(
                        catalog.id(), "ALG_LOOP", 80, 0, 0, 95.0, 90.0, "normal", false
                ));
                assertTrue(loop.running());
                await(() -> manager.loopStatus().packetsSent() >= 3);
                var stopped = manager.stopLoop();
                assertFalse(stopped.running());
                assertFalse(manager.loopStatus().running());
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void defaultBaselineCatalogLoads9Subsystems86Groups767FeaturesAndBuildsValid1128Payloads() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper));
        var catalog = algorithms.defaultCatalog();
        assertNotNull(catalog);
        assertEquals(86, catalog.groups().size());
        int totalFeatures = catalog.groups().stream().mapToInt(g -> g.features().size()).sum();
        assertEquals(767, totalFeatures);
        long mechGroups = catalog.groups().stream().filter(g -> !AlgorithmManager.isPlcGroup(g)).count();
        long gyGroups = catalog.groups().stream().filter(AlgorithmManager::isPlcGroup).count();
        assertEquals(39, mechGroups);
        assertEquals(47, gyGroups);

        // Verify all 9 subsystems are populated
        long distinctSubsystems = catalog.groups().stream().map(g -> g.effectiveSubsystemCode()).distinct().count();
        assertEquals(9, distinctSubsystems);

        var packets = algorithms.buildAllPackets(new PushAllReq(
                catalog.id(), "ALG_1128", "all", null, null, null, null, 0, 0, 94.5, 0.0, 91.0,
                "normal", false, true, true, null, 1795763148546158L, null
        ), 1795763148546158L);
        assertEquals(3, packets.size());
        for (var p : packets) {
            byte[] json = mapper.writeValueAsBytes(p.payload());
            assertTrue(json.length < 1_048_576, p.topic() + " 报文应小于 1 MiB, 实际: " + json.length);
        }

        JsonNode jxNode = mapper.valueToTree(packets.get(0).payload());
        assertTrue(jxNode.has("CNFS"));
        JsonNode h202Jx = jxNode.at("/CNFS/H202");
        assertEquals(13, h202Jx.at("/vib_feature").size());
        assertTrue(h202Jx.path("vib_feature_code_lst").isMissingNode());
        assertEquals(6, h202Jx.at("/current_feature").size());
        assertEquals(6, h202Jx.at("/voltage_feature").size());
        assertEquals(10, h202Jx.at("/top10_v2v").size());

        // Verify synced group sizes and short-type mappings (P251: vib 26 + temp 4, V126: ae 7, B308: pressure 2)
        assertEquals(26, jxNode.at("/FILT/P251/vib_feature").size());
        assertEquals(4, jxNode.at("/FILT/P251/temp_feature").size());
        assertEquals(7, jxNode.at("/CAS/V126/ae_feature").size());
        assertEquals(2, jxNode.at("/NPCS/B308/pressure_feature").size());
        assertEquals(7, jxNode.at("/FTGT/P261/noise_feature").size());

        JsonNode gyNode = mapper.valueToTree(packets.get(1).payload());
        assertEquals(3, gyNode.at("/CNFS/H202/gy_feature").size(), "H202 PLC 特征数应与 wd-process 一致为 3");
        assertTrue(gyNode.at("/CNFS/H202/gy_feature_code_lst").isMissingNode());
        assertTrue(gyNode.at("/CNFS/feature_importance/feature_name_lst").size() > 0);
        assertTrue(gyNode.at("/FTGT/CALCINER/gy_score").isMissingNode(), "CALCINER 不应包含 gy_score");

        // Verify un-triggered correlation and importance produce empty arrays
        var noExtraPackets = algorithms.buildAllPackets(new PushAllReq(
                catalog.id(), "ALG_1128", "all", null, null, null, null, 0, 0, 94.5, 0.0, 91.0,
                "normal", false, false, false, null, 1795763151247787L, null
        ), 1795763151247787L);
        JsonNode noCorrH202 = mapper.valueToTree(noExtraPackets.get(0).payload()).at("/CNFS/H202");
        assertEquals(0, noCorrH202.at("/correlate_v2v").size());
        assertEquals(0, noCorrH202.at("/top10_v2v").size());
        assertEquals(25, noCorrH202.at("/correlate_v2v_name_lst").size());

        JsonNode noImpCnfs = mapper.valueToTree(noExtraPackets.get(1).payload()).at("/CNFS/feature_importance");
        assertEquals(0, noImpCnfs.at("/feature_name_lst").size());
        assertEquals(0, noImpCnfs.at("/feature_importance_lst").size());
    }

    @Test
    void componentFaultConfigAppliesAndFollowsTimingLifecycle() throws Exception {
        try (Fixture f = new Fixture()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());

            var faultA = new ComponentFaultConfig(3, 1, 5, 10, 25.0);
            var faultB = new ComponentFaultConfig(null, null, 0, 15, 38.0);

            var req = new PushAllReq(
                    catalog.id(), "ALG_SIM", "all", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                    "normal", false, true, true, null, 1793870000000000L,
                    Map.of("COMP_A", faultA, "COMP_B", faultB)
            );

            // t = 0s: COMP_A 尚未到达 5s 延迟 -> 正常; COMP_B 立即生效 -> 异常 (严格无 health_state/fault_alarm_flag)
            var packetsT0 = algorithms.buildAllPackets(req, 1793870000000000L, 0L);
            for (var p : packetsT0) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(0, root.at("/SUB_A/COMP_A/health_state").asInt(), "t=0时未到5s延迟，应为正常");
                    assertEquals(0, root.at("/SUB_A/COMP_A/fault_alarm_flag").asInt());
                    assertEquals(95.0, root.at("/SUB_A/COMP_A/jx_score").asDouble());
                } else if (p.topic().contains("/gy/")) {
                    assertTrue(root.at("/SUB_B/COMP_B/health_state").isMissingNode());
                    assertTrue(root.at("/SUB_B/COMP_B/fault_alarm_flag").isMissingNode());
                    assertEquals(38.0, root.at("/SUB_B/COMP_B/gy_score").asDouble());
                }
            }

            // t = 6s: COMP_A 处于触发期 (5s~15s) -> 报警 fault_alarm_flag=1, health_state=3, jx_score=25.0
            var packetsT6 = algorithms.buildAllPackets(req, 1793870000006000L, 6L);
            for (var p : packetsT6) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(3, root.at("/SUB_A/COMP_A/health_state").asInt());
                    assertEquals(1, root.at("/SUB_A/COMP_A/fault_alarm_flag").asInt());
                    assertEquals(25.0, root.at("/SUB_A/COMP_A/jx_score").asDouble());
                }
            }

            // t = 20s: COMP_A (5s+10s=15s) 和 COMP_B (0s+15s=15s) 均已超过持续时间 -> 自动自愈恢复正常
            var packetsT20 = algorithms.buildAllPackets(req, 1793870000020000L, 20L);
            for (var p : packetsT20) {
                JsonNode root = mapper.valueToTree(p.payload());
                if (p.topic().contains("/jx/")) {
                    assertEquals(0, root.at("/SUB_A/COMP_A/health_state").asInt(), "超过持续时间后应自愈恢复");
                    assertEquals(0, root.at("/SUB_A/COMP_A/fault_alarm_flag").asInt());
                    assertEquals(95.0, root.at("/SUB_A/COMP_A/jx_score").asDouble());
                } else if (p.topic().contains("/gy/")) {
                    assertTrue(root.at("/SUB_B/COMP_B/health_state").isMissingNode());
                    assertEquals(90.0, root.at("/SUB_B/COMP_B/gy_score").asDouble());
                }
            }
        }
    }

    @Test
    void validatesProducerCodeFaultFlagFeatureTypesAndBaselineIntegrity() throws Exception {
        // Short & long DAQ feature type mapping
        assertEquals("vib_feature", AlgorithmManager.daqTypeToField("vib"));
        assertEquals("vib_feature", AlgorithmManager.daqTypeToField("vibration"));
        assertEquals("ae_feature", AlgorithmManager.daqTypeToField("ae"));
        assertEquals("ae_feature", AlgorithmManager.daqTypeToField("acoustic_emission"));
        assertEquals("ae_feature", AlgorithmManager.daqTypeToField("leak"));
        assertEquals("pressure_feature", AlgorithmManager.daqTypeToField("pressure"));
        assertEquals("pressure_feature", AlgorithmManager.daqTypeToField("differential_pressure"));
        assertEquals("temp_feature", AlgorithmManager.daqTypeToField("temp"));
        assertEquals("temp_feature", AlgorithmManager.daqTypeToField("temperature"));
        assertEquals("current_feature", AlgorithmManager.daqTypeToField("current"));
        assertEquals("voltage_feature", AlgorithmManager.daqTypeToField("voltage"));
        assertEquals("noise_feature", AlgorithmManager.daqTypeToField("noise"));

        // producerCode validation rejects PLATFORM and invalid patterns
        assertThrows(IllegalArgumentException.class, () -> AlgorithmManager.validateProducerCode("PLATFORM"));
        assertThrows(IllegalArgumentException.class, () -> AlgorithmManager.validateProducerCode("123_BAD"));
        assertThrows(IllegalArgumentException.class, () -> AlgorithmManager.validateProducerCode("BAD/CODE"));
        assertEquals("ALGO_SIM", AlgorithmManager.validateProducerCode("ALGO_SIM"));

        var algorithms = new AlgorithmManager(new PlatformManager(mapper));
        var catalog = algorithms.defaultCatalog();
        assertNotNull(catalog);

        // PushAll rejects producerCode = PLATFORM
        assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                catalog.id(), "PLATFORM", "jx", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                "normal", false, false, false, null, 1795763148546158L, null
        ), 1795763148546158L));

        // Plan rejects faultAlarmFlag > 1
        try (Fixture f = new Fixture()) {
            var loaded = algorithms.load(f.request());
            var group = loaded.groups().stream().filter(g -> g.algorithmCode().equals("ALG_A")).findFirst().orElseThrow();
            Plan badFlag = new Plan(loaded.id(), group.key(), "ALG_SIM", 0, true, true, 0, 2,
                    List.of(new Rule("20", "peak", "1", 0.0), new Rule("10", "rms", "1", 0.0)), 95.0);
            assertThrows(IllegalArgumentException.class, () -> algorithms.validate(badFlag, "DAQ_A", Set.of("P")));
        }

        // Baseline assets JSON integrity: 16 collectors (8 DAQ + 8 subsystem PLC), 507 points (410 PLC)
        try (var in = getClass().getResourceAsStream("/static/baseline_assets.json")) {
            assertNotNull(in);
            JsonNode assets = mapper.readTree(in);
            assertEquals(16, assets.path("collectors").size());
            assertEquals(507, assets.path("points").size());
            Set<String> expectedPlcCollectors = Set.of(
                    "PLC_CNFS", "PLC_OAFS", "PLC_ACFS", "PLC_WSFS",
                    "PLC_RSFS", "PLC_FILT", "PLC_FTGT", "PLC_CAS"
            );
            Set<String> actualPlcCollectors = new HashSet<>();
            long daqCollectorCount = 0;
            for (JsonNode c : assets.path("collectors")) {
                if ("plc".equals(c.path("type").asText())) {
                    actualPlcCollectors.add(c.path("code").asText());
                } else if ("daq".equals(c.path("type").asText())) {
                    daqCollectorCount++;
                }
            }
            assertEquals(8, daqCollectorCount);
            assertEquals(expectedPlcCollectors, actualPlcCollectors);
            long plcPoints = 0;
            for (JsonNode pt : assets.path("points")) {
                if (expectedPlcCollectors.contains(pt.path("collectorCode").asText())) plcPoints++;
            }
            assertEquals(410, plcPoints);
        }

        // Baseline algorithms seq ordering integrity: 0-based contiguous per (component, type) for DAQ and per component for PLC
        int totalFeatures = 0;
        for (var g : catalog.groups()) {
            totalFeatures += g.features().size();
            if (AlgorithmManager.isPlcGroup(g)) {
                List<Integer> seqs = g.features().stream().map(Feature::seq).sorted().toList();
                for (int i = 0; i < seqs.size(); i++) {
                    assertEquals(i, seqs.get(i), "PLC group " + g.key() + " seq must be contiguous 0..N-1");
                }
                for (var f : g.features()) {
                    assertEquals("process", f.type(), "PLC feature " + f.code() + " must use unified type=process");
                }
            } else {
                Map<String, List<Integer>> byType = new HashMap<>();
                for (var f : g.features()) {
                    byType.computeIfAbsent(f.type(), k -> new ArrayList<>()).add(f.seq());
                }
                for (var e : byType.entrySet()) {
                    List<Integer> seqs = e.getValue().stream().sorted().toList();
                    for (int i = 0; i < seqs.size(); i++) {
                        assertEquals(i, seqs.get(i), "DAQ group " + g.key() + " type " + e.getKey() + " seq must be contiguous 0..M-1");
                    }
                }
            }
        }
        assertEquals(86, catalog.groups().size());
        assertEquals(767, totalFeatures);
        try (var algIn = getClass().getResourceAsStream("/static/baseline_algorithms.json")) {
            assertNotNull(algIn);
            JsonNode algRoot = mapper.readTree(algIn);
            int plcBindings = 0;
            for (JsonNode gNode : algRoot.path("groups")) {
                if ("plc".equals(gNode.path("sourceType").asText())) {
                    for (JsonNode fNode : gNode.path("features")) {
                        plcBindings += fNode.path("points").size();
                    }
                }
            }
            assertEquals(130, plcBindings);
        }

        var v116Group = catalog.groups().stream().filter(g -> "FILT|V116|PROCESS_ANALYSIS_V1".equals(g.key())).findFirst().orElseThrow();
        assertTrue(v116Group.features().stream().anyMatch(f -> "V116_PRES".equals(f.code()) && f.seq() == 0));
        assertTrue(v116Group.features().stream().anyMatch(f -> "V116_LVL".equals(f.code()) && f.seq() == 1));
        var v113Group = catalog.groups().stream().filter(g -> "FILT|V113|PROCESS_ANALYSIS_V1".equals(g.key())).findFirst().orElseThrow();
        assertTrue(v113Group.features().stream().anyMatch(f -> "V113_PRES".equals(f.code()) && f.seq() == 0));
        assertTrue(v113Group.features().stream().anyMatch(f -> "V113_LVL".equals(f.code()) && f.seq() == 1));

        var f323Group = catalog.groups().stream().filter(g -> "FTGT|F323|MECHANICAL_ANALYSIS_V1".equals(g.key())).findFirst().orElseThrow();
        assertTrue(f323Group.features().stream().anyMatch(f -> "F323_VIB_RMS".equals(f.code()) && f.seq() == 1));
        assertTrue(f323Group.features().stream().noneMatch(f -> "P323_VIB_RMS".equals(f.code())));

        for (String bucket : List.of("H202", "H204", "H206", "H208", "H210", "H212")) {
            var bucketGroup = catalog.groups().stream()
                    .filter(g -> ("FEED|" + bucket + "|PROCESS_ANALYSIS_V1").equals(g.key()))
                    .findFirst().orElseThrow();
            assertEquals(List.of(bucket + "_FLW_DEV", bucket + "_SPD", bucket + "_SPD_DEV_RATE"),
                    bucketGroup.features().stream().map(Feature::code).toList());
            double flwDevVal = algorithms.generateFeatureValue(bucketGroup.features().get(0), 0, false);
            double spdVal = algorithms.generateFeatureValue(bucketGroup.features().get(1), 0, false);
            double devRateVal = algorithms.generateFeatureValue(bucketGroup.features().get(2), 0, false);
            assertTrue(flwDevVal < 10.0, bucket + "_FLW_DEV normal value should be realistic deviation, got " + flwDevVal);
            assertEquals(960.0, spdVal, 1e-6);
            assertTrue(devRateVal < 10.0, bucket + "_SPD_DEV_RATE normal value should not match 960 rpm, got " + devRateVal);
        }

        // Live sync without /seq in FeatureVO preserves 1128 seq order even when new IDs (20283) sort after old IDs (4502)
        HttpServer seqServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            seqServer.createContext("/collectors", e -> writeJson(e, "[{\"id\":1,\"code\":\"CAB03_R01_10K\",\"type\":\"daq\"}]"));
            seqServer.createContext("/points", e -> writeJson(e, "[{\"id\":70,\"collectorId\":1,\"code\":\"F323_FILTER_ACC\"}]"));
            seqServer.createContext("/devices", e -> writeJson(e, "[{\"id\":3,\"code\":\"FTGT\",\"name\":\"炉尾气处理系统\"}]"));
            seqServer.createContext("/components", e -> writeJson(e, "[{\"id\":45,\"deviceId\":3,\"code\":\"F323\",\"subsystemCode\":\"FTGT\",\"subsystemName\":\"炉尾气处理系统\"}]"));
            seqServer.createContext("/features", e -> writeJson(e, "["
                    + "{\"id\":4501,\"deviceId\":3,\"componentId\":45,\"sourceType\":\"daq\",\"type\":\"vib\",\"code\":\"F323_VIB_SEV\",\"name\":\"振动烈度\",\"points\":[]},"
                    + "{\"id\":4502,\"deviceId\":3,\"componentId\":45,\"sourceType\":\"daq\",\"type\":\"vib\",\"code\":\"F323_VIB_PK_F\",\"name\":\"振动峰值因子\",\"points\":[]},"
                    + "{\"id\":20283,\"deviceId\":3,\"componentId\":45,\"sourceType\":\"daq\",\"type\":\"vib\",\"code\":\"F323_VIB_RMS\",\"name\":\"振动有效值\",\"points\":[]}"
                    + "]"));
            seqServer.start();
            var livePlatform = new PlatformReq("http://127.0.0.1:" + seqServer.getAddress().getPort(), null, "/collectors", "/points", Map.of());
            var loadedF323 = algorithms.load(new CatalogReq(livePlatform, "/devices", "/components", "/features"));
            var f323Live = loadedF323.groups().getFirst();
            assertEquals(List.of("F323_VIB_SEV", "F323_VIB_RMS", "F323_VIB_PK_F"),
                    f323Live.features().stream().map(Feature::code).toList());
            assertEquals(List.of(0, 1, 2), f323Live.features().stream().map(Feature::seq).toList());
        } finally {
            seqServer.stop(0);
        }
    }

    @Test
    void diagOnlyPlanWithEmptyRulesSucceedsAndRecordsAccurateBatchFlags() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());
            var group = catalog.groups().stream().filter(g -> g.algorithmCode().equals("ALG_A")).findFirst().orElseThrow();
            Plan diagOnly = new Plan(catalog.id(), group.key(), "ALG_SIM", 0, false, true, 2, 1, List.of(), 45.0);

            var input = mapper.readTree("{\"ts\":1791600000000010,\"fields\":[\"P\"],\"values\":[[-3,4]]}");
            var packets = algorithms.packets(diagOnly, "DAQ_A", input);
            assertEquals(1, packets.size());
            JsonNode comp = mapper.valueToTree(packets.getFirst().payload()).at("/SUB_A/COMP_A");
            assertEquals(2, comp.at("/health_state").asInt());
            assertEquals(1, comp.at("/fault_alarm_flag").asInt());
            assertTrue(comp.path("vib_feature").isMissingNode(), "sendFeature=false 时不应输出特征数组");

            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                manager.start(List.of(raw(diagOnly, 1)));
                await(() -> manager.status().pendingAlgorithms() == 0 && manager.status().runs().getFirst().state().equals("stopped"));
                var batch = manager.batches().getFirst();
                assertFalse(batch.featurePublished());
                assertTrue(batch.diagPublished());
                assertEquals("confirmed", batch.state());
            } finally {
                manager.disconnect();
            }
        }
    }

    @Test
    void buildAllPacketsFailsFastOnUnknownModeOrMissingTargetAndLoopReqValidatesUpfront() throws Exception {
        try (Fixture f = new Fixture(); WorkbenchTest.FakeBroker peer = new WorkbenchTest.FakeBroker()) {
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var catalog = algorithms.load(f.request());

            assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                    catalog.id(), "ALG_SIM", "bogus_mode", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                    "normal", false, false, false, null, 1795763148546158L, null
            ), 1795763148546158L));
            assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                    catalog.id(), "ALG_SIM", "device", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                    "normal", false, false, false, null, 1795763148546158L, null
            ), 1795763148546158L));
            assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                    catalog.id(), "ALG_SIM", "selected", null, null, null, List.of(), 0, 0, 95.0, 0.0, 90.0,
                    "normal", false, false, false, null, 1795763148546158L, null
            ), 1795763148546158L));

            // Substring fault key "COMP" must NOT false-positive match "COMP_A"
            var packets = algorithms.buildAllPackets(new PushAllReq(
                    catalog.id(), "ALG_SIM", "jx", null, null, null, null, 0, 0, 95.0, 0.0, 90.0,
                    "normal", false, false, false, null, 1795763148546158L,
                    Map.of("COMP", new ComponentFaultConfig(3, 1, 0, 0, 10.0))
            ), 1795763148546158L);
            assertEquals(0, mapper.valueToTree(packets.getFirst().payload()).at("/SUB_A/COMP_A/health_state").asInt());

            // LoopReq upfront validation
            var manager = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1", peer.port(), null, null, false));
                // interval < 50ms rejected
                assertThrows(IllegalArgumentException.class, () -> manager.startLoop(new LoopReq(
                        catalog.id(), "ALG_LOOP", 1000, 10, 50, 1000, true, 0, 0, 95.0, 0.0, 90.0, "normal", false, true, true, null, null
                )));
                // producerCode = PLATFORM rejected
                assertThrows(IllegalArgumentException.class, () -> manager.startLoop(new LoopReq(
                        catalog.id(), "PLATFORM", 1000, 1000, 50, 1000, true, 0, 0, 95.0, 0.0, 90.0, "normal", false, true, true, null, null
                )));
                // nonexistent catalogId rejected
                assertThrows(IllegalArgumentException.class, () -> manager.startLoop(new LoopReq(
                        "nonexistent-catalog", "ALG_LOOP", 1000, 1000, 50, 1000, true, 0, 0, 95.0, 0.0, 90.0, "normal", false, true, true, null, null
                )));
                // invalid ControlConfig rejected
                assertThrows(IllegalArgumentException.class, () -> manager.startLoop(new LoopReq(
                        catalog.id(), "ALG_LOOP", 1000, 1000, 50, 1000, true, 0, 0, 95.0, 0.0, 90.0, "normal", false, true, true,
                        new ControlConfig(0, List.of("A"), List.of(1.0), List.of(5.0), List.of(2.0), 10), null
                )));
                assertFalse(manager.loopStatus().running());
            } finally {
                manager.disconnect();
            }
        }
    }

    private static void writeJson(HttpExchange e, String json) throws IOException {
        byte[] bytes = ("{\"code\":200,\"data\":" + json + "}").getBytes(StandardCharsets.UTF_8);
        e.sendResponseHeaders(200, bytes.length);
        e.getResponseBody().write(bytes);
        e.close();
    }

    void await(BooleanSupplier condition) {
        assertTimeoutPreemptively(Duration.ofSeconds(8), () -> {
            while (!condition.getAsBoolean()) Thread.sleep(10);
        });
    }
}
