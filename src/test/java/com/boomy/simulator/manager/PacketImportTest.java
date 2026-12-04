package com.boomy.simulator.manager;

import com.boomy.simulator.controller.ExperimentController;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketInspection;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopReq;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopsStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReceipt;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReq;
import com.boomy.simulator.model.Models.BrokerReq;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PacketImportTest {
    private static final Path DEMO_DIR = Path.of("/Users/pandahi/IdeaProjects/boomy/wd-process/inputs/1128");
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode readDemoOrFail(String fileName) throws Exception {
        Path p = DEMO_DIR.resolve(fileName);
        assertTrue(Files.exists(p), "Demo fixture should exist (read-only): " + p);
        return mapper.readTree(Files.readString(p));
    }

    @Test
    void inspectsAllFiveReal1128DemosPreservingPartialStructureAndTimestampSemantics() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);

        // 1. Partial Board/DAQ jx demo (with correlation): CNFS H202..H212, H206..H212 omit voltage_feature
        JsonNode jxCorr = readDemoOrFail("状态表征算法输出demo1795757470245420.json");
        long origJxTs = jxCorr.at("/CNFS/H202/timestamp").asLong();

        CustomPacketInspection jxRefreshed = importer.inspect(new CustomPacketReq(
                "auto", null, null, null, null, true, "jx_corr.json", jxCorr
        ));
        assertEquals("jx", jxRefreshed.detectedKind());
        assertEquals("process/v1/algorithm/ALGO_SIM/jx/result/up", jxRefreshed.topic());
        assertEquals(SimulationManager.MAX_ALGORITHM_BYTES, jxRefreshed.maxBytes());
        assertTrue(jxRefreshed.bytes() > 0 && jxRefreshed.bytes() < jxRefreshed.maxBytes());
        assertTrue(jxRefreshed.rewrittenTimestamp());
        assertNotEquals(origJxTs, jxRefreshed.timestampUs());
        assertEquals(List.of("CNFS"), jxRefreshed.subsystems());
        assertEquals(6, jxRefreshed.componentCount());
        // Partial preservation: H202 has voltage_feature, H206..H212 must NOT have voltage_feature invented
        assertTrue(jxRefreshed.payload().at("/CNFS/H202/voltage_feature").isArray());
        assertTrue(jxRefreshed.payload().at("/CNFS/H206/voltage_feature").isMissingNode());
        assertTrue(jxRefreshed.payload().at("/CNFS/H208/voltage_feature").isMissingNode());
        assertTrue(jxRefreshed.payload().at("/CNFS/H210/voltage_feature").isMissingNode());
        assertTrue(jxRefreshed.payload().at("/CNFS/H212/voltage_feature").isMissingNode());
        assertTrue(jxRefreshed.payload().at("/FILT").isMissingNode(), "Must not invent missing subsystems");
        assertTrue(jxRefreshed.warnings().stream().anyMatch(w -> w.contains("CNFS") && w.contains("6/39")));
        assertTrue(jxRefreshed.warnings().stream().anyMatch(w -> w.contains("voltage_feature") && w.contains("H206")));

        // Verbatim mode (rewriteTimestamp = false)
        CustomPacketInspection jxVerbatim = importer.inspect(new CustomPacketReq(
                "auto", null, "BOARD_01", null, null, false, "jx_corr.json", jxCorr
        ));
        assertFalse(jxVerbatim.rewrittenTimestamp());
        assertEquals(origJxTs, jxVerbatim.timestampUs());
        assertEquals(origJxTs, jxVerbatim.payload().at("/CNFS/H202/timestamp").asLong());
        assertEquals("process/v1/algorithm/BOARD_01/jx/result/up", jxVerbatim.topic());
        assertEquals(jxCorr, jxVerbatim.payload());

        // 2. Partial Board/DAQ jx demo (untriggered correlation)
        JsonNode jxNoCorr = readDemoOrFail("状态表征算法输出demo1795757469004913（未触发相关系数计算）.json");
        CustomPacketInspection jxNoCorrIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, null, null, true, "jx_nocorr.json", jxNoCorr
        ));
        assertEquals("jx", jxNoCorrIns.detectedKind());
        assertEquals(0, jxNoCorrIns.payload().at("/CNFS/H202/correlate_v2v").size());
        assertEquals(0, jxNoCorrIns.payload().at("/CNFS/H202/top10_v2v").size());
        assertTrue(jxNoCorrIns.payload().at("/CNFS/H206/voltage_feature").isMissingNode());

        // 3. PLC gy demo (with feature_importance, which omits timestamp)
        JsonNode gyImp = readDemoOrFail("关键控制参数监测及重要度评估算法输出demo1795763148546158.json");
        CustomPacketInspection gyImpIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, null, null, true, "gy_imp.json", gyImp
        ));
        assertEquals("gy", gyImpIns.detectedKind());
        assertEquals("process/v1/algorithm/ALGO_SIM/gy/result/up", gyImpIns.topic());
        assertEquals(List.of("CNFS"), gyImpIns.subsystems());
        assertEquals(8, gyImpIns.componentCount());
        assertTrue(gyImpIns.rewrittenTimestamp());
        // feature_importance originally omitted timestamp -> MUST remain omitted!
        assertTrue(gyImpIns.payload().at("/CNFS/feature_importance/timestamp").isMissingNode(),
                "Must not add timestamp to feature_importance if originally omitted");
        assertEquals(23, gyImpIns.payload().at("/CNFS/feature_importance/feature_name_lst").size());
        assertTrue(gyImpIns.warnings().stream().anyMatch(w -> w.contains("8/47")));

        // 4. PLC gy demo (empty feature_importance)
        JsonNode gyEmpty = readDemoOrFail("关键控制参数监测及重要度评估算法输出demo1795763151247787(无重要度输出).json");
        CustomPacketInspection gyEmptyIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, null, null, true, "gy_empty.json", gyEmpty
        ));
        assertEquals("gy", gyEmptyIns.detectedKind());
        assertEquals(0, gyEmptyIns.payload().at("/CNFS/feature_importance/feature_name_lst").size());
        assertTrue(gyEmptyIns.payload().at("/CNFS/feature_importance/timestamp").isMissingNode());

        // 5. Intelligent control demo
        JsonNode ctrl = readDemoOrFail("智能调控模块算法输出demo1795745921829503.json");
        long origCtrlTs = ctrl.at("/process_ctrl/FTGT_process/timestamp").asLong();
        CustomPacketInspection ctrlIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, null, null, true, "control.json", ctrl
        ));
        assertEquals("control", ctrlIns.detectedKind());
        assertEquals("process/v1/algorithm/ALGO_SIM/control/result/up", ctrlIns.topic());
        assertEquals(List.of("FTGT"), ctrlIns.subsystems());
        assertEquals(1, ctrlIns.componentCount());
        assertTrue(ctrlIns.rewrittenTimestamp());
        assertNotEquals(origCtrlTs, ctrlIns.payload().at("/process_ctrl/FTGT_process/timestamp").asLong());
        assertEquals(2000, ctrlIns.payload().at("/process_ctrl/FTGT_process/ctrl_para_template_sample_weight").size());
    }

    @Test
    void inspectsRawDaqAndRawPlcAndShiftsPlcTimestampsPreservingIntervals() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);

        // Raw DAQ without ts -> ts stays omitted even with rewriteTimestamp=true
        JsonNode rawDaqNoTs = mapper.readTree("{\"interval\":5,\"tsMode\":-1,\"fields\":[\"AE_1\"],\"values\":[[1.1,2.2,3.3]]}");
        CustomPacketInspection daqIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, "CAB05_R02_200K", null, true, "daq.json", rawDaqNoTs
        ));
        assertEquals("raw_daq", daqIns.detectedKind());
        assertEquals("process/v1/collector/CAB05_R02_200K/telemetry/up", daqIns.topic());
        assertFalse(daqIns.rewrittenTimestamp());
        assertTrue(daqIns.payload().path("ts").isMissingNode());

        // Raw PLC with timestamps[] -> shifts preserving exact intervals (50000us)
        JsonNode rawPlc = mapper.readTree("{\"ts\":1000000,\"timestamps\":[1000000,1050000,1100000],\"fields\":[\"P1\",\"P2\"],\"values\":[[1,2,3],[4,5,6]]}");
        CustomPacketInspection plcIns = importer.inspect(new CustomPacketReq(
                "auto", null, null, "PLC_MAIN", null, true, "plc.json", rawPlc
        ));
        assertEquals("raw_plc", plcIns.detectedKind());
        assertEquals("process/v1/collector/PLC_MAIN/telemetry/up", plcIns.topic());
        assertTrue(plcIns.rewrittenTimestamp());
        JsonNode shifted = plcIns.payload().get("timestamps");
        assertEquals(3, shifted.size());
        assertEquals(50000L, shifted.get(1).asLong() - shifted.get(0).asLong());
        assertEquals(50000L, shifted.get(2).asLong() - shifted.get(1).asLong());
        assertEquals(shifted.get(0).asLong(), plcIns.payload().get("ts").asLong());
        assertEquals(shifted.get(2).asLong(), plcIns.timestampUs());
    }

    @Test
    void enforcesValidationRulesAndOneMiBCap() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);

        // producerCode = PLATFORM rejected
        JsonNode validJx = mapper.readTree("{\"CNFS\":{\"H202\":{\"timestamp\":1795757470245420,\"jx_score\":95.0}}}");
        assertThrows(IllegalArgumentException.class, () -> importer.inspect(new CustomPacketReq(
                "jx", null, "PLATFORM", null, null, false, null, validJx
        )));

        // Unpaired health_state without fault_alarm_flag rejected
        JsonNode unpairedJx = mapper.readTree("{\"CNFS\":{\"H202\":{\"timestamp\":1795757470245420,\"health_state\":1}}}");
        assertThrows(IllegalArgumentException.class, () -> importer.inspect(new CustomPacketReq(
                "jx", null, "ALGO_SIM", null, null, false, null, unpairedJx
        )));

        // Control with lower > upper rejected
        JsonNode badCtrl = mapper.readTree("""
                {"process_ctrl":{"FTGT_process":{
                  "timestamp":1795745921829503,
                  "ctrl_para_state":1,
                  "ctrl_para_name":["PLC_FTGT_AIR_FLOW_SET_1","PLC_FTGT_SCR_SPD_SET_1","PLC_FTGT_OPEN_PCT_1","PLC_FTGT_OPEN_PCT_3"],
                  "ctrl_para_present":[1,1,1,1],
                  "ctrl_para_lower":[2,1,1,1],
                  "ctrl_para_upper":[1,2,2,2]
                }}}""");
        assertThrows(IllegalArgumentException.class, () -> importer.inspect(new CustomPacketReq(
                "control", null, "ALGO_SIM", null, null, false, null, badCtrl
        )));

        // gy feature_importance mismatched lengths rejected
        JsonNode badGy = mapper.readTree("""
                {"CNFS":{
                  "H202":{"timestamp":1795763148546158,"gy_score":90.0},
                  "feature_importance":{"feature_name_lst":["A","B"],"feature_importance_lst":[0.5]}
                }}""");
        assertThrows(IllegalArgumentException.class, () -> importer.inspect(new CustomPacketReq(
                "gy", null, "ALGO_SIM", null, null, false, null, badGy
        )));

        // Algorithm payload > 1 MiB rejected
        ObjectNode hugeJx = (ObjectNode) validJx.deepCopy();
        ((ObjectNode) hugeJx.at("/CNFS/H202")).put("padding", "x".repeat(1_050_000));
        assertThrows(IllegalArgumentException.class, () -> importer.inspect(new CustomPacketReq(
                "jx", null, "ALGO_SIM", null, null, false, null, hugeJx
        )));
    }

    @Test
    void publishesDemoPacketsOverMqttAndExposesHttpEndpoints() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new ExperimentController(algorithms, simulation, new VerificationManager(mapper), importer)
        ).build();

        JsonNode jxCorr = readDemoOrFail("状态表征算法输出demo1795757470245420.json");
        JsonNode gyImp = readDemoOrFail("关键控制参数监测及重要度评估算法输出demo1795763148546158.json");
        JsonNode ctrl = readDemoOrFail("智能调控模块算法输出demo1795745921829503.json");

        // HTTP inspect without MQTT broker
        String inspectBody = mapper.writeValueAsString(Map.of(
                "kind", "auto",
                "producerCode", "BOARD_DEMO",
                "rewriteTimestamp", true,
                "fileName", "jx.json",
                "payload", jxCorr
        ));
        mvc.perform(post("/api/v1/packets/inspect")
                        .header("Host", "127.0.0.1:19090")
                        .header("Origin", "http://127.0.0.1:19090")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(inspectBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.detectedKind").value("jx"))
                .andExpect(jsonPath("$.data.topic").value("process/v1/algorithm/BOARD_DEMO/jx/result/up"))
                .andExpect(jsonPath("$.data.componentCount").value(6))
                .andExpect(jsonPath("$.data.rewrittenTimestamp").value(true));

        // Real MQTT wire delivery via FakeBroker for jx, gy, control
        try (WorkbenchTest.FakeBroker broker = new WorkbenchTest.FakeBroker()) {
            try {
                simulation.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));

                mvc.perform(post("/api/v1/packets/publish")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(inspectBody))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("confirmed"))
                        .andExpect(jsonPath("$.data.topic").value("process/v1/algorithm/BOARD_DEMO/jx/result/up"));

                CustomPacketReceipt gyReceipt = importer.publish(new CustomPacketReq(
                        "auto", null, "BOARD_DEMO", null, null, true, "gy.json", gyImp
                ));
                assertEquals("confirmed", gyReceipt.status());

                CustomPacketReceipt ctrlReceipt = importer.publish(new CustomPacketReq(
                        "auto", null, "BOARD_DEMO", null, null, false, "ctrl.json", ctrl
                ));
                assertEquals("confirmed", ctrlReceipt.status());

                assertEquals(3, broker.packets.size());
                assertTrue(broker.headers.stream().allMatch(h -> h == 0x32), "All publishes must be QoS 1 / retain=false");

                JsonNode deliveredJx = mapper.readTree(broker.packets.get(0));
                assertTrue(deliveredJx.at("/CNFS/H206/voltage_feature").isMissingNode());
                JsonNode deliveredGy = mapper.readTree(broker.packets.get(1));
                assertTrue(deliveredGy.at("/CNFS/feature_importance/timestamp").isMissingNode());
                JsonNode deliveredCtrl = mapper.readTree(broker.packets.get(2));
                assertEquals(ctrl.at("/process_ctrl/FTGT_process/timestamp").asLong(),
                        deliveredCtrl.at("/process_ctrl/FTGT_process/timestamp").asLong());
            } finally {
                simulation.disconnect();
            }
        }
    }

    @Test
    void perturbsAllThree1128FormatsAndRawCustomSafely() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);

        // 1. jx demo with correlate_v2v & top10_v2v + partial board + null element preservation
        ObjectNode jxBase = (ObjectNode) readDemoOrFail("状态表征算法输出demo1795757470245420.json");
        ((ArrayNode) jxBase.at("/CNFS/H202/vib_feature")).set(1, mapper.nullNode());
        ObjectNode jxCopy = jxBase.deepCopy();
        importer.perturbPayload("jx", jxCopy, 5.0);

        // Partial board preserved
        assertTrue(jxCopy.at("/CNFS/H206/voltage_feature").isMissingNode());
        assertTrue(jxCopy.at("/FILT").isMissingNode());
        // Null preserved inside feature array
        assertTrue(jxCopy.at("/CNFS/H202/vib_feature").get(1).isNull());
        // Immutable fields preserved
        assertEquals(jxBase.at("/CNFS/H202/health_state"), jxCopy.at("/CNFS/H202/health_state"));
        assertEquals(jxBase.at("/CNFS/H202/fault_alarm_flag"), jxCopy.at("/CNFS/H202/fault_alarm_flag"));
        assertEquals(jxBase.at("/CNFS/H202/data_len"), jxCopy.at("/CNFS/H202/data_len"));
        assertEquals(jxBase.at("/CNFS/H202/correlate_v2v_name_lst"), jxCopy.at("/CNFS/H202/correlate_v2v_name_lst"));
        assertEquals(0.0, jxCopy.at("/CNFS/H202/dq_score").asDouble(), 1e-9);
        double jxScore = jxCopy.at("/CNFS/H202/jx_score").asDouble();
        assertTrue(jxScore >= 0.0 && jxScore <= 100.0);

        // correlate_v2v symmetry, diagonal 1.0, range [-1, 1], top10_v2v consistency
        JsonNode matrix = jxCopy.at("/CNFS/H202/correlate_v2v");
        int n = matrix.size();
        assertEquals(19, n);
        for (int i = 0; i < n; i++) {
            assertEquals(1.0, matrix.get(i).get(i).asDouble(), 1e-9);
            for (int j = i + 1; j < n; j++) {
                double a = matrix.get(i).get(j).asDouble();
                double b = matrix.get(j).get(i).asDouble();
                assertEquals(a, b, 1e-9, "correlate_v2v must stay symmetric");
                assertTrue(a >= -1.0 && a <= 1.0);
            }
        }
        JsonNode top10 = jxCopy.at("/CNFS/H202/top10_v2v");
        JsonNode origTop10 = jxBase.at("/CNFS/H202/top10_v2v");
        assertEquals(origTop10.size(), top10.size());
        for (int k = 0; k < top10.size(); k++) {
            int r = top10.get(k).get(0).asInt();
            int c = top10.get(k).get(1).asInt();
            assertEquals(origTop10.get(k).get(0).asInt(), r);
            assertEquals(origTop10.get(k).get(1).asInt(), c);
            assertEquals(matrix.get(r).get(c).asDouble(), top10.get(k).get(2).asDouble(), 1e-9);
        }
        // Perturbed payload still passes inspect validation
        assertDoesNotThrow(() -> importer.inspect(new CustomPacketReq("jx", null, "ALGO_SIM", null, null, true, "jx.json", jxCopy)));

        // 2. gy demo with omitted feature_importance.timestamp
        ObjectNode gyBase = (ObjectNode) readDemoOrFail("关键控制参数监测及重要度评估算法输出demo1795763148546158.json");
        ObjectNode gyCopy = gyBase.deepCopy();
        importer.perturbPayload("gy", gyCopy, 5.0);
        assertTrue(gyCopy.at("/CNFS/feature_importance/timestamp").isMissingNode());
        assertEquals(gyBase.at("/CNFS/feature_importance/feature_name_lst"), gyCopy.at("/CNFS/feature_importance/feature_name_lst"));
        JsonNode fiWeights = gyCopy.at("/CNFS/feature_importance/feature_importance_lst");
        assertEquals(gyBase.at("/CNFS/feature_importance/feature_importance_lst").size(), fiWeights.size());
        for (JsonNode w : fiWeights) {
            assertTrue(w.asDouble() >= 0.0, "Non-negative baseline feature_importance must remain >= 0");
        }
        double gyScore = gyCopy.at("/CNFS/H202/gy_score").asDouble();
        assertTrue(gyScore >= 0.0 && gyScore <= 100.0);
        assertDoesNotThrow(() -> importer.inspect(new CustomPacketReq("gy", null, "ALGO_SIM", null, null, true, "gy.json", gyCopy)));

        // 3. control demo with high jitter (50%) -> present strictly clamped inside [lower, upper]
        ObjectNode ctrlBase = (ObjectNode) readDemoOrFail("智能调控模块算法输出demo1795745921829503.json");
        ObjectNode ctrlCopy = ctrlBase.deepCopy();
        importer.perturbPayload("control", ctrlCopy, 50.0);
        JsonNode ftgtBase = ctrlBase.at("/process_ctrl/FTGT_process");
        JsonNode ftgtCopy = ctrlCopy.at("/process_ctrl/FTGT_process");
        assertEquals(ftgtBase.get("ctrl_para_state"), ftgtCopy.get("ctrl_para_state"));
        assertEquals(ftgtBase.get("ctrl_para_name"), ftgtCopy.get("ctrl_para_name"));
        assertEquals(ftgtBase.get("ctrl_para_lower"), ftgtCopy.get("ctrl_para_lower"));
        assertEquals(ftgtBase.get("ctrl_para_upper"), ftgtCopy.get("ctrl_para_upper"));
        for (int i = 0; i < 4; i++) {
            double lo = ftgtCopy.get("ctrl_para_lower").get(i).asDouble();
            double hi = ftgtCopy.get("ctrl_para_upper").get(i).asDouble();
            double val = ftgtCopy.get("ctrl_para_present").get(i).asDouble();
            assertTrue(val >= lo && val <= hi, "ctrl_para_present[" + i + "] must stay within [lower, upper]");
        }
        JsonNode weights = ftgtCopy.get("ctrl_para_template_sample_weight");
        assertEquals(2000, weights.size());
        for (JsonNode w : weights) {
            assertTrue(Double.isFinite(w.asDouble()));
        }
        assertDoesNotThrow(() -> importer.inspect(new CustomPacketReq("control", null, "ALGO_SIM", null, null, true, "ctrl.json", ctrlCopy)));

        // 4. raw_daq: binary 0/1 channel kept intact, analog channel perturbed
        ObjectNode rawDaq = (ObjectNode) mapper.readTree("{\"interval\":5,\"tsMode\":-1,\"fields\":[\"BOOL_1\",\"ANA_1\"],\"values\":[[0,1,0,1],[10.0,20.0,30.0,40.0]]}");
        importer.perturbPayload("raw_daq", rawDaq, 10.0);
        assertEquals(mapper.readTree("[0,1,0,1]"), rawDaq.get("values").get(0));
        assertEquals(5, rawDaq.get("interval").asInt());
        assertEquals(-1, rawDaq.get("tsMode").asInt());

        // 5. custom: skip keys untouched, numeric leaf perturbed
        ObjectNode custom = (ObjectNode) mapper.readTree("{\"id\":42,\"seq\":7,\"state\":1,\"timestamp\":123456,\"metric\":100.0}");
        importer.perturbPayload("custom", custom, 10.0);
        assertEquals(42, custom.get("id").asInt());
        assertEquals(7, custom.get("seq").asInt());
        assertEquals(1, custom.get("state").asInt());
        assertEquals(123456L, custom.get("timestamp").asLong());
        assertTrue(custom.get("metric").asDouble() >= 90.0 && custom.get("metric").asDouble() <= 110.0);
    }

    @Test
    void runsCustomPacketLoopEndToEndWithJitterAndMaxCountAndStop() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new ExperimentController(algorithms, simulation, new VerificationManager(mapper), importer)
        ).build();

        JsonNode jxCorr = readDemoOrFail("状态表征算法输出demo1795757470245420.json");

        // Rejects startLoop when MQTT is not connected or params out of range
        assertThrows(IllegalArgumentException.class, () -> importer.startLoop(new CustomPacketLoopReq(
                "auto", null, "LOOP_SIM", null, null, true, "jx.json", jxCorr, 100, 2.0, 3
        )));
        assertThrows(IllegalArgumentException.class, () -> importer.startLoop(new CustomPacketLoopReq(
                "auto", null, "LOOP_SIM", null, null, true, "jx.json", jxCorr, 10, 2.0, 3
        )));
        assertThrows(IllegalArgumentException.class, () -> importer.startLoop(new CustomPacketLoopReq(
                "auto", null, "LOOP_SIM", null, null, true, "jx.json", jxCorr, 100, 80.0, 3
        )));

        try (WorkbenchTest.FakeBroker broker = new WorkbenchTest.FakeBroker()) {
            try {
                simulation.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));

                // 1. Start loop via HTTP with maxCount = 3, intervalMs = 60, jitterPct = 5.0
                String startBody = mapper.writeValueAsString(Map.of(
                        "kind", "auto",
                        "producerCode", "LOOP_SIM",
                        "rewriteTimestamp", true,
                        "fileName", "jx_loop.json",
                        "payload", jxCorr,
                        "intervalMs", 60,
                        "jitterPct", 5.0,
                        "maxCount", 3
                ));
                mvc.perform(post("/api/v1/packets/loop/start")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(startBody))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(200))
                        .andExpect(jsonPath("$.data.detectedKind").value("jx"))
                        .andExpect(jsonPath("$.data.topic").value("process/v1/algorithm/LOOP_SIM/jx/result/up"))
                        .andExpect(jsonPath("$.data.intervalMs").value(60))
                        .andExpect(jsonPath("$.data.maxCount").value(3));

                // Wait for auto-stop after 3 packets
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    CustomPacketLoopStatus st = importer.loopStatus();
                    if (!st.running() && st.sentCount() >= 3) break;
                    Thread.sleep(30);
                }

                // Verify status endpoint
                mvc.perform(get("/api/v1/packets/loop/status"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.running").value(false))
                        .andExpect(jsonPath("$.data.sentCount").value(3))
                        .andExpect(jsonPath("$.data.failedCount").value(0))
                        .andExpect(jsonPath("$.data.lastBytes").isNumber())
                        .andExpect(jsonPath("$.data.lastTimestampUs").isNumber());

                assertEquals(3, broker.packets.size());
                assertTrue(broker.headers.stream().allMatch(h -> h == 0x32));

                JsonNode p0 = mapper.readTree(broker.packets.get(0));
                JsonNode p1 = mapper.readTree(broker.packets.get(1));
                JsonNode p2 = mapper.readTree(broker.packets.get(2));
                assertTrue(p0.at("/CNFS/H202/timestamp").asLong() < p1.at("/CNFS/H202/timestamp").asLong());
                assertTrue(p1.at("/CNFS/H202/timestamp").asLong() < p2.at("/CNFS/H202/timestamp").asLong());
                assertTrue(p0.at("/CNFS/H206/voltage_feature").isMissingNode());
                // Subtle variations across ticks
                assertFalse(p0.at("/CNFS/H202/vib_feature").equals(p1.at("/CNFS/H202/vib_feature"))
                        && p1.at("/CNFS/H202/vib_feature").equals(p2.at("/CNFS/H202/vib_feature")),
                        "Perturbed ticks should vary subtly across packets");

                // 2. Start unlimited loop and stop via POST /api/v1/packets/loop/stop
                String unlimitedBody = mapper.writeValueAsString(Map.of(
                        "kind", "auto",
                        "producerCode", "LOOP_SIM",
                        "rewriteTimestamp", true,
                        "fileName", "jx_unlimited.json",
                        "payload", jxCorr,
                        "intervalMs", 60,
                        "jitterPct", 2.0
                ));
                mvc.perform(post("/api/v1/packets/loop/start")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(unlimitedBody))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.running").value(true));

                long waitUnlimited = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < waitUnlimited && importer.loopStatus().sentCount() < 2) {
                    Thread.sleep(25);
                }
                assertTrue(importer.loopStatus().sentCount() >= 2);

                mvc.perform(post("/api/v1/packets/loop/stop")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.running").value(false));

                // 3. Start another loop and verify simulation.disconnect() stops it cleanly
                importer.startLoop(new CustomPacketLoopReq(
                        "auto", null, "LOOP_SIM", null, null, true, "jx_dc.json", jxCorr, 60, 2.0, null
                ));
                assertTrue(importer.loopStatus().running());
                simulation.disconnect();
                assertFalse(importer.loopStatus().running(), "MQTT disconnect must stop custom-packet loop cleanly");
            } finally {
                importer.stopAllLoops();
                simulation.disconnect();
            }
        }
    }

    @Test
    void runsMultipleConcurrentPacketLoopsIndependentlyAndStopsSelectivelyAndGlobally() throws Exception {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        var importer = new PacketImportManager(algorithms, simulation, mapper);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                new ExperimentController(algorithms, simulation, new VerificationManager(mapper), importer)
        ).build();

        JsonNode jxCorr = readDemoOrFail("状态表征算法输出demo1795757470245420.json");
        JsonNode gyImp = readDemoOrFail("关键控制参数监测及重要度评估算法输出demo1795763148546158.json");
        JsonNode ctrl = readDemoOrFail("智能调控模块算法输出demo1795745921829503.json");

        try (WorkbenchTest.FakeBroker broker = new WorkbenchTest.FakeBroker()) {
            try {
                simulation.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));

                // Start 3 concurrent tasks: jx, gy, control
                String startJx = mapper.writeValueAsString(Map.of(
                        "taskId", "task-jx",
                        "kind", "auto",
                        "producerCode", "MULTI_SIM",
                        "rewriteTimestamp", true,
                        "fileName", "jx.json",
                        "payload", jxCorr,
                        "intervalMs", 60,
                        "jitterPct", 2.0
                ));
                String startGy = mapper.writeValueAsString(Map.of(
                        "taskId", "task-gy",
                        "kind", "auto",
                        "producerCode", "MULTI_SIM",
                        "rewriteTimestamp", true,
                        "fileName", "gy.json",
                        "payload", gyImp,
                        "intervalMs", 60,
                        "jitterPct", 2.0
                ));
                String startCtrl = mapper.writeValueAsString(Map.of(
                        "taskId", "task-ctrl",
                        "kind", "auto",
                        "producerCode", "MULTI_SIM",
                        "rewriteTimestamp", true,
                        "fileName", "ctrl.json",
                        "payload", ctrl,
                        "intervalMs", 60,
                        "jitterPct", 2.0
                ));

                mvc.perform(post("/api/v1/packets/loop/start")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(startJx))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.taskId").value("task-jx"))
                        .andExpect(jsonPath("$.data.detectedKind").value("jx"))
                        .andExpect(jsonPath("$.data.running").value(true));

                mvc.perform(post("/api/v1/packets/loop/start")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(startGy))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.taskId").value("task-gy"))
                        .andExpect(jsonPath("$.data.detectedKind").value("gy"))
                        .andExpect(jsonPath("$.data.running").value(true));

                mvc.perform(post("/api/v1/packets/loop/start")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(startCtrl))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.taskId").value("task-ctrl"))
                        .andExpect(jsonPath("$.data.detectedKind").value("control"))
                        .andExpect(jsonPath("$.data.running").value(true));

                // Wait until all 3 tasks have sent >= 2 packets concurrently
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    if (importer.loopStatus("task-jx").sentCount() >= 2
                            && importer.loopStatus("task-gy").sentCount() >= 2
                            && importer.loopStatus("task-ctrl").sentCount() >= 2) {
                        break;
                    }
                    Thread.sleep(30);
                }

                mvc.perform(get("/api/v1/packets/loops/status"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.runningCount").value(3))
                        .andExpect(jsonPath("$.data.tasks.length()").value(3))
                        .andExpect(jsonPath("$.data.tasks[0].taskId").value("task-jx"))
                        .andExpect(jsonPath("$.data.tasks[1].taskId").value("task-gy"))
                        .andExpect(jsonPath("$.data.tasks[2].taskId").value("task-ctrl"));

                assertTrue(importer.loopStatus("task-jx").sentCount() >= 2);
                assertTrue(importer.loopStatus("task-gy").sentCount() >= 2);
                assertTrue(importer.loopStatus("task-ctrl").sentCount() >= 2);

                // Stopping a single collector in Tab 1 must NOT stop custom packet loops
                simulation.stop(List.of("CAB05_R02_200K"));
                assertEquals(3, importer.loopsStatus().runningCount());

                // Stop ONLY task-gy
                mvc.perform(post("/api/v1/packets/loop/stop")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"taskId\":\"task-gy\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.taskId").value("task-gy"))
                        .andExpect(jsonPath("$.data.running").value(false));

                long gySentAtStop = importer.loopStatus("task-gy").sentCount();
                long jxSentBefore = importer.loopStatus("task-jx").sentCount();
                long ctrlSentBefore = importer.loopStatus("task-ctrl").sentCount();

                // Verify task-jx and task-ctrl keep sending while task-gy remains stopped
                long waitOthers = System.currentTimeMillis() + 3000;
                while (System.currentTimeMillis() < waitOthers) {
                    if (importer.loopStatus("task-jx").sentCount() > jxSentBefore + 1
                            && importer.loopStatus("task-ctrl").sentCount() > ctrlSentBefore + 1) {
                        break;
                    }
                    Thread.sleep(30);
                }
                assertFalse(importer.loopStatus("task-gy").running());
                assertEquals(gySentAtStop, importer.loopStatus("task-gy").sentCount());
                assertTrue(importer.loopStatus("task-jx").running());
                assertTrue(importer.loopStatus("task-ctrl").running());
                assertTrue(importer.loopStatus("task-jx").sentCount() > jxSentBefore);
                assertTrue(importer.loopStatus("task-ctrl").sentCount() > ctrlSentBefore);
                assertEquals(2, importer.loopsStatus().runningCount());

                // Stop all remaining tasks via /api/v1/packets/loops/stop-all
                mvc.perform(post("/api/v1/packets/loops/stop-all")
                                .header("Host", "127.0.0.1:19090")
                                .header("Origin", "http://127.0.0.1:19090"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.runningCount").value(0));

                mvc.perform(get("/api/v1/packets/loops/status"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.runningCount").value(0));

                // Global simulation.stop(List.of()) must also stop all running packet loops
                importer.startLoop(new CustomPacketLoopReq(
                        "task-jx", "auto", null, "MULTI_SIM", null, null, true, "jx.json", jxCorr, 60, 2.0, null
                ));
                importer.startLoop(new CustomPacketLoopReq(
                        "task-gy", "auto", null, "MULTI_SIM", null, null, true, "gy.json", gyImp, 60, 2.0, null
                ));
                assertEquals(2, importer.loopsStatus().runningCount());
                simulation.stop(List.of());
                assertEquals(0, importer.loopsStatus().runningCount(), "Global stop-all must stop all packet loops");

                // Disconnect hook must stop all running tasks
                importer.startLoop(new CustomPacketLoopReq(
                        "task-jx", "auto", null, "MULTI_SIM", null, null, true, "jx.json", jxCorr, 60, 2.0, null
                ));
                importer.startLoop(new CustomPacketLoopReq(
                        "task-ctrl", "auto", null, "MULTI_SIM", null, null, true, "ctrl.json", ctrl, 60, 2.0, null
                ));
                CustomPacketLoopsStatus beforeDc = importer.loopsStatus();
                assertEquals(2, beforeDc.runningCount());
                simulation.disconnect();
                assertEquals(0, importer.loopsStatus().runningCount(), "MQTT disconnect must stop all concurrent packet loops");
            } finally {
                importer.stopAllLoops();
                simulation.disconnect();
            }
        }
    }
}
