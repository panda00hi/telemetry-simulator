package com.boomy.simulator.manager;

import com.boomy.simulator.controller.ApiExceptionHandler;
import com.boomy.simulator.controller.ExperimentController;
import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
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
        ObjectMapper mapper = new ObjectMapper();
        try (AlgorithmTest.Fixture f = new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/stream/points", e -> {
                assertEquals("Bearer test-token", e.getRequestHeaders().getFirst("Authorization"));
                assertTrue(e.getRequestURI().getQuery().contains("componentId=1"));
                assertTrue(e.getRequestURI().getQuery().contains("clientId=verify"));
                byte[] bytes = "event: RAW_DATA\ndata: {\"event\":\"RAW_DATA\",\"data\":{\"ts\":1791600000000001}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "text/event-stream");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });
            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(new ExperimentController(algorithms, simulation, new VerificationManager(mapper), new PacketImportManager(algorithms, simulation, mapper))).setControllerAdvice(new ApiExceptionHandler()).build();
            String body = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "bearerToken", "test-token", "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "points",
                    "componentId", 1,
                    "clientId", "verify"
            ));
            MvcResult result = mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
            result.getAsyncResult(5000);
            mvc.perform(asyncDispatch(result)).andExpect(content().string(containsString("event:RAW_DATA"))).andExpect(content().string(containsString("1791600000000001")));
        }
    }

    @Test void invalidSubscriptionReturnsJsonInsteadOfWritingResultAsEventStream() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var algorithms = new AlgorithmManager(new PlatformManager(mapper));
        var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ExperimentController(algorithms, simulation, new VerificationManager(mapper), new PacketImportManager(algorithms, simulation, mapper))).setControllerAdvice(new ApiExceptionHandler()).build();
        String body = mapper.writeValueAsString(Map.of(
                "platform", Map.of("baseUrl", "http://127.0.0.1:1", "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                "channel", "invalid_channel",
                "clientId", "verify"
        ));
        mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.code").value(400));
    }

    @Test void sourceLookupForwardsExactMicrosecondIdentity() throws Exception {
        try (AlgorithmTest.Fixture f = new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/point-data/packet", e -> {
                assertEquals("pointId=1&ts=1791600000000001", e.getRequestURI().getQuery());
                byte[] b = "{\"code\":200,\"data\":{\"ts\":1791600000000001,\"timestamps\":[2],\"values\":[3]}}".getBytes(StandardCharsets.UTF_8);
                e.sendResponseHeaders(200, b.length);
                e.getResponseBody().write(b);
                e.close();
            });
            var result = new VerificationManager(new ObjectMapper()).lookup(new LookupReq(f.platform(), 1L, 1791600000000001L));
            assertEquals(1791600000000001L, result.get("ts").asLong());
        }
    }

    @Test void streamPointsFeaturesAndOverviewEndpoints() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (AlgorithmTest.Fixture f = new AlgorithmTest.Fixture()) {
            f.server.createContext("/api/v1/stream/points", e -> {
                assertTrue(e.getRequestURI().getQuery().contains("componentId=1"));
                assertTrue(e.getRequestURI().getQuery().contains("clientId=test-pts"));
                byte[] bytes = "event: RAW_DATA\ndata: {\"event\":\"RAW_DATA\",\"data\":{\"ts\":1791600000000002}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "text/event-stream");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });
            f.server.createContext("/api/v1/stream/hf/points", e -> {
                assertTrue(e.getRequestURI().getQuery().contains("ids=1%2C2") || e.getRequestURI().getQuery().contains("ids=1,2"));
                assertTrue(e.getRequestURI().getQuery().contains("clientId=test-hf"));
                byte[] bytes = "event: RAW_DATA\ndata: {\"event\":\"RAW_DATA\",\"data\":{\"ts\":1791600000000003}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "text/event-stream");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });
            f.server.createContext("/api/v1/stream/features", e -> {
                assertTrue(e.getRequestURI().getQuery().contains("componentId=1"));
                assertTrue(e.getRequestURI().getQuery().contains("clientId=test-feat"));
                assertTrue(e.getRequestURI().getQuery().contains("sourceType=daq"));
                byte[] bytes = "event: FEATURE_VALUES\ndata: {\"event\":\"FEATURE_VALUES\",\"data\":{\"items\":[{\"id\":10,\"value\":3.14}]}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "text/event-stream");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });
            f.server.createContext("/api/v1/stream/overview", e -> {
                assertTrue(e.getRequestURI().getQuery().contains("clientId=test-ovw"));
                byte[] bytes = "event: OVERVIEW_SNAPSHOT\ndata: {\"event\":\"OVERVIEW_SNAPSHOT\",\"data\":{\"summary\":{\"health\":{\"score\":95.0}}}}\n\n".getBytes(StandardCharsets.UTF_8);
                e.getResponseHeaders().add("Content-Type", "text/event-stream");
                e.sendResponseHeaders(200, bytes.length);
                e.getResponseBody().write(bytes);
                e.close();
            });

            var algorithms = new AlgorithmManager(new PlatformManager(mapper));
            var simulation = new SimulationManager(new PacketGenerator(), mapper, algorithms);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(new ExperimentController(algorithms, simulation, new VerificationManager(mapper), new PacketImportManager(algorithms, simulation, mapper))).setControllerAdvice(new ApiExceptionHandler()).build();

            // 1. Points stream
            String ptsBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "points",
                    "componentId", 1,
                    "clientId", "test-pts"
            ));
            MvcResult resPts = mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").contentType(MediaType.APPLICATION_JSON).content(ptsBody)).andExpect(request().asyncStarted()).andReturn();
            resPts.getAsyncResult(5000);
            mvc.perform(asyncDispatch(resPts)).andExpect(content().string(containsString("event:RAW_DATA"))).andExpect(content().string(containsString("1791600000000002")));

            // 2. Features stream
            String featBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "features",
                    "componentId", 1,
                    "sourceType", "daq",
                    "clientId", "test-feat"
            ));
            MvcResult resFeat = mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").contentType(MediaType.APPLICATION_JSON).content(featBody)).andExpect(request().asyncStarted()).andReturn();
            resFeat.getAsyncResult(5000);
            mvc.perform(asyncDispatch(resFeat)).andExpect(content().string(containsString("event:FEATURE_VALUES"))).andExpect(content().string(containsString("3.14")));

            // 3. Overview stream
            String ovwBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "overview",
                    "clientId", "test-ovw"
            ));
            MvcResult resOvw = mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").contentType(MediaType.APPLICATION_JSON).content(ovwBody)).andExpect(request().asyncStarted()).andReturn();
            resOvw.getAsyncResult(5000);
            mvc.perform(asyncDispatch(resOvw)).andExpect(content().string(containsString("event:OVERVIEW_SNAPSHOT"))).andExpect(content().string(containsString("95.0")));

            // 4. Unified HF points stream (/api/v1/stream/hf/points)
            String hfBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "hf/points",
                    "ids", List.of(1, 2),
                    "clientId", "test-hf"
            ));
            MvcResult resHf = mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").contentType(MediaType.APPLICATION_JSON).content(hfBody)).andExpect(request().asyncStarted()).andReturn();
            resHf.getAsyncResult(5000);
            mvc.perform(asyncDispatch(resHf)).andExpect(content().string(containsString("event:RAW_DATA"))).andExpect(content().string(containsString("1791600000000003")));

            // 5. Removed legacy channel name rejected with HTTP 400 JSON
            String legacyBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "daq-points",
                    "ids", List.of(1, 2),
                    "clientId", "test-legacy"
            ));
            mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON).content(legacyBody))
                    .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.code").value(400));

            // 6. Duplicate HF IDs rejected with HTTP 400 JSON
            String dupBody = mapper.writeValueAsString(Map.of(
                    "platform", Map.of("baseUrl", f.platform().baseUrl(), "collectorsPath", "/collectors", "pointsPath", "/points", "mapping", Map.of()),
                    "channel", "hf/points",
                    "ids", List.of(1, 1),
                    "clientId", "test-dup"
            ));
            mvc.perform(post("/api/v1/verification/subscribe").header("Host", "localhost").accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON).content(dupBody))
                    .andExpect(status().isBadRequest()).andExpect(content().contentType(MediaType.APPLICATION_JSON)).andExpect(jsonPath("$.code").value(400));
        }
    }
}
