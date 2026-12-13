package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.BrokerReq;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class WorkbenchTest {
    final PacketGenerator generator = new PacketGenerator();
    final ObjectMapper mapper = new ObjectMapper();
    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Packet p) { return (Map<String, Object>) p.payload(); }
    Signal signal(String code) { return new Signal(code,"sine",0,10,50,0,0,0,1,1,10); }
    RunReq req(String code, String type, long count) { return new RunReq(code,type,10,1000,10,0,count,
            "phm/v1/collector/{collectorCode}/telemetry/up",List.of(signal("POINT_A"))); }

    @Test void daqTimeAxisAndMatrixAreContinuous() {
        RunReq r=req("DAQ_A","daq",0); generator.validate(r);
        Packet a=generator.generate(r,1000000,0),b=generator.generate(r,1010000,10);
        assertEquals("phm/v1/collector/DAQ_A/telemetry/up",a.topic());
        assertEquals(1009000L,map(a).get("ts")); assertEquals(1019000L,map(b).get("ts"));
        assertEquals(-1,map(a).get("tsMode"));assertFalse(map(a).containsKey("timestamps"));
        assertEquals(List.of("POINT_A"),map(a).get("fields"));
        List<?> row=(List<?>)((List<?>)map(a).get("values")).getFirst();assertEquals(10,row.size());
        assertEquals(0.0,(double)row.getFirst(),1e-10);
    }
    @Test void plcExplicitTimeAxisIsStrictlyIncreasingAndHasNoInterval() {
        RunReq r=new RunReq("PLC_A","plc",10,1000,30,0.8,0,req("X","plc",0).topicTemplate(),List.of(signal("PLC_TEMP")));
        generator.validate(r); Packet p=generator.generate(r,1000000,0);
        assertFalse(map(p).containsKey("interval"));assertFalse(map(p).containsKey("tsMode"));
        List<?> times=(List<?>)map(p).get("timestamps");assertEquals(times.getFirst(),map(p).get("ts"));
        for(int i=1;i<times.size();i++)assertTrue((long)times.get(i)>(long)times.get(i-1));
    }
    @Test void invalidTimingAndDuplicateChannelsAreRejected() {
        RunReq bad=new RunReq("DAQ_A","daq",20,1000,10,0,0,req("X","daq",0).topicTemplate(),List.of(signal("P")));
        assertThrows(IllegalArgumentException.class,()->generator.validate(bad));
        RunReq duplicate=new RunReq("DAQ_A","daq",10,1000,10,0,0,bad.topicTemplate(),List.of(signal("P"),signal("P")));
        assertThrows(IllegalArgumentException.class,()->generator.validate(duplicate));
        RunReq plc=req("PLC_A","plc",0);assertDoesNotThrow(()->generator.validate(plc));
    }
    @Test void daqLimitsChannelsTo64WhilePlcAllowsMore() {
        List<Signal> signals65 = new ArrayList<>();
        for (int i = 0; i < 65; i++) signals65.add(signal("S_" + i));
        RunReq excessDaq = new RunReq("DAQ_A", "daq", 10, 100, 1000, 0, 0, req("X", "daq", 0).topicTemplate(), signals65);
        var ex = assertThrows(IllegalArgumentException.class, () -> generator.validate(excessDaq));
        assertTrue(ex.getMessage().contains("64"));

        List<Signal> signals410 = new ArrayList<>();
        for (int i = 0; i < 410; i++) signals410.add(signal("PLC_SIG_" + i));
        RunReq plcMain410 = new RunReq("PLC_MAIN", "plc", 1, 50000, 500, 0, 1, "process/v1/collector/{collectorCode}/telemetry/up", signals410);
        assertDoesNotThrow(() -> generator.validate(plcMain410));
        Packet plcPacket = generator.generate(plcMain410, 1795763148546158L, 0);
        assertEquals("process/v1/collector/PLC_MAIN/telemetry/up", plcPacket.topic());
        assertEquals(410, ((List<?>) map(plcPacket).get("fields")).size());
        assertEquals(410, ((List<?>) map(plcPacket).get("values")).size());
        assertFalse(map(plcPacket).containsKey("interval"));
        assertFalse(map(plcPacket).containsKey("tsMode"));
    }
    @Test void plcMain410PointsPublishesOverRealMqttWire() throws Exception {
        List<Signal> signals410 = new ArrayList<>();
        for (int i = 0; i < 410; i++) signals410.add(signal("PLC_PT_" + i));
        RunReq plcMain = new RunReq("PLC_MAIN", "plc", 1, 50000, 500, 0, 1, "process/v1/collector/{collectorCode}/telemetry/up", signals410);
        try (FakeBroker broker = new FakeBroker()) {
            SimulationManager manager = new SimulationManager(generator, mapper, new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));
                manager.start(List.of(plcMain));
                await(() -> manager.status().runs().size() == 1 && manager.status().runs().getFirst().state().equals("stopped"));
                assertEquals(1, broker.packets.size());
                var payload = mapper.readTree(broker.packets.getFirst());
                assertEquals(410, payload.path("fields").size());
                assertEquals(410, payload.path("values").size());
                assertEquals(1, payload.path("timestamps").size());
                assertTrue(payload.path("interval").isMissingNode());
                assertTrue(payload.path("tsMode").isMissingNode());
            } finally {
                manager.disconnect();
            }
        }
    }
    @Test void customDevSamplingPointsAllowedForDaqAndPlc() {
        // 10kHz DAQ: 10 points per packet, 1000ms publish
        RunReq daq10k = new RunReq("DAQ_10K", "daq", 10, 100, 1000, 0, 0,
                req("X", "daq", 0).topicTemplate(), List.of(signal("ACC_X")));
        assertDoesNotThrow(() -> generator.validate(daq10k));
        Packet p10k = generator.generate(daq10k, 1000000L, 0);
        assertEquals(10, ((List<?>) ((List<?>) map(p10k).get("values")).getFirst()).size());
        assertEquals(100L, map(p10k).get("interval"));

        // 200kHz DAQ: 200 points per packet, 1000ms publish
        RunReq daq200k = new RunReq("DAQ_200K", "daq", 200, 5, 1000, 0, 0,
                req("X", "daq", 0).topicTemplate(), List.of(signal("AE_HIGH")));
        assertDoesNotThrow(() -> generator.validate(daq200k));
        Packet p200k = generator.generate(daq200k, 1000000L, 0);
        assertEquals(200, ((List<?>) ((List<?>) map(p200k).get("values")).getFirst()).size());
        assertEquals(5L, map(p200k).get("interval"));

        // PLC: 2 per second (500ms publish, 1 sample)
        RunReq plc2Hz = new RunReq("PLC_2HZ", "plc", 1, 50000, 500, 0, 0,
                req("X", "plc", 0).topicTemplate(), List.of(signal("TEMP")));
        assertDoesNotThrow(() -> generator.validate(plc2Hz));
        Packet pPlc = generator.generate(plc2Hz, 1000000L, 0);
        assertEquals(1, ((List<?>) map(pPlc).get("timestamps")).size());
    }
    @Test void platformSupportsMappedFieldsAndCollectorScopedQueries() throws Exception {
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        List<String> queries=new CopyOnWriteArrayList<>();
        server.createContext("/collectors",exchange->{byte[] bytes="{\"items\":[{\"key\":\"a b\",\"serial\":\"PLC_A\",\"kind\":\"PLC\"}]}".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});
        server.createContext("/points",exchange->{queries.add(exchange.getRequestURI().getRawQuery());assertEquals("Bearer token",exchange.getRequestHeaders().getFirst("Authorization"));byte[] bytes="{\"items\":[{\"id\":1,\"code\":\"TEMP\"}]}".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});
        server.start();
        try {
            PlatformManager platform=new PlatformManager(mapper);
            var assets=platform.load(new PlatformReq("http://127.0.0.1:"+server.getAddress().getPort(),"token","/collectors","/points?collector={collectorId}",Map.of("collectorsRoot","/items","pointsRoot","/items","collectorId","/key","collectorCode","/serial","collectorType","/kind","plcType","PLC")));
            assertEquals("plc",assets.collectors().getFirst().type());assertEquals("a b",assets.points().getFirst().collectorId());
            assertEquals(List.of("collector=a+b"),queries);
            assertThrows(IllegalArgumentException.class,()->platform.load(new PlatformReq("http://127.0.0.1:"+server.getAddress().getPort(),"token","http://elsewhere.invalid/collectors","/points",Map.of())));
        }finally{server.stop(0);}
    }
    @Test void realMqttWirePublishesQosOneAndStopsAtRequestedCount() throws Exception {
        try(FakeBroker broker=new FakeBroker()) {
            SimulationManager manager=new SimulationManager(generator,mapper,new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1",broker.port(),"","",false));
                manager.start(List.of(req("DAQ_A","daq",3),req("PLC_A","plc",2)));
                await(()->manager.status().runs().size()==2&&manager.status().runs().stream().allMatch(r->r.state().equals("stopped")));
                assertEquals(5,broker.packets.size());
                assertEquals(5,manager.status().runs().stream().mapToLong(r->r.published()).sum());
                assertTrue(broker.headers.stream().allMatch(h->h==0x32));
                List<Long> daqTimes=new ArrayList<>();
                for(String body:broker.packets){var json=mapper.readTree(body);if(json.has("interval"))daqTimes.add(json.get("ts").asLong());}
                assertEquals(10000,daqTimes.get(1)-daqTimes.get(0));
                assertEquals(10000,daqTimes.get(2)-daqTimes.get(1));
            } finally {manager.disconnect();}
        }
    }
    @Test void batchValidationDoesNotPartiallyStartAndStopHaltsPublishing() throws Exception {
        try(FakeBroker broker=new FakeBroker()) {
            SimulationManager manager=new SimulationManager(generator,mapper,new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1",broker.port(),null,null,false));
                assertThrows(IllegalArgumentException.class,()->manager.start(List.of(req("DAQ_A","daq",1),req("DAQ_A","daq",1))));
                assertTrue(manager.status().runs().isEmpty());assertTrue(broker.packets.isEmpty());
                manager.start(List.of(req("DAQ_A","daq",0)));await(()->broker.packets.size()>=2);
                assertThrows(IllegalArgumentException.class,()->manager.connect(new BrokerReq("127.0.0.1",broker.port(),null,null,false)));
                manager.stop(List.of());await(()->manager.status().runs().stream().allMatch(r->r.state().equals("stopped")));
                int stoppedCount=broker.packets.size();Thread.sleep(60);assertEquals(stoppedCount,broker.packets.size());
            } finally{manager.disconnect();}
        }
    }
    @Test void droppedIdleConnectionReconnectsAndResumesWithoutBacklog() throws Exception {
        try(FakeBroker broker=new FakeBroker()) {
            SimulationManager manager=new SimulationManager(generator,mapper,new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1",broker.port(),null,null,false));
                RunReq slow=new RunReq("PLC_A","plc",1,1000,500,0,0,req("X","plc",0).topicTemplate(),List.of(signal("P")));
                manager.start(List.of(slow));await(()->manager.status().runs().getFirst().published()>=1);
                broker.socket.close();
                await(()->manager.status().runs().getFirst().state().equals("reconnecting"));
                await(()->manager.status().runs().getFirst().published()>=2);
                assertTrue(manager.status().connected());
                assertEquals(0,manager.status().runs().getFirst().failures());
            } finally {manager.disconnect();}
        }
    }
    @Test void integerAndBooleanSignalsAreRoundedWithoutFractions() {
        Signal intSig = new Signal("PLC_CALCINER_R0346", "drift", 0.35, 3.0, 50, 0, 0.05, 0, 1, 1, 10, "integer");
        Signal boolSig = new Signal("PLC_RUN_STATUS", "sine", 0.5, 1.0, 50, 0, 0.1, 0, 1, 1, 10, "boolean");
        Signal floatSig = new Signal("PLC_FLOAT_VAL", "drift", 0.35, 3.0, 50, 0, 0.05, 0, 1, 1, 10, "float");

        RunReq r = new RunReq("PLC_FLOOR_02", "plc", 20, 50000, 1000, 0, 0,
                "process/v1/collector/{collectorCode}/telemetry/up", List.of(intSig, boolSig, floatSig));
        generator.validate(r);
        Packet p = generator.generate(r, 1000000L, 0);

        @SuppressWarnings("unchecked")
        List<List<Double>> values = (List<List<Double>>) map(p).get("values");
        List<Double> intRow = values.get(0);
        List<Double> boolRow = values.get(1);
        List<Double> floatRow = values.get(2);

        assertEquals(20, intRow.size());
        for (Double v : intRow) {
            assertEquals(v, Math.rint(v), "整型测点生成值必须没有小数");
        }

        assertEquals(20, boolRow.size());
        for (Double v : boolRow) {
            assertTrue(v == 0.0 || v == 1.0, "布尔测点生成值必须为0.0或1.0");
        }

        // float测点允许保留小数
        boolean hasFraction = floatRow.stream().anyMatch(v -> v != Math.rint(v));
        assertTrue(hasFraction, "浮点测点可以保留小数");
    }
    @Test void businessTimestampsNeverExceedWallClock() throws Exception {
        for (int i = 0; i < 50; i++) {
            Instant before = Instant.now();
            long us = SimulationManager.currentMicroseconds();
            Instant after = Instant.now();
            long afterUs = after.getEpochSecond() * 1_000_000L + after.getNano() / 1_000L;
            long beforeUs = before.getEpochSecond() * 1_000_000L + before.getNano() / 1_000L;
            assertNotEquals(0L, us % 1000L, "currentMicroseconds must not end in 000");
            assertTrue(us >= beforeUs - 1L && us <= afterUs, "currentMicroseconds must not exceed Instant.now()");
        }
        try (FakeBroker broker = new FakeBroker()) {
            SimulationManager manager = new SimulationManager(generator, mapper, new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));
                RunReq daq = new RunReq("DAQ_SYNC", "daq", 10, 1000, 20, 0, 4,
                        "process/v1/collector/{collectorCode}/telemetry/up", List.of(signal("ACC_1")));
                RunReq plc = new RunReq("PLC_SYNC", "plc", 2, 5000, 20, 0.2, 4,
                        "process/v1/collector/{collectorCode}/telemetry/up", List.of(signal("TEMP_1")));
                manager.start(List.of(daq, plc));
                await(() -> manager.status().runs().size() == 2 && manager.status().runs().stream().allMatch(r -> r.state().equals("stopped")));
                assertEquals(8, broker.packets.size());
                List<Long> daqTs = new ArrayList<>();
                for (int i = 0; i < broker.packets.size(); i++) {
                    var json = mapper.readTree(broker.packets.get(i));
                    long wallAtReceiveUs = broker.receivedWallUs.get(i);
                    if (json.has("interval")) {
                        long ts = json.get("ts").asLong();
                        daqTs.add(ts);
                        assertTrue(ts <= wallAtReceiveUs, "DAQ ts must not exceed wall clock at receipt");
                    } else {
                        var times = json.get("timestamps");
                        long lastTs = times.get(times.size() - 1).asLong();
                        assertTrue(lastTs <= wallAtReceiveUs, "PLC last timestamp must not exceed wall clock at receipt");
                    }
                }
                assertEquals(4, daqTs.size());
                for (int i = 1; i < daqTs.size(); i++) {
                    assertEquals(20_000L, daqTs.get(i) - daqTs.get(i - 1), "DAQ packets must remain contiguous");
                }
            } finally {
                manager.disconnect();
            }
        }
    }
    @Test void collectorsUseDedicatedMqttChannels() throws Exception {
        try (FakeBroker broker = new FakeBroker()) {
            SimulationManager manager = new SimulationManager(generator, mapper, new AlgorithmManager(new PlatformManager(mapper)));
            try {
                manager.connect(new BrokerReq("127.0.0.1", broker.port(), "", "", false));
                manager.start(List.of(req("DAQ_A", "daq", 2), req("PLC_A", "plc", 2)));
                await(() -> manager.status().runs().size() == 2 && manager.status().runs().stream().allMatch(r -> r.state().equals("stopped")));
                assertEquals(4, broker.packets.size());
                assertEquals(3, broker.clientIds.stream().distinct().count(), "Control client + 2 collectors should each use a dedicated MQTT client");
                assertTrue(broker.clientIds.stream().anyMatch(id -> id.startsWith("sim-DAQ_A-")));
                assertTrue(broker.clientIds.stream().anyMatch(id -> id.startsWith("sim-PLC_A-")));
            } finally {
                manager.disconnect();
            }
        }
    }
    void await(BooleanSupplier done) throws InterruptedException {
        assertTimeoutPreemptively(Duration.ofSeconds(8),()->{while(!done.getAsBoolean())Thread.sleep(10);});
    }
    // A small MQTT 3.1.1 test peer exercises actual TCP CONNECT, PUBLISH and PUBACK bytes across concurrent clients.
    @Test void connectReportsClearDiagnosticForAuthFailureAndUnreachableBroker() throws Exception {
        SimulationManager manager = new SimulationManager(generator, mapper, new AlgorithmManager(new PlatformManager(mapper)));
        try (FakeBroker authFailBroker = new FakeBroker(4)) {
            IllegalArgumentException authEx = assertThrows(IllegalArgumentException.class,
                    () -> manager.connect(new BrokerReq("127.0.0.1", authFailBroker.port(), "dev1", "wrong", false)));
            assertTrue(authEx.getMessage().contains("认证失败"), authEx.getMessage());
            assertFalse(authEx.getMessage().contains("wrong"));
        }

        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            closedPort = tmp.getLocalPort();
        }
        IllegalArgumentException netEx = assertThrows(IllegalArgumentException.class,
                () -> manager.connect(new BrokerReq("127.0.0.1", closedPort, "dev1", "dev1", false)));
        assertTrue(netEx.getMessage().contains("无法连接到 Broker"), netEx.getMessage());
    }

    static class FakeBroker implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0,50,InetAddress.getLoopbackAddress());
        final int connackCode;
        final List<String> packets=new CopyOnWriteArrayList<>();
        final List<Integer> headers=new CopyOnWriteArrayList<>();
        final List<Long> receivedWallUs=new CopyOnWriteArrayList<>();
        final List<String> clientIds=new CopyOnWriteArrayList<>();
        final List<Socket> sockets=new CopyOnWriteArrayList<>();
        volatile Socket socket;
        final Thread thread;
        FakeBroker() throws Exception {
            this(0);
        }
        FakeBroker(int connackCode) throws Exception {
            this.connackCode = connackCode;
            thread = Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket accepted = server.accept();
                        socket = accepted;
                        sockets.add(accepted);
                        Thread.ofVirtual().start(() -> handleClient(accepted));
                    } catch (Exception ignored) {
                    }
                }
            });
        }
        private void handleClient(Socket accepted) {
            try (Socket clientSocket = accepted) {
                InputStream in = clientSocket.getInputStream();
                OutputStream out = clientSocket.getOutputStream();
                while (true) {
                    int header = in.read();
                    if (header < 0) break;
                    int len = 0, mult = 1, b;
                    do {
                        b = in.read();
                        if (b < 0) return;
                        len += (b & 127) * mult;
                        mult *= 128;
                    } while ((b & 128) != 0);
                    byte[] data = in.readNBytes(len);
                    if ((header >> 4) == 1) {
                        if (data.length >= 2) {
                            int protoLen = ((data[0] & 255) << 8) | (data[1] & 255);
                            int pos = 2 + protoLen + 4;
                            if (pos + 2 <= data.length) {
                                int cidLen = ((data[pos] & 255) << 8) | (data[pos + 1] & 255);
                                if (pos + 2 + cidLen <= data.length) {
                                    clientIds.add(new String(data, pos + 2, cidLen, StandardCharsets.UTF_8));
                                }
                            }
                        }
                        out.write(new byte[]{0x20, 2, 0, (byte) connackCode});
                        out.flush();
                    } else if ((header >> 4) == 3) {
                        int topicLen = ((data[0] & 255) << 8) | (data[1] & 255);
                        int pos = 2 + topicLen;
                        Instant now = Instant.now();
                        receivedWallUs.add(now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000L);
                        headers.add(header);
                        packets.add(new String(data, pos + 2, data.length - pos - 2, StandardCharsets.UTF_8));
                        out.write(new byte[]{0x40, 2, data[pos], data[pos + 1]});
                        out.flush();
                    } else if ((header >> 4) == 12) {
                        out.write(new byte[]{(byte) 0xd0, 0});
                        out.flush();
                    } else if ((header >> 4) == 14) {
                        break;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                sockets.remove(accepted);
            }
        }
        int port(){return server.getLocalPort();}
        public void close() throws Exception {
            for (Socket s : List.copyOf(sockets)) {
                try { s.close(); } catch (Exception ignored) {}
            }
            server.close();
            thread.join(1000);
        }
    }
}
