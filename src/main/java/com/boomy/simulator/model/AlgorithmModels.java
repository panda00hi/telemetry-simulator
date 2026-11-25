package com.boomy.simulator.model;

import com.boomy.simulator.model.Models.PlatformReq;
import com.boomy.simulator.model.Models.Packet;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.List;

public final class AlgorithmModels {
    private AlgorithmModels() {}
    public record CatalogReq(@Valid @NotNull PlatformReq platform, @NotBlank String devicesPath,
                             @NotBlank String componentsPath, @NotBlank String featuresPath) {}
    public record Device(String id, String code, String name) {}
    public record SourcePoint(String id, String code, String name, String collectorCode) {}
    public record Feature(String id, String code, String name, int seq, String unit, List<SourcePoint> points) {}
    public record Group(String key, String deviceCode, String deviceName, String componentCode,
                        String componentName, String algorithmCode, String sourceType, String scoreMetric, List<Feature> features) {
        public Group(String key, String deviceCode, String deviceName, String componentCode,
                     String componentName, String algorithmCode, String sourceType, List<Feature> features) {
            this(key, deviceCode, deviceName, componentCode, componentName, algorithmCode, sourceType, null, features);
        }
        public Group(String key, String deviceCode, String deviceName, String componentCode,
                     String componentName, String algorithmCode, List<Feature> features) {
            this(key, deviceCode, deviceName, componentCode, componentName, algorithmCode, "daq", null, features);
        }
    }
    public record Catalog(String id, String baseUrl, List<Device> devices, List<Group> groups, long loadedAt) {}
    public record Rule(@NotBlank String featureId, @Pattern(regexp="manual|rms|peak") String method,
                       String pointId, @NotNull Double value) {}
    public record Plan(@NotBlank String catalogId, @NotBlank String groupKey,
                       @Pattern(regexp="[A-Za-z_][A-Za-z0-9_]{0,63}") String producerCode,
                       @Min(0) @Max(60000) int delayMs, boolean sendFeature, boolean sendDiag,
                       @Min(0) @Max(3) int healthState, @Min(0) int faultAlarmFlag,
                       @NotNull @Size(max=1000) List<@Valid Rule> rules,
                       Double score) {
        public Plan(String catalogId, String groupKey, String producerCode, int delayMs,
                    boolean sendFeature, boolean sendDiag, int healthState, int faultAlarmFlag,
                    List<Rule> rules) {
            this(catalogId, groupKey, producerCode, delayMs, sendFeature, sendDiag, healthState, faultAlarmFlag, rules, null);
        }
    }
    public record SendReq(@NotBlank String batchId, @Valid @NotNull Plan plan) {}
    public record BatchInfo(String id, String collectorCode, long ts, long createdAt, int samples,
                            List<String> fields, boolean featurePublished, boolean diagPublished, String state, String error) {}
    public record SubscribeReq(PlatformReq platform,
                               @NotBlank String clientId,
                               @NotBlank String channel,
                               Long componentId,
                               String sourceType,
                               List<Long> ids) {
        public SubscribeReq(PlatformReq platform, String clientId, String channel) {
            this(platform, clientId, channel, null, null, null);
        }
        public SubscribeReq(String clientId, String channel) {
            this(null, clientId, channel, null, null, null);
        }
    }
    public record LookupReq(PlatformReq platform, @NotNull @Positive Long pointId,
                            @NotNull @PositiveOrZero Long ts) {}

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

    public record PushAllReq(
            String catalogId,
            String producerCode,
            String mode,
            String deviceCode,
            String groupKey,
            List<String> groupKeys,
            Integer healthState,
            Integer faultAlarmFlag,
            Double jxScore,
            Double gyScore,
            String scenario,
            Boolean addNoise,
            Long ts,
            java.util.Map<String, ComponentFaultConfig> faults
    ) {
        public PushAllReq(String catalogId, String producerCode, String mode, String deviceCode, String groupKey,
                          Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore,
                          String scenario, Boolean addNoise, Long ts) {
            this(catalogId, producerCode, mode, deviceCode, groupKey, null, healthState, faultAlarmFlag, jxScore, gyScore, scenario, addNoise, ts, null);
        }

        public PushAllReq(String catalogId, String producerCode, String mode, String deviceCode, String groupKey,
                          List<String> groupKeys, Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore,
                          String scenario, Boolean addNoise, Long ts) {
            this(catalogId, producerCode, mode, deviceCode, groupKey, groupKeys, healthState, faultAlarmFlag, jxScore, gyScore, scenario, addNoise, ts, null);
        }
    }

    public record PushAllReceipt(
            long ts,
            int totalGroups,
            int mechanicalGroups,
            int processGroups,
            int devicesCount,
            List<String> topics,
            List<Packet> packets,
            String status
    ) {}

    public record LoopReq(
            String catalogId,
            String producerCode,
            int intervalMs,
            Integer jxIntervalMs,
            Integer gyIntervalMs,
            Integer healthState,
            Integer faultAlarmFlag,
            Double jxScore,
            Double gyScore,
            String scenario,
            Boolean addNoise,
            java.util.Map<String, ComponentFaultConfig> faults
    ) {
        public LoopReq(String catalogId, String producerCode, int intervalMs, Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore, String scenario, Boolean addNoise) {
            this(catalogId, producerCode, intervalMs, 1000, 50, healthState, faultAlarmFlag, jxScore, gyScore, scenario, addNoise, null);
        }

        public LoopReq(String catalogId, String producerCode, int intervalMs, Integer jxIntervalMs, Integer gyIntervalMs, Integer healthState, Integer faultAlarmFlag, Double jxScore, Double gyScore, String scenario, Boolean addNoise) {
            this(catalogId, producerCode, intervalMs, jxIntervalMs, gyIntervalMs, healthState, faultAlarmFlag, jxScore, gyScore, scenario, addNoise, null);
        }

        public PushAllReq pushAllReq(String mode) {
            return new PushAllReq(catalogId, producerCode, mode, null, null, null, healthState, faultAlarmFlag, jxScore, gyScore, scenario, addNoise, null, faults);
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
            long packetsSent,
            long groupsSent,
            long lastTs,
            String error
    ) {
        public LoopStatus(boolean running, int intervalMs, long packetsSent, long groupsSent, long lastTs, String error) {
            this(running, intervalMs, 1000, 50, packetsSent, groupsSent, lastTs, error);
        }
    }
}
