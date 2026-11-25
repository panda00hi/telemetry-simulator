package com.boomy.simulator.controller;

import com.boomy.simulator.manager.PacketGenerator;
import com.boomy.simulator.manager.PlatformManager;
import com.boomy.simulator.manager.SimulationManager;
import com.boomy.simulator.model.Models.Assets;
import com.boomy.simulator.model.Models.BrokerReq;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.Result;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.StartReq;
import com.boomy.simulator.model.Models.Status;
import com.boomy.simulator.model.Models.StopReq;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class WorkbenchController {
    private final PlatformManager platform;
    private final SimulationManager simulation;
    private final PacketGenerator generator;

    @PostMapping("/platforms/load")
    public Result<Assets> load(@Valid @RequestBody PlatformReq req, HttpServletRequest http) throws Exception {
        checkOrigin(http); return Result.ok(platform.load(req));
    }
    @PostMapping("/brokers/connect")
    public Result<Void> connect(@Valid @RequestBody BrokerReq req, HttpServletRequest http) throws Exception {
        checkOrigin(http); simulation.connect(req); return Result.ok(null);
    }
    @PostMapping("/brokers/disconnect")
    public Result<Void> disconnect(HttpServletRequest http) throws Exception {
        checkOrigin(http); simulation.disconnect(); return Result.ok(null);
    }
    @PostMapping("/simulations/start")
    public Result<Void> start(@Valid @RequestBody StartReq req, HttpServletRequest http) {
        checkOrigin(http); simulation.start(req.collectors()); return Result.ok(null);
    }
    @PostMapping("/simulations/stop")
    public Result<Void> stop(@Valid @RequestBody StopReq req, HttpServletRequest http) {
        checkOrigin(http); simulation.stop(req.codes()); return Result.ok(null);
    }
    @PostMapping("/simulations/preview")
    public Result<Packet> preview(@Valid @RequestBody RunReq req, HttpServletRequest http) {
        checkOrigin(http); generator.validate(req);
        return Result.ok(generator.generate(req, SimulationManager.currentMicroseconds() - (long) Math.ceil((req.samples() - 1) * req.intervalUs() * (1 + (req.type().equals("plc") ? req.jitter() : 0))), 0));
    }
    @GetMapping("/simulations/status")
    public Result<Status> status() { return Result.ok(simulation.status()); }

    static void checkOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !origin.equals("http://" + request.getHeader("Host"))) {
            throw new IllegalArgumentException("仅允许本地工作台同源操作");
        }
        String host = URI.create("http://" + request.getHeader("Host")).getHost();
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host) && !"[::1]".equals(host)) {
            throw new IllegalArgumentException("请通过 localhost 或 127.0.0.1 访问工作台");
        }
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> error(Exception ex) {
        String message = ex instanceof IllegalArgumentException ? ex.getMessage()
                : ex instanceof MethodArgumentNotValidException ? "参数校验失败，请检查必填项、数值范围和编码"
                : "操作失败（" + ex.getClass().getSimpleName() + "），请检查连接与接口配置";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new Result<>(400, message, null, System.currentTimeMillis()));
    }
}
