package com.boomy.simulator.manager;

import com.boomy.simulator.controller.ApiExceptionHandler;
import com.boomy.simulator.controller.ExperimentController;
import com.boomy.simulator.controller.WorkbenchController;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ControllerTest {
    MockMvc mvc;

    @BeforeEach
    void setup() {
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        PacketGenerator generator = new PacketGenerator();
        PlatformManager platform = new PlatformManager(mapper);
        AlgorithmManager algorithms = new AlgorithmManager(platform, mapper);
        SimulationManager simulation = new SimulationManager(generator, mapper, algorithms);
        PacketImportManager packetImport = new PacketImportManager(algorithms, simulation, mapper);
        mvc = MockMvcBuilders.standaloneSetup(
                        new WorkbenchController(platform, simulation, generator),
                        new ExperimentController(algorithms, simulation, new VerificationManager(mapper), packetImport)
                )
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @Test
    void previewValidatesAndDoesNotRequireBroker() throws Exception {
        mvc.perform(post("/api/v1/simulations/preview").header("Host", "127.0.0.1:19090").header("Origin", "http://127.0.0.1:19090").contentType(MediaType.APPLICATION_JSON).content("""
                {"code":"DAQ_A","type":"daq","samples":10,"intervalUs":1000,"publishMs":10,"jitter":0,"count":0,
                "topicTemplate":"phm/v1/collector/{collectorCode}/telemetry/up","signals":[{"code":"P","kind":"constant","offset":3,"amplitude":0,"frequency":0,"phase":0,"noise":0,"min":0,"max":1,"step":1,"period":10}]}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.payload.values[0][0]").value(3));
    }

    @Test
    void crossOriginWritesAreRejected() throws Exception {
        mvc.perform(post("/api/v1/brokers/disconnect").header("Host", "127.0.0.1:19090").header("Origin", "https://elsewhere.invalid")).andExpect(status().isBadRequest());
    }

    @Test
    void invalidBrokerPortAndEmptyBatchAreRejectedWithFieldNames() throws Exception {
        mvc.perform(post("/api/v1/brokers/connect").header("Host", "localhost:19090").contentType(MediaType.APPLICATION_JSON).content("{\"host\":\"127.0.0.1\",\"port\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("port")));
        mvc.perform(post("/api/v1/simulations/start").header("Host", "localhost:19090").contentType(MediaType.APPLICATION_JSON).content("{\"collectors\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("collectors")));
    }

    @Test
    void statusUsesUniformResultEnvelopeIncludingPacketLoopRunningCount() throws Exception {
        mvc.perform(get("/api/v1/simulations/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.connected").value(false))
                .andExpect(jsonPath("$.data.packetLoopRunningCount").value(0));
    }

    @Test
    void algorithmLoopStopRejectsGetAndAllowsPost() throws Exception {
        mvc.perform(get("/api/v1/algorithms/loop/stop").header("Host", "127.0.0.1:19090"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(405));
        mvc.perform(post("/api/v1/algorithms/loop/stop")
                        .header("Host", "127.0.0.1:19090")
                        .header("Origin", "http://127.0.0.1:19090"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.running").value(false));
    }

    @Test
    void unknownJsonPropertySurfacesClearFieldName() throws Exception {
        mvc.perform(post("/api/v1/brokers/connect")
                        .header("Host", "localhost:19090")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"host\":\"127.0.0.1\",\"port\":1883,\"bogusField\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("bogusField")));
    }
}
