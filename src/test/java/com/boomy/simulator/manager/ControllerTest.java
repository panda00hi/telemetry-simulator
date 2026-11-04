package com.boomy.simulator.manager;

import com.boomy.simulator.controller.WorkbenchController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

class ControllerTest {
    MockMvc mvc;
    @BeforeEach void setup(){ObjectMapper mapper=new ObjectMapper();PacketGenerator generator=new PacketGenerator();mvc=MockMvcBuilders.standaloneSetup(new WorkbenchController(new PlatformManager(mapper),new SimulationManager(generator,mapper,new AlgorithmManager(new PlatformManager(mapper))),generator)).build();}
    @Test void previewValidatesAndDoesNotRequireBroker() throws Exception {
        mvc.perform(post("/api/v1/simulations/preview").header("Host","127.0.0.1:19090").header("Origin","http://127.0.0.1:19090").contentType(MediaType.APPLICATION_JSON).content("""
                {"code":"DAQ_A","type":"daq","samples":10,"intervalUs":1000,"publishMs":10,"jitter":0,"count":0,
                "topicTemplate":"phm/v1/collector/{collectorCode}/telemetry/up","signals":[{"code":"P","kind":"constant","offset":3,"amplitude":0,"frequency":0,"phase":0,"noise":0,"min":0,"max":1,"step":1,"period":10}]}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.payload.values[0][0]").value(3));
    }
    @Test void crossOriginWritesAreRejected() throws Exception {
        mvc.perform(post("/api/v1/brokers/disconnect").header("Host","127.0.0.1:19090").header("Origin","https://elsewhere.invalid")).andExpect(status().isBadRequest());
    }
    @Test void invalidBrokerPortAndEmptyBatchAreRejected() throws Exception {
        mvc.perform(post("/api/v1/brokers/connect").header("Host","localhost:19090").contentType(MediaType.APPLICATION_JSON).content("{\"host\":\"127.0.0.1\",\"port\":0}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/simulations/start").header("Host","localhost:19090").contentType(MediaType.APPLICATION_JSON).content("{\"collectors\":[]}")).andExpect(status().isBadRequest());
    }
    @Test void statusUsesUniformResultEnvelope() throws Exception {
        mvc.perform(get("/api/v1/simulations/status")).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200)).andExpect(jsonPath("$.data.connected").value(false));
    }
}
