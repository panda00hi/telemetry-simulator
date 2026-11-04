package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.AlgorithmModels.SendReq;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import com.boomy.simulator.model.Models.BrokerReq;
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
    final ObjectMapper mapper=new ObjectMapper();
    static final class Fixture implements AutoCloseable {
        final HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        Fixture() throws Exception {
            route("/collectors","[{\"id\":1,\"code\":\"DAQ_A\",\"type\":\"daq\"}]");
            route("/points","[{\"id\":1,\"collectorId\":1,\"code\":\"P\"}]");
            route("/devices","[{\"id\":1,\"code\":\"DEV_A\",\"name\":\"Motor\"}]");
            route("/components","[{\"id\":1,\"deviceId\":1,\"code\":\"COMP_A\"}]");
            route("/features","[{\"id\":20,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":1,\"code\":\"F_PEAK\",\"points\":[{\"id\":1}]},{\"id\":10,\"deviceId\":1,\"componentId\":1,\"algorithmCode\":\"ALG_A\",\"seq\":0,\"code\":\"F_RMS\",\"points\":[{\"id\":1}]}]");
            server.start();
        }
        void route(String path,String json){server.createContext(path,e->{byte[] bytes=("{\"code\":200,\"data\":"+json+"}").getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();});}
        PlatformReq platform(){return new PlatformReq("http://127.0.0.1:"+server.getAddress().getPort(),null,"/collectors","/points",Map.of());}
        CatalogReq request(){return new CatalogReq(platform(),"/devices","/components","/features");}
        public void close(){server.stop(0);}
    }
    Plan plan(AlgorithmManager algorithms,Fixture f,int delay) throws Exception {
        var catalog=algorithms.load(f.request());return new Plan(catalog.id(),catalog.groups().getFirst().key(),"ALG_SIM",delay,true,true,0,0,List.of(new Rule("20","peak","1",0.0),new Rule("10","rms","1",0.0)));
    }
    RunReq raw(Plan plan,long count){return new RunReq("DAQ_A","daq",10,1000,10,0,count,"phm/v1/collector/{collectorCode}/telemetry/up",List.of(new Signal("P","constant",3,0,0,0,0,0,1,1,10)),plan);}
    @Test void usesPlatformFeatureIdentityOrderAndExactRawTs() throws Exception {
        try(Fixture f=new Fixture()) {
            var algorithms=new AlgorithmManager(new PlatformManager(mapper));Plan plan=plan(algorithms,f,0);
            var input=mapper.readTree("{\"ts\":1791600000000001,\"fields\":[\"P\"],\"values\":[[-3,4]]}");
            var packets=algorithms.packets(plan,"DAQ_A",input);
            assertEquals(2,packets.size());assertEquals(1791600000000001L,packets.getFirst().payload().get("ts"));
            var feature=mapper.valueToTree(packets.getFirst().payload()).at("/components/0/features");
            assertEquals(Math.sqrt(12.5),feature.get(0).asDouble(),1e-10);assertEquals(4,feature.get(1).asDouble());
            assertFalse(packets.getFirst().payload().containsKey("collectorCode"));
            assertThrows(IllegalArgumentException.class,()->algorithms.packets(plan,"OTHER",input));
            assertThrows(IllegalArgumentException.class,()->algorithms.packets(plan,"DAQ_A",mapper.readTree("{\"ts\":1,\"fields\":[\"OTHER\"],\"values\":[[1]]}")));
        }
    }
    @Test void linkedMqttPublishesAllThreeMessagesWithSameIdentityAndRetainsReceipts() throws Exception {
        try(Fixture f=new Fixture();WorkbenchTest.FakeBroker peer=new WorkbenchTest.FakeBroker()) {
            var algorithms=new AlgorithmManager(new PlatformManager(mapper));var manager=new SimulationManager(new PacketGenerator(),mapper,algorithms);
            try {
                Plan p=plan(algorithms,f,100);manager.connect(new BrokerReq("127.0.0.1",peer.port(),null,null,false));manager.start(List.of(raw(p,2)));
                await(()->manager.status().pendingAlgorithms()==0&&manager.status().runs().getFirst().state().equals("stopped"));
                assertEquals(6,peer.packets.size());Map<Long,Integer> occurrences=new HashMap<>();
                for(String body:peer.packets){long ts=mapper.readTree(body).get("ts").asLong();occurrences.merge(ts,1,Integer::sum);}
                assertEquals(2,occurrences.size());assertTrue(occurrences.values().stream().allMatch(n->n==3));
                assertTrue(manager.batches().stream().allMatch(b->b.featurePublished()&&b.diagPublished()&&b.state().equals("confirmed")));
            }finally{manager.disconnect();}
        }
    }
    @Test void manualReplayUsesStoredRawAndCannotDoubleSend() throws Exception {
        try(Fixture f=new Fixture();WorkbenchTest.FakeBroker peer=new WorkbenchTest.FakeBroker()) {
            var algorithms=new AlgorithmManager(new PlatformManager(mapper));var manager=new SimulationManager(new PacketGenerator(),mapper,algorithms);
            try {
                manager.connect(new BrokerReq("127.0.0.1",peer.port(),null,null,false));manager.start(List.of(raw(null,1)));await(()->!manager.batches().isEmpty());
                Plan plan=plan(algorithms,f,100);var batch=manager.batches().getFirst();SendReq req=new SendReq(batch.id(),plan);
                assertEquals(batch.ts(),manager.previewAlgorithm(req).getFirst().payload().get("ts"));assertEquals(1,peer.packets.size());
                manager.sendAlgorithm(req);assertThrows(IllegalArgumentException.class,()->manager.sendAlgorithm(req));
                await(()->manager.status().pendingAlgorithms()==0);assertEquals(3,peer.packets.size());
                assertThrows(IllegalArgumentException.class,()->manager.sendAlgorithm(new SendReq("unknown",plan)));
            }finally{manager.disconnect();}
        }
    }
    @Test void stoppingCollectorCancelsPendingDelayedAlgorithms() throws Exception {
        try(Fixture f=new Fixture();WorkbenchTest.FakeBroker peer=new WorkbenchTest.FakeBroker()) {
            var algorithms=new AlgorithmManager(new PlatformManager(mapper));var manager=new SimulationManager(new PacketGenerator(),mapper,algorithms);
            try {
                Plan p=plan(algorithms,f,1000);manager.connect(new BrokerReq("127.0.0.1",peer.port(),null,null,false));manager.start(List.of(raw(p,1)));await(()->manager.status().pendingAlgorithms()==1);
                assertThrows(IllegalArgumentException.class,()->manager.start(List.of(raw(null,1))));
                manager.stop(List.of("DAQ_A"));await(()->manager.status().pendingAlgorithms()==0);
                assertEquals(1,peer.packets.size());assertEquals("cancelled",manager.batches().getFirst().state());
            }finally{manager.disconnect();}
        }
    }
    void await(BooleanSupplier condition){assertTimeoutPreemptively(Duration.ofSeconds(8),()->{while(!condition.getAsBoolean())Thread.sleep(10);});}
}
