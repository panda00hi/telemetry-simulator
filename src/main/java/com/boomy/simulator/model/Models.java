package com.boomy.simulator.model;

import com.boomy.simulator.model.AlgorithmModels.LoopStatus;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

public final class Models {
    private Models() {}

    public record Result<T>(int code, String message, T data, long timestamp) {
        public static <T> Result<T> ok(T value) { return new Result<>(200, "success", value, System.currentTimeMillis()); }
    }
    public record PlatformReq(@NotBlank String baseUrl, String bearerToken,
                              @NotBlank String collectorsPath, @NotBlank String pointsPath,
                              @NotNull Map<String, String> mapping) {}
    public record Collector(String id, String code, String name, String type) {}
    public record Point(String id, String collectorId, String code, String name, String dataType, String unit) {}
    public record Assets(List<Collector> collectors, List<Point> points, long loadedAt) {}
    public record BrokerReq(@NotBlank String host, @Min(1) @Max(65535) int port,
                            String username, String password, boolean tls) {}
    public record Signal(@NotBlank @Size(max = 64) String code, @NotBlank String kind,
                         double offset, double amplitude, double frequency, double phase,
                         double noise, double min, double max, double step, double period,
                         String dataType) {
        public Signal(String code, String kind, double offset, double amplitude, double frequency,
                      double phase, double noise, double min, double max, double step, double period) {
            this(code, kind, offset, amplitude, frequency, phase, noise, min, max, step, period, null);
        }
    }
    public record RunReq(@NotBlank @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_]{0,63}") String code,
                         @NotBlank @Pattern(regexp = "daq|plc") String type,
                         @Min(1) @Max(1000000) int samples,
                         @Min(1) @Max(2147483647) long intervalUs,
                         @Min(10) @Max(86400000) long publishMs,
                         @Min(0) @DecimalMax("0.9") double jitter,
                         @Min(0) long count,
                         @NotBlank @Size(max = 512) String topicTemplate,
                         @NotEmpty @Size(max = 1000) List<@Valid Signal> signals, @Valid Plan algorithm) {
        public RunReq(String code, String type, int samples, long intervalUs, long publishMs, double jitter,
                      long count, String topicTemplate, List<Signal> signals) {
            this(code, type, samples, intervalUs, publishMs, jitter, count, topicTemplate, signals, null);
        }
    }
    public record StartReq(@NotEmpty @Size(max = 100) List<@Valid RunReq> collectors) {}
    public record StopReq(@NotNull List<String> codes) {}
    public record Packet(String topic, Object payload) {}
    public record LogEntry(long at, String code, String level, String message) {}
    public record RunStatus(String code, String state, long published, long bytes, long failures,
                            Long lastSentAt, long lastPacketBytes, String error) {}
    public record Status(boolean connected, String broker, List<RunStatus> runs, List<LogEntry> logs,
                         int pendingAlgorithms, LoopStatus algoLoop, int packetLoopRunningCount) {
        public Status(boolean connected, String broker, List<RunStatus> runs, List<LogEntry> logs, int pendingAlgorithms) {
            this(connected, broker, runs, logs, pendingAlgorithms, null, 0);
        }

        public Status(boolean connected, String broker, List<RunStatus> runs, List<LogEntry> logs,
                      int pendingAlgorithms, LoopStatus algoLoop) {
            this(connected, broker, runs, logs, pendingAlgorithms, algoLoop, 0);
        }
    }
}
