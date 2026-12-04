package com.boomy.simulator.controller;

import com.boomy.simulator.manager.AlgorithmManager;
import com.boomy.simulator.manager.PacketImportManager;
import com.boomy.simulator.manager.SimulationManager;
import com.boomy.simulator.manager.VerificationManager;
import com.boomy.simulator.model.AlgorithmModels.BatchInfo;
import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketInspection;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopReq;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopStopReq;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopsStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReceipt;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReq;
import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.boomy.simulator.model.AlgorithmModels.LoopReq;
import com.boomy.simulator.model.AlgorithmModels.LoopStatus;
import com.boomy.simulator.model.AlgorithmModels.PushAllReceipt;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.AlgorithmModels.SendReq;
import com.boomy.simulator.model.AlgorithmModels.SubscribeReq;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.Result;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ExperimentController {
    private final AlgorithmManager algorithms;
    private final SimulationManager simulation;
    private final VerificationManager verification;
    private final PacketImportManager packetImport;
    @PostMapping("/algorithms/load")
    public Result<Catalog> load(@Valid @RequestBody CatalogReq req,HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(algorithms.load(req));
    }
    @GetMapping("/simulations/batches")
    public Result<List<BatchInfo>> batches(){return Result.ok(simulation.batches());}
    @PostMapping("/algorithms/preview")
    public Result<List<Packet>> preview(@Valid @RequestBody SendReq req,HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.previewAlgorithm(req));
    }
    @PostMapping("/algorithms/send")
    public Result<BatchInfo> send(@Valid @RequestBody SendReq req,HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.sendAlgorithm(req));
    }
    @PostMapping("/algorithms/push-all")
    public Result<PushAllReceipt> pushAll(@Valid @RequestBody PushAllReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.pushAll(req));
    }
    @PostMapping("/algorithms/preview-all")
    public Result<List<Packet>> previewAll(@Valid @RequestBody PushAllReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.previewAll(req));
    }
    @PostMapping("/algorithms/loop/start")
    public Result<LoopStatus> startLoop(@Valid @RequestBody LoopReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.startLoop(req));
    }
    @RequestMapping(value = "/algorithms/loop/stop", method = {RequestMethod.POST, RequestMethod.GET})
    public Result<LoopStatus> stopLoop(HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(simulation.stopLoop());
    }
    @GetMapping("/algorithms/loop/status")
    public Result<LoopStatus> loopStatus() {
        return Result.ok(simulation.loopStatus());
    }
    @PostMapping("/packets/inspect")
    public Result<CustomPacketInspection> inspectPacket(@RequestBody CustomPacketReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(packetImport.inspect(req));
    }
    @PostMapping("/packets/publish")
    public Result<CustomPacketReceipt> publishPacket(@RequestBody CustomPacketReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(packetImport.publish(req));
    }
    @PostMapping("/packets/loop/start")
    public Result<CustomPacketLoopStatus> startPacketLoop(@RequestBody CustomPacketLoopReq req, HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(packetImport.startLoop(req));
    }
    @PostMapping("/packets/loop/stop")
    public Result<CustomPacketLoopStatus> stopPacketLoop(@RequestBody(required = false) CustomPacketLoopStopReq req, HttpServletRequest http) {
        WorkbenchController.checkOrigin(http);
        String taskId = req != null ? req.taskId() : null;
        return Result.ok(packetImport.stopLoop(taskId));
    }
    @PostMapping("/packets/loops/stop-all")
    public Result<CustomPacketLoopsStatus> stopAllPacketLoops(HttpServletRequest http) {
        WorkbenchController.checkOrigin(http);return Result.ok(packetImport.stopAllLoops());
    }
    @GetMapping("/packets/loop/status")
    public Result<CustomPacketLoopStatus> packetLoopStatus() {
        return Result.ok(packetImport.loopStatus());
    }
    @GetMapping("/packets/loops/status")
    public Result<CustomPacketLoopsStatus> packetLoopsStatus() {
        return Result.ok(packetImport.loopsStatus());
    }
    @PostMapping(value="/verification/subscribe",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@Valid @RequestBody SubscribeReq req,HttpServletRequest http) {
        WorkbenchController.checkOrigin(http);return verification.subscribe(req);
    }
    @PostMapping("/verification/packet")
    public Result<JsonNode> packet(@Valid @RequestBody LookupReq req,HttpServletRequest http) throws Exception {
        WorkbenchController.checkOrigin(http);return Result.ok(verification.lookup(req));
    }
    @ExceptionHandler({AsyncRequestNotUsableException.class, AsyncRequestTimeoutException.class})
    public void streamClosed() {
        // The response stream has ended; writing a JSON envelope here is invalid.
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> error(Exception ex) {
        String message=ex instanceof IllegalArgumentException?ex.getMessage():"请求失败，请检查平台配置、参数和运行状态";
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(new Result<>(400,message,null,System.currentTimeMillis()));
    }
}
