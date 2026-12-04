package com.boomy.simulator.manager;

import com.boomy.simulator.controller.ApiExceptionHandler;
import com.boomy.simulator.model.AlgorithmModels.BatchInfo;
import com.boomy.simulator.model.AlgorithmModels.ControlConfig;
import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BackendFixesV35Test {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void rememberCapsBatchesPerCollectorSoFastPlcDoesNotStarveDaq() {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);

        RunReq daqReq = new RunReq("DAQ_A", "daq", 10, 1000, 1000, 0, 0,
                "process/v1/collector/{collectorCode}/telemetry/up",
                List.of(new Signal("P1", "constant", 1, 0, 0, 0, 0, 0, 1, 1, 10)), null);
        RunReq plcReq = new RunReq("PLC_MAIN", "plc", 1, 50000, 50, 0, 0,
                "process/v1/collector/{collectorCode}/telemetry/up",
                List.of(new Signal("P2", "constant", 2, 0, 0, 0, 0, 0, 1, 1, 10)), null);

        simulation.remember(daqReq, new Packet("t/daq", Map.of("ts", 1001L)), new byte[1024]);
        for (int i = 0; i < 40; i++) {
            simulation.remember(plcReq, new Packet("t/plc", Map.of("ts", 2000L + i)), new byte[1024]);
        }

        List<BatchInfo> batches = simulation.batches();
        long daqCount = batches.stream().filter(b -> "DAQ_A".equals(b.collectorCode())).count();
        long plcCount = batches.stream().filter(b -> "PLC_MAIN".equals(b.collectorCode())).count();
        assertEquals(1, daqCount, "DAQ batch must survive 40 PLC batches");
        assertEquals(6, plcCount, "PLC batches must be capped at 6 per collector");
    }

    @Test
    void schemeLessPlatformUrlThrowsIllegalArgumentNotNpe() {
        var platform = new PlatformManager(mapper);
        var verification = new VerificationManager(mapper);
        var req = new PlatformReq("localhost/api", null, "/collectors", "/points", Map.of());

        assertThrows(IllegalArgumentException.class, () -> platform.load(req));
        assertThrows(IllegalArgumentException.class, () -> platform.readList(req, "/devices", "/data"));
        assertThrows(IllegalArgumentException.class, () -> verification.lookup(new LookupReq(req, 1L, 1000L)));
    }

    @Test
    void verificationLookupMapsNonJsonAndConnectFailureToIllegalArgument() throws Exception {
        var verification = new VerificationManager(mapper);
        try (AlgorithmTest.Fixture f = new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/point-data/packet", e -> {
                byte[] html = "<html>not json</html>".getBytes(StandardCharsets.UTF_8);
                e.sendResponseHeaders(200, html.length);
                e.getResponseBody().write(html);
                e.close();
            });
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> verification.lookup(new LookupReq(f.platform(), 1L, 12345L)));
            assertTrue(ex.getMessage().contains("非 JSON"));
        }
        PlatformReq closedPort = new PlatformReq("http://127.0.0.1:1", null, "/collectors", "/points", Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> verification.lookup(new LookupReq(closedPort, 1L, 12345L)));
        assertDoesNotThrow(verification::shutdown);
    }

    @Test
    void algorithmManagerValidatesPushAllAndControlConfigsStrictly() {
        var algorithms = new AlgorithmManager(new PlatformManager(mapper), mapper);

        // Invalid healthState / faultAlarmFlag / score in buildAllPackets
        assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                null, "ALG_01", "jx", null, null, null, null,
                9, 0, 90.0, 0.0, 90.0, "normal", false, false, false, null, null, null
        ), 1000L));
        assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                null, "ALG_01", "jx", null, null, null, null,
                0, 2, 90.0, 0.0, 90.0, "normal", false, false, false, null, null, null
        ), 1000L));
        assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                null, "ALG_01", "jx", null, null, null, null,
                0, 0, 150.0, 0.0, 90.0, "normal", false, false, false, null, null, null
        ), 1000L));
        assertThrows(IllegalArgumentException.class, () -> algorithms.buildAllPackets(new PushAllReq(
                null, "ALG_01", "gy", null, null, null, null,
                0, 0, 90.0, 0.0, Double.NaN, "normal", false, false, false, null, null, null
        ), 1000L));

        // buildControlPacket: mismatched length must throw, not silently fall back
        ControlConfig mismatched = new ControlConfig(
                0,
                List.of("A", "B", "C", "D"),
                List.of(1.0, 2.0, 3.0), // 3 != 4
                List.of(0.0, 0.0, 0.0, 0.0),
                List.of(5.0, 5.0, 5.0, 5.0),
                10
        );
        assertThrows(IllegalArgumentException.class,
                () -> algorithms.buildControlPacket("ALG_01", mismatched, 1000L, false));

        // buildControlPacket: null element must throw IllegalArgumentException (not NPE)
        ControlConfig withNull = new ControlConfig(
                0,
                List.of("A", "B", "C", "D"),
                Arrays.asList(1.0, null, 3.0, 4.0),
                List.of(0.0, 0.0, 0.0, 0.0),
                List.of(5.0, 5.0, 5.0, 5.0),
                10
        );
        assertThrows(IllegalArgumentException.class,
                () -> algorithms.buildControlPacket("ALG_01", withNull, 1000L, false));

        // buildControlPacket: noisy present strictly clamped to [lo, hi]
        ControlConfig tight = new ControlConfig(
                0,
                List.of("A", "B", "C", "D"),
                List.of(1.0, 1.0, 1.0, 1.0),
                List.of(1.0, 1.0, 1.0, 1.0),
                List.of(1.0, 1.0, 1.0, 1.0),
                4
        );
        for (int trial = 0; trial < 20; trial++) {
            Packet pkt = algorithms.buildControlPacket("ALG_01", tight, 1000L + trial, true);
            @SuppressWarnings("unchecked")
            Map<String, Object> root = (Map<String, Object>) pkt.payload();
            @SuppressWarnings("unchecked")
            Map<String, Object> ctrl = (Map<String, Object>) root.get("process_ctrl");
            @SuppressWarnings("unchecked")
            Map<String, Object> ftgt = (Map<String, Object>) ctrl.get("FTGT_process");
            @SuppressWarnings("unchecked")
            List<Double> present = (List<Double>) ftgt.get("ctrl_para_present");
            for (Double v : present) {
                assertEquals(1.0, v, 1e-9, "Noisy present must stay clamped within [lo, hi]");
            }
        }
    }

    @Test
    void apiExceptionHandlerReturns500ForUnexpectedExceptions() {
        var handler = new ApiExceptionHandler();
        var response = handler.handleGeneric(new RuntimeException("unexpected boom"));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(500, response.getBody().code());
    }
}
