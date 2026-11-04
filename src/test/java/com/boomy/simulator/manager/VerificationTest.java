package com.boomy.simulator.manager;

import com.boomy.simulator.controller.ExperimentController;
import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class VerificationTest {
    @Test void relaysNamedEventsAndBearerWithoutChangingBusinessTs() throws Exception {
        ObjectMapper mapper=new ObjectMapper();
        try(AlgorithmTest.Fixture f=new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/stream/subscribe",e->{
                assertEquals("Bearer test-token",e.getRequestHeaders().getFirst("Authorization"));
                assertTrue(e.getRequestURI().getQuery().contains("deviceCode=DEV_A"));
                byte[] bytes="event: RAW_DATA\ndata: {\"event\":\"RAW_DATA\",\"data\":{\"ts\":1791600000000001}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type","text/event-stream");e.sendResponseHeaders(200,bytes.length);e.getResponseBody().write(bytes);e.close();
            });
            var algorithms=new AlgorithmManager(new PlatformManager(mapper));
            MockMvc mvc=MockMvcBuilders.standaloneSetup(new ExperimentController(algorithms,new SimulationManager(new PacketGenerator(),mapper,algorithms),new VerificationManager(mapper))).build();
            String body=mapper.writeValueAsString(Map.of("platform",Map.of("baseUrl",f.platform().baseUrl(),"bearerToken","test-token","collectorsPath","/collectors","pointsPath","/points","mapping",Map.of()),"target","DEV_A","clientId","verify","events",new String[]{"RAW_DATA"}));
            MvcResult result=mvc.perform(post("/api/v1/verification/subscribe").header("Host","localhost").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
            result.getAsyncResult(5000);
            mvc.perform(asyncDispatch(result)).andExpect(content().string(containsString("event:RAW_DATA"))).andExpect(content().string(containsString("1791600000000001")));
        }
    }
    @Test void invalidSubscriptionReturnsJsonInsteadOfWritingResultAsEventStream() throws Exception {
        ObjectMapper mapper=new ObjectMapper();var algorithms=new AlgorithmManager(new PlatformManager(mapper));
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new ExperimentController(algorithms,new SimulationManager(new PacketGenerator(),mapper,algorithms),new VerificationManager(mapper))).build();
        String body=mapper.writeValueAsString(Map.of("platform",Map.of("baseUrl","http://127.0.0.1:1","collectorsPath","/collectors","pointsPath","/points","mapping",Map.of()),"target","bad/target","clientId","verify","events",new String[]{"RAW_DATA"}));
        mvc.perform(post("/api/v1/verification/subscribe").header("Host","localhost").accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.code").value(400));
    }
    @Test void sourceLookupForwardsExactMicrosecondIdentity() throws Exception {
        try(AlgorithmTest.Fixture f=new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/point-data/packet",e->{assertEquals("pointId=1&ts=1791600000000001",e.getRequestURI().getQuery());byte[] b="{\"code\":200,\"data\":{\"ts\":1791600000000001,\"timestamps\":[2],\"values\":[3]}}".getBytes(StandardCharsets.UTF_8);e.sendResponseHeaders(200,b.length);e.getResponseBody().write(b);e.close();});
            var result=new VerificationManager(new ObjectMapper()).lookup(new LookupReq(f.platform(),1L,1791600000000001L));assertEquals(1791600000000001L,result.get("ts").asLong());
        }
    }
}
