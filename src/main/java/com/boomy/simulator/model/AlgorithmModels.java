package com.boomy.simulator.model;

import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.PlatformReq;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

public final class AlgorithmModels {
    private AlgorithmModels() {}

    public record CatalogReq(
            @Valid @NotNull PlatformReq platform,
            @NotBlank String devicesPath,
            @NotBlank String componentsPath,
            @NotBlank String featuresPath
    ) {}

    public record Device(String id, String code, String name) {}

    public record SourcePoint(String id, String code, String name, String collectorCode) {}

    public record Feature(
            String id,
            String code,
            String name,
            int seq,
            String type,
            String unit,
            List<SourcePoint> points
    ) {
        public Feature(String id, String code, String name, int seq, String unit, List<SourcePoint> points) {
            this(id, code, name, seq, null, unit, points);
        }
    }

    public record Group(
            String key,
            String deviceCode,
            String deviceName,
            String subsystemCode,
            String subsystemName,
            String componentCode,
            String componentName,
            String algorithmCode,
            String sourceType,
            String scoreMetric,
            List<Feature> features
    ) {
        public Group(String key, String deviceCode, String deviceName, String componentCode,
                     String componentName, String algorithmCode, String sourceType, String scoreMetric, List<Feature> features) {
            this(key, deviceCode, deviceName, deviceCode, deviceName, componentCode, componentName, algorithmCode, sourceType, scoreMetric, features);
        }

        public Group(String key, String deviceCode, String deviceName, String componentCode,
                     String componentName, String algorithmCode, String sourceType, List<Feature> features) {
            this(key, deviceCode, deviceName, deviceCode, deviceName, componentCode, componentName, algorithmCode, sourceType, null, features);
        }

        public Group(String key, String deviceCode, String deviceName, String componentCode,
                     String componentName, String algorithmCode, List<Feature> features) {
            this(key, deviceCode, deviceName, deviceCode, deviceName, componentCode, componentName, algorithmCode, "daq", null, features);
        }

        public String effectiveSubsystemCode() {
            return subsystemCode != null && !subsystemCode.isBlank() ? subsystemCode : deviceCode;
        }
    }

    public record Catalog(
            String id,
            String baseUrl,
            List<Device> devices,
            List<Group> groups,
            long loadedAt,
            Map<String, List<String>> subsystemPlcPoints
    ) {
        public Catalog(String id, String baseUrl, List<Device> devices, List<Group> groups, long loadedAt) {
            this(id, baseUrl, devices, groups, loadedAt, Map.of());
        }
    }

    public record Rule(
            @NotBlank String featureId,
            @Pattern(regexp = "manual|rms|peak") String method,
            String pointId,
            @NotNull Double value
    ) {}

    public record Plan(
            @NotBlank String catalogId,
            @NotBlank String groupKey,
            @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_]{0,63}") String producerCode,
            @Min(0) @Max(60000) int delayMs,
            boolean sendFeature,
            boolean sendDiag,
            @Min(0) @Max(3) int healthState,
            @Min(0) @Max(1) int faultAlarmFlag,
            @NotNull @Size(max = 1000) List<@Valid Rule> rules,
            Double score,
            Double dqScore,
            Boolean includeCorrelation,
            Boolean includeImportance,
            Integer dataLen
    ) {
        public Plan(String catalogId, String groupKey, String producerCode, int delayMs,
                    boolean sendFeature, boolean sendDiag, int healthState, int faultAlarmFlag,
                    List<Rule> rules) {
            this(catalogId, groupKey, producerCode, delayMs, sendFeature, sendDiag, healthState, faultAlarmFlag, rules,
                    null, null, true, false, null);
        }

        public Plan(String catalogId, String groupKey, String producerCode, int delayMs,
                    boolean sendFeature, boolean sendDiag, int healthState, int faultAlarmFlag,
                    List<Rule> rules, Double score) {
            this(catalogId, groupKey, producerCode, delayMs, sendFeature, sendDiag, healthState, faultAlarmFlag, rules,
                    score, null, true, false, null);
        }
    }

    public record SendReq(@NotBlank String batchId, @Valid @NotNull Plan plan) {}

    public record BatchInfo(
            String id,
            String collectorCode,
            long ts,
            long createdAt,
            int samples,
            List<String> fields,
            boolean featurePublished,
            boolean diagPublished,
            String state,
            String error
    ) {}

    public record SubscribeReq(
            PlatformReq platform,
            @NotBlank String clientId,
            @NotBlank String channel,
            Long componentId,
            String sourceType,
            List<Long> ids
    ) {
        public SubscribeReq(PlatformReq platform, String clientId, String channel) {
            this(platform, clientId, channel, null, null, null);
        }

        public SubscribeReq(String clientId, String channel) {
            this(null, clientId, channel, null, null, null);
        }
    }

    public record LookupReq(PlatformReq platform, @NotNull @Positive Long pointId, @NotNull @PositiveOrZero Long ts) {}

    public record ComponentFaultConfig(
            Integer healthState,
            Integer faultAlarmFlag,
            Integer delaySeconds,
            Integer durationSeconds,
            Double score
    ) {
        public ComponentFaultConfig(Integer healthState, Integer faultAlarmFlag, Integer delaySeconds, Integer durationSeconds) {
            this(healthState, faultAlarmFlag, delaySeconds, durationSeconds, null);
        }
    }

    public record ControlConfig(
            Integer state,
            List<String> names,
            List<Double> present,
            List<Double> lower,
            List<Double> upper,
            Integer weightSamples
    ) {}

    public record PushAllReq(
            String catalogId,
            String producerCode,
            String mode,
            String deviceCode,
            String subsystemCode,
            String groupKey,
            List<String> groupKeys,
            Integer healthState,
            Integer faultAlarmFlag,
            Double jxScore,
            Double dqScore,
            Double gyScore,
            String scenario,
            Boolean addNoise,
            Boolean includeCorrelation,
            Boolean includeImportance,
            ControlConfig control,
            Long ts,
            Map<String, ComponentFaultConfig> faults
    ) {
        public PushAllReq(String catalogId, String producerCode, String mode, String deviceCode, String groupKey,
                          Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore,
                          String scenario, Boolean addNoise, Long ts) {
            this(catalogId, producerCode, mode, deviceCode, null, groupKey, null, healthState, faultAlarmFlag,
                    jxScore, 0.0, gyScore, scenario, addNoise, true, true, null, ts, null);
        }

        public PushAllReq(String catalogId, String producerCode, String mode, String deviceCode, String groupKey,
                          List<String> groupKeys, Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore,
                          String scenario, Boolean addNoise, Long ts) {
            this(catalogId, producerCode, mode, deviceCode, null, groupKey, groupKeys, healthState, faultAlarmFlag,
                    jxScore, 0.0, gyScore, scenario, addNoise, true, true, null, ts, null);
        }

        public PushAllReq(String catalogId, String producerCode, String mode, String deviceCode, String groupKey,
                          List<String> groupKeys, Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore,
                          String scenario, Boolean addNoise, Long ts, Map<String, ComponentFaultConfig> faults) {
            this(catalogId, producerCode, mode, deviceCode, null, groupKey, groupKeys, healthState, faultAlarmFlag,
                    jxScore, 0.0, gyScore, scenario, addNoise, true, true, null, ts, faults);
        }
    }

    public record PushAllReceipt(
            long ts,
            int totalGroups,
            int mechanicalGroups,
            int processGroups,
            int controlGroups,
            int devicesCount,
            List<String> topics,
            List<Packet> packets,
            String status
    ) {
        public PushAllReceipt(long ts, int totalGroups, int mechanicalGroups, int processGroups,
                              int devicesCount, List<String> topics, List<Packet> packets, String status) {
            this(ts, totalGroups, mechanicalGroups, processGroups, 0, devicesCount, topics, packets, status);
        }
    }

    public record LoopReq(
            String catalogId,
            String producerCode,
            int intervalMs,
            Integer jxIntervalMs,
            Integer gyIntervalMs,
            Integer controlIntervalMs,
            Boolean includeControl,
            Integer healthState,
            Integer faultAlarmFlag,
            Double jxScore,
            Double dqScore,
            Double gyScore,
            String scenario,
            Boolean addNoise,
            Boolean includeCorrelation,
            Boolean includeImportance,
            ControlConfig control,
            Map<String, ComponentFaultConfig> faults
    ) {
        public LoopReq(String catalogId, String producerCode, int intervalMs, Integer healthState, Integer faultAlarmFlag,
                       Double jxScore, Double gyScore, String scenario, Boolean addNoise) {
            this(catalogId, producerCode, intervalMs, 1000, 50, 1000, true, healthState, faultAlarmFlag,
                    jxScore, 0.0, gyScore, scenario, addNoise, true, true, null, null);
        }

        public LoopReq(String catalogId, String producerCode, int intervalMs, Integer jxIntervalMs, Integer gyIntervalMs,
                       Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore, String scenario, Boolean addNoise) {
            this(catalogId, producerCode, intervalMs, jxIntervalMs, gyIntervalMs, 1000, true, healthState, faultAlarmFlag,
                    jxScore, 0.0, gyScore, scenario, addNoise, true, true, null, null);
        }

        public PushAllReq pushAllReq(String mode) {
            return new PushAllReq(catalogId, producerCode, mode, null, null, null, null, healthState, faultAlarmFlag,
                    jxScore, dqScore, gyScore, scenario, addNoise, includeCorrelation, includeImportance, control, null, faults);
        }

        public PushAllReq pushAllReq() {
            return pushAllReq("all");
        }
    }

    public record LoopStatus(
            boolean running,
            int intervalMs,
            int jxIntervalMs,
            int gyIntervalMs,
            int controlIntervalMs,
            long packetsSent,
            long groupsSent,
            long lastTs,
            String error
    ) {
        public LoopStatus(boolean running, int intervalMs, long packetsSent, long groupsSent, long lastTs, String error) {
            this(running, intervalMs, 1000, 50, 1000, packetsSent, groupsSent, lastTs, error);
        }

        public LoopStatus(boolean running, int intervalMs, int jxIntervalMs, int gyIntervalMs,
                          long packetsSent, long groupsSent, long lastTs, String error) {
            this(running, intervalMs, jxIntervalMs, gyIntervalMs, 1000, packetsSent, groupsSent, lastTs, error);
        }
    }

    public record CustomPacketReq(
            String kind,
            String topic,
            String producerCode,
            String collectorCode,
            String topicTemplate,
            Boolean rewriteTimestamp,
            String fileName,
            @NotNull JsonNode payload,
            String catalogId
    ) {
        public CustomPacketReq(
                String kind,
                String topic,
                String producerCode,
                String collectorCode,
                String topicTemplate,
                Boolean rewriteTimestamp,
                String fileName,
                JsonNode payload
        ) {
            this(kind, topic, producerCode, collectorCode, topicTemplate, rewriteTimestamp, fileName, payload, null);
        }
    }

    public record CustomPacketInspection(
            String detectedKind,
            String topic,
            int bytes,
            int maxBytes,
            Long timestampUs,
            boolean rewrittenTimestamp,
            List<String> subsystems,
            int componentCount,
            int featureGroupCount,
            List<String> warnings,
            JsonNode payload
    ) {}

    public record CustomPacketReceipt(
            String detectedKind,
            String topic,
            int bytes,
            Long timestampUs,
            boolean rewrittenTimestamp,
            List<String> subsystems,
            int componentCount,
            int featureGroupCount,
            List<String> warnings,
            JsonNode payload,
            String status
    ) {}

    public record CustomPacketLoopReq(
            String taskId,
            String kind,
            String topic,
            String producerCode,
            String collectorCode,
            String topicTemplate,
            Boolean rewriteTimestamp,
            String fileName,
            @NotNull JsonNode payload,
            Integer intervalMs,
            Double jitterPct,
            Integer maxCount,
            String catalogId
    ) {
        public CustomPacketLoopReq(
                String taskId,
                String kind,
                String topic,
                String producerCode,
                String collectorCode,
                String topicTemplate,
                Boolean rewriteTimestamp,
                String fileName,
                JsonNode payload,
                Integer intervalMs,
                Double jitterPct,
                Integer maxCount
        ) {
            this(taskId, kind, topic, producerCode, collectorCode, topicTemplate,
                    rewriteTimestamp, fileName, payload, intervalMs, jitterPct, maxCount, null);
        }

        public CustomPacketLoopReq(
                String kind,
                String topic,
                String producerCode,
                String collectorCode,
                String topicTemplate,
                Boolean rewriteTimestamp,
                String fileName,
                JsonNode payload,
                Integer intervalMs,
                Double jitterPct,
                Integer maxCount
        ) {
            this(null, kind, topic, producerCode, collectorCode, topicTemplate,
                    rewriteTimestamp, fileName, payload, intervalMs, jitterPct, maxCount, null);
        }
    }

    public record CustomPacketLoopStopReq(String taskId) {}

    public record CustomPacketLoopStatus(
            String taskId,
            boolean running,
            String detectedKind,
            String topic,
            String fileName,
            int intervalMs,
            double jitterPct,
            Integer maxCount,
            long sentCount,
            long failedCount,
            Long lastSentAt,
            Long lastTimestampUs,
            int lastBytes,
            String lastError,
            JsonNode lastPayload
    ) {}

    public record CustomPacketLoopsStatus(
            int runningCount,
            List<CustomPacketLoopStatus> tasks
    ) {}
}
