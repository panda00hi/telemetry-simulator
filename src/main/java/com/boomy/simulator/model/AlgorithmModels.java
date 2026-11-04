package com.boomy.simulator.model;

import com.boomy.simulator.model.Models.PlatformReq;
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
                        String componentName, String algorithmCode, List<Feature> features) {}
    public record Catalog(String id, String baseUrl, List<Device> devices, List<Group> groups, long loadedAt) {}
    public record Rule(@NotBlank String featureId, @Pattern(regexp="manual|rms|peak") String method,
                       String pointId, @NotNull Double value) {}
    public record Plan(@NotBlank String catalogId, @NotBlank String groupKey,
                       @Pattern(regexp="[A-Za-z_][A-Za-z0-9_]{0,63}") String producerCode,
                       @Min(0) @Max(60000) int delayMs, boolean sendFeature, boolean sendDiag,
                       @Min(0) @Max(3) int healthState, @Min(0) int faultAlarmFlag,
                       @NotNull @Size(max=1000) List<@Valid Rule> rules) {}
    public record SendReq(@NotBlank String batchId, @Valid @NotNull Plan plan) {}
    public record BatchInfo(String id, String collectorCode, long ts, long createdAt, int samples,
                            List<String> fields, boolean featurePublished, boolean diagPublished, String state, String error) {}
    public record SubscribeReq(@Valid @NotNull PlatformReq platform, @NotBlank String target,
                               @NotBlank String clientId, List<Long> pointIds, List<Long> featureIds,
                               @NotEmpty List<@Pattern(regexp="RAW_DATA|ALGO_FEATURE|STATUS_DASHBOARD") String> events) {}
    public record LookupReq(@Valid @NotNull PlatformReq platform, @NotNull @Positive Long pointId,
                            @NotNull @PositiveOrZero Long ts) {}
}
