package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.ComponentFaultConfig;
import com.boomy.simulator.model.AlgorithmModels.ControlConfig;
import com.boomy.simulator.model.AlgorithmModels.Device;
import com.boomy.simulator.model.AlgorithmModels.Feature;
import com.boomy.simulator.model.AlgorithmModels.Group;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.AlgorithmModels.SourcePoint;
import com.boomy.simulator.model.Models.Collector;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.Point;
import com.boomy.simulator.model.Models.RunReq;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Component
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class AlgorithmManager {
    private static final Set<String> ALLOWED_MODES = Set.of(
            "all", "jx", "gy", "control", "device", "subsystem", "single", "selected"
    );
    private static final Map<String, String> DAQ_TYPE_TO_FIELD = Map.ofEntries(
            Map.entry("vib", "vib_feature"),
            Map.entry("vibration", "vib_feature"),
            Map.entry("current", "current_feature"),
            Map.entry("voltage", "voltage_feature"),
            Map.entry("noise", "noise_feature"),
            Map.entry("ae", "ae_feature"),
            Map.entry("acoustic_emission", "ae_feature"),
            Map.entry("leak", "ae_feature"),
            Map.entry("pressure", "pressure_feature"),
            Map.entry("differential_pressure", "pressure_feature"),
            Map.entry("temp", "temp_feature"),
            Map.entry("temperature", "temp_feature")
    );

    public static String daqTypeToField(String featureType) {
        if (featureType == null || featureType.isBlank()) {
            return "vib_feature";
        }
        return DAQ_TYPE_TO_FIELD.getOrDefault(featureType.toLowerCase(Locale.ROOT), "vib_feature");
    }

    public static String validateProducerCode(String producerCode) {
        if (producerCode == null || !producerCode.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("producerCode 格式不正确，须匹配 [A-Za-z_][A-Za-z0-9_]{0,63}");
        }
        if ("PLATFORM".equals(producerCode)) {
            throw new IllegalArgumentException("producerCode 不能为平台保留标识 PLATFORM");
        }
        return producerCode;
    }

    private static final List<String> DEFAULT_CONTROL_NAMES = List.of(
            "PLC_FTGT_AIR_FLOW_SET_1",
            "PLC_FTGT_SCR_SPD_SET_1",
            "PLC_FTGT_OPEN_PCT_1",
            "PLC_FTGT_OPEN_PCT_3"
    );
    private static final List<Double> DEFAULT_CONTROL_PRESENT = List.of(0.9, 0.9, 30.0, 30.0);
    private static final List<Double> DEFAULT_CONTROL_LOWER = List.of(0.81, 0.88, 29.0, 29.0);
    private static final List<Double> DEFAULT_CONTROL_UPPER = List.of(0.99, 0.92, 31.0, 31.0);

    private final PlatformManager platform;
    private final ObjectMapper mapper;
    private final Map<String, Catalog> catalogs = new LinkedHashMap<>();

    public AlgorithmManager(PlatformManager platform) {
        this(platform, new ObjectMapper());
    }

    public synchronized Catalog load(CatalogReq request) throws Exception {
        var p = request.platform();
        var mapping = p.mapping();
        var assets = platform.load(p);
        Map<String, Device> devices = new LinkedHashMap<>();
        for (JsonNode n : platform.readList(p, request.devicesPath(), mapping.getOrDefault("devicesRoot", "/data"))) {
            Device d = new Device(
                    field(n, mapping, "deviceId", "/id", true),
                    field(n, mapping, "deviceCode", "/code", true),
                    field(n, mapping, "deviceName", "/name", false)
            );
            if (devices.put(d.id(), d) != null) throw new IllegalArgumentException("Duplicate platform device ID");
        }
        Map<String, JsonNode> components = new HashMap<>();
        for (JsonNode n : platform.readList(p, request.componentsPath(), mapping.getOrDefault("componentsRoot", "/data"))) {
            components.put(field(n, mapping, "componentId", "/id", true), n);
        }
        Map<String, List<JsonNode>> groups = new LinkedHashMap<>();
        for (JsonNode n : platform.readList(p, request.featuresPath(), mapping.getOrDefault("featuresRoot", "/data"))) {
            String rawAlgo = field(n, mapping, "featureAlgorithm", "/algorithmCode", false);
            String rawSource = field(n, mapping, "featureSourceType", "/sourceType", false);
            String effectiveAlgo = !rawAlgo.isBlank()
                    ? rawAlgo
                    : ("plc".equalsIgnoreCase(rawSource) ? "PROCESS_ANALYSIS_V1" : "MECHANICAL_ANALYSIS_V1");
            String key = field(n, mapping, "featureDeviceId", "/deviceId", true) + "|" +
                    field(n, mapping, "featureComponentId", "/componentId", false) + "|" +
                    effectiveAlgo;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(n);
        }
        Map<String, Collector> collectorsById = new HashMap<>(assets.collectors().size() * 2);
        for (Collector c : assets.collectors()) {
            collectorsById.put(c.id(), c);
        }
        Map<String, Point> pointsById = new HashMap<>(assets.points().size() * 2);
        for (Point pt : assets.points()) {
            pointsById.put(pt.id(), pt);
        }
        Map<String, List<String>> subsystemPlcPoints = new LinkedHashMap<>();
        Map<String, String> compSubsystem = new HashMap<>();
        for (JsonNode compNode : components.values()) {
            String cid = field(compNode, mapping, "componentId", "/id", true);
            String sub = field(compNode, mapping, "componentSubsystemCode", "/subsystemCode", false);
            if (!cid.isBlank() && !sub.isBlank()) compSubsystem.put(cid, sub);
        }
        Map<String, Integer> baselineSeqs = baselineSeqByFeatureKey();

        List<Group> out = new ArrayList<>();
        Set<String> featureIds = new HashSet<>();
        for (var entry : groups.entrySet()) {
            JsonNode first = entry.getValue().getFirst();
            Device device = devices.get(field(first, mapping, "featureDeviceId", "/deviceId", true));
            if (device == null) throw new IllegalArgumentException("Feature references unknown platform device");
            String componentId = field(first, mapping, "featureComponentId", "/componentId", false);
            JsonNode component = components.get(componentId);
            if (!componentId.isBlank() && (component == null || !field(component, mapping, "componentDeviceId", "/deviceId", true).equals(device.id()))) {
                throw new IllegalArgumentException("Feature component ownership mismatch");
            }

            String rawAlgo = field(first, mapping, "featureAlgorithm", "/algorithmCode", false);
            String sourceType = field(first, mapping, "featureSourceType", "/sourceType", false);
            if (sourceType.isBlank()) {
                sourceType = rawAlgo.contains("PROCESS") ? "plc" : "daq";
            }
            boolean isPlcGroup = "plc".equalsIgnoreCase(sourceType) || rawAlgo.contains("PROCESS");
            String algoCode = !rawAlgo.isBlank() ? rawAlgo : (isPlcGroup ? "PROCESS_ANALYSIS_V1" : "MECHANICAL_ANALYSIS_V1");

            String compCode = component == null ? null : field(component, mapping, "componentCode", "/code", true);
            String compName = component == null ? null : field(component, mapping, "componentName", "/name", false);
            String subsystemCode = component == null ? "" : field(component, mapping, "componentSubsystemCode", "/subsystemCode", false);
            String subsystemName = component == null ? "" : field(component, mapping, "componentSubsystemName", "/subsystemName", false);
            if (subsystemCode.isBlank()) subsystemCode = device.code();
            if (subsystemName.isBlank()) subsystemName = device.name();

            List<Feature> features = new ArrayList<>();
            Map<String, Integer> fallbackSeqByBucket = new HashMap<>();
            for (JsonNode n : entry.getValue()) {
                String id = field(n, mapping, "featureId", "/id", true);
                if (!featureIds.add(id)) throw new IllegalArgumentException("Duplicate feature ID");
                JsonNode source = n.at(mapping.getOrDefault("featurePoints", "/points"));
                if (!source.isArray()) throw new IllegalArgumentException("Platform feature points must be an array");
                List<SourcePoint> points = new ArrayList<>();
                for (JsonNode point : source) {
                    String pid = field(point, mapping, "featurePointId", "/id", true);
                    Point asset = pointsById.get(pid);
                    if (asset == null) {
                        throw new IllegalArgumentException("Feature references an unknown point: " + pid);
                    }
                    Collector collector = collectorsById.get(asset.collectorId());
                    if (collector == null) {
                        throw new IllegalArgumentException("Point references an unknown collector: " + asset.collectorId());
                    }
                    points.add(new SourcePoint(pid, asset.code(), asset.name(), collector.code()));
                    if ("plc".equalsIgnoreCase(collector.type())) {
                        subsystemPlcPoints.computeIfAbsent(subsystemCode, k -> new ArrayList<>());
                        List<String> plcList = subsystemPlcPoints.get(subsystemCode);
                        if (!plcList.contains(asset.code())) plcList.add(asset.code());
                    }
                }
                String featureCode = field(n, mapping, "featureCode", "/code", true);
                String featureName = field(n, mapping, "featureName", "/name", false);
                String featureType = field(n, mapping, "featureType", "/type", false);
                if (featureType.isBlank()) {
                    featureType = inferFeatureType(featureCode, isPlcGroup);
                }
                String bucket = isPlcGroup ? "gy" : daqTypeToField(featureType);
                int bucketNext = fallbackSeqByBucket.getOrDefault(bucket, 0);
                JsonNode seqNode = n.at(mapping.getOrDefault("featureSeq", "/seq"));
                int seq;
                if (seqNode.isMissingNode() || seqNode.isNull()) {
                    String lookupKey = featureSeqKey(device.code(), compCode, isPlcGroup ? "plc" : "daq", featureCode);
                    Integer knownSeq = baselineSeqs.get(lookupKey);
                    if (knownSeq != null) {
                        seq = knownSeq;
                        fallbackSeqByBucket.put(bucket, Math.max(bucketNext, seq + 1));
                    } else {
                        seq = bucketNext;
                        fallbackSeqByBucket.put(bucket, bucketNext + 1);
                    }
                } else {
                    if (!seqNode.isIntegralNumber() || !seqNode.canConvertToInt() || seqNode.intValue() < 0) {
                        throw new IllegalArgumentException("Invalid platform feature seq");
                    }
                    seq = seqNode.intValue();
                    fallbackSeqByBucket.put(bucket, Math.max(bucketNext, seq + 1));
                }
                String featureUnit = field(n, mapping, "featureUnit", "/unit", false);
                features.add(new Feature(id, featureCode, featureName, seq, featureType, featureUnit, List.copyOf(points)));
            }
            features.sort(Comparator.comparing((Feature f) -> isPlcGroup ? "" : daqTypeToField(f.type()))
                    .thenComparingInt(Feature::seq)
                    .thenComparing(Feature::id));

            String effectiveComp = (compCode != null && !compCode.isBlank()) ? compCode : device.code();
            String scoreMetric = "CALCINER".equalsIgnoreCase(compCode)
                    ? null
                    : (device.code() + "_" + effectiveComp + "_" + (isPlcGroup ? "PROCESS" : "MECHANICAL"));
            out.add(new Group(entry.getKey(), device.code(), device.name(), subsystemCode, subsystemName,
                    compCode, compName, algoCode, sourceType, scoreMetric, List.copyOf(features)));
        }

        // Fallback: ensure subsystems without explicit feature bindings still have PLC candidate points from loaded assets
        if (p.pointsPath() != null && !p.pointsPath().contains("{collectorId}")) {
            for (JsonNode ptNode : platform.readList(p, p.pointsPath(), mapping.getOrDefault("pointsRoot", "/data"))) {
                String cid = field(ptNode, mapping, "pointCollectorId", "/collectorId", false);
                Collector col = collectorsById.get(cid);
                if (col == null || !"plc".equalsIgnoreCase(col.type())) continue;
                String compId = field(ptNode, mapping, "pointComponentId", "/componentId", false);
                String sub = compSubsystem.get(compId);
                String ptCode = field(ptNode, mapping, "pointCode", "/code", false);
                if (sub != null && !sub.isBlank() && !ptCode.isBlank()) {
                    List<String> plcList = subsystemPlcPoints.computeIfAbsent(sub, k -> new ArrayList<>());
                    if (!plcList.contains(ptCode)) plcList.add(ptCode);
                }
            }
        }

        Catalog catalog = new Catalog(UUID.randomUUID().toString(), p.baseUrl(),
                List.copyOf(devices.values()), List.copyOf(out), System.currentTimeMillis(),
                copyImmutableListMap(subsystemPlcPoints));
        catalogs.put(catalog.id(), catalog);
        while (catalogs.size() > 8) catalogs.remove(catalogs.keySet().iterator().next());
        return catalog;
    }

    public synchronized Catalog defaultCatalog() {
        Catalog c = catalogs.get("baseline-algorithms-v2");
        if (c != null) return c;
        try (InputStream in = getClass().getResourceAsStream("/static/baseline_algorithms.json")) {
            if (in != null) {
                JsonNode root = mapper.readTree(in);
                Map<String, Device> devices = new LinkedHashMap<>();
                List<Group> groups = new ArrayList<>();
                if (root.has("groups")) {
                    for (JsonNode g : root.get("groups")) {
                        String devCode = g.get("deviceCode").asText();
                        String devName = g.path("deviceName").asText(devCode);
                        devices.putIfAbsent(devCode, new Device(devCode, devCode, devName));
                        String key = g.get("key").asText();
                        String subsystemCode = g.path("subsystemCode").asText(devCode);
                        String subsystemName = g.path("subsystemName").asText(devName);
                        String compCode = g.path("componentCode").isNull() ? null : g.path("componentCode").asText(null);
                        String compName = g.path("componentName").isNull() ? null : g.path("componentName").asText(null);
                        String algoCode = g.get("algorithmCode").asText();
                        String sourceType = g.path("sourceType").asText("daq");
                        boolean isPlc = "plc".equalsIgnoreCase(sourceType) || algoCode.contains("PROCESS");
                        List<Feature> features = new ArrayList<>();
                        if (g.has("features")) {
                            for (JsonNode f : g.get("features")) {
                                String fCode = f.get("code").asText();
                                String fType = f.path("type").asText("");
                                if (fType.isBlank()) fType = inferFeatureType(fCode, isPlc);
                                features.add(new Feature(
                                        f.get("id").asText(),
                                        fCode,
                                        f.path("name").asText(""),
                                        f.get("seq").asInt(0),
                                        fType,
                                        f.path("unit").asText(""),
                                        List.of()
                                ));
                            }
                        }
                        String scoreMetric = g.path("scoreMetric").isNull() ? null : g.path("scoreMetric").asText(null);
                        groups.add(new Group(key, devCode, devName, subsystemCode, subsystemName,
                                compCode, compName, algoCode, sourceType, scoreMetric, List.copyOf(features)));
                    }
                }
                Map<String, List<String>> subsystemPlcPoints = loadBaselineSubsystemPlcPoints();
                c = new Catalog("baseline-algorithms-v2", "http://127.0.0.1:18880",
                        List.copyOf(devices.values()), List.copyOf(groups), System.currentTimeMillis(), subsystemPlcPoints);
                catalogs.put(c.id(), c);
                return c;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Map<String, List<String>> loadBaselineSubsystemPlcPoints() {
        Map<String, List<String>> bySub = new LinkedHashMap<>();
        try (InputStream assetsIn = getClass().getResourceAsStream("/static/baseline_assets.json")) {
            if (assetsIn == null) return Map.of();
            JsonNode root = mapper.readTree(assetsIn);
            Map<String, String> compSub = new HashMap<>();
            for (JsonNode comp : root.path("components")) {
                String code = comp.path("code").asText("");
                String sub = comp.path("subsystemCode").asText("");
                if (!code.isBlank() && !sub.isBlank()) compSub.put(code, sub);
            }
            for (JsonNode pt : root.path("points")) {
                String colCode = pt.path("collectorCode").asText("");
                if (!colCode.startsWith("PLC")) continue;
                String compCode = pt.path("componentCode").asText("");
                String sub = compSub.getOrDefault(compCode, pt.path("deviceCode").asText(""));
                String ptCode = pt.path("code").asText("");
                if (!sub.isBlank() && !ptCode.isBlank()) {
                    bySub.computeIfAbsent(sub, k -> new ArrayList<>()).add(ptCode);
                }
            }
        } catch (Exception ignored) {}
        return copyImmutableListMap(bySub);
    }

    public synchronized Catalog catalog(String catalogId) {
        if (catalogId != null && !catalogId.isBlank()) {
            Catalog c = catalogs.get(catalogId);
            if (c == null && "baseline-algorithms-v2".equals(catalogId)) {
                c = defaultCatalog();
            }
            if (c == null) {
                throw new IllegalArgumentException("未找到指定的算法配置字典 (" + catalogId + ")，服务可能已重启，请点击「载入 86 组基准」或「同步主系统字典」");
            }
            return c;
        }
        Catalog c = defaultCatalog();
        if (c == null && !catalogs.isEmpty()) c = catalogs.values().iterator().next();
        if (c == null) throw new IllegalArgumentException("未找到算法配置字典，请先同步平台或载入基线");
        return c;
    }

    public synchronized Group group(Plan plan) {
        Catalog catalog = catalog(plan.catalogId());
        return catalog.groups().stream().filter(g -> g.key().equals(plan.groupKey())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("算法组不在平台配置中"));
    }

    public void validate(Plan plan, String collector, Set<String> fields) {
        if (plan == null) return;
        if (!plan.sendFeature() && !plan.sendDiag()) throw new IllegalArgumentException("至少选择发送特征或诊断");
        validateProducerCode(plan.producerCode());
        if (plan.delayMs() < 0 || plan.delayMs() > 60000
                || plan.healthState() < 0 || plan.healthState() > 3
                || plan.faultAlarmFlag() < 0 || plan.faultAlarmFlag() > 1) {
            throw new IllegalArgumentException("算法发送参数无效");
        }
        Group group = group(plan);
        Set<String> inputs = new HashSet<>();
        for (Feature feature : group.features()) {
            for (SourcePoint source : feature.points()) {
                if (!source.collectorCode().equals(collector) || !fields.contains(source.code())) {
                    throw new IllegalArgumentException("来源原始包不包含平台关联测点: " + source.code() + "（当前支持单采集器完整来源包）");
                }
                inputs.add(source.id());
            }
        }
        if (inputs.isEmpty() && !featurePointsBound(group)) {
            throw new IllegalArgumentException("平台算法组未关联原始测点，无法验证来源");
        }
        if (plan.sendFeature()) {
            if (plan.rules() == null || plan.rules().size() != group.features().size()) {
                throw new IllegalArgumentException("必须为平台组内每个特征设置模拟规则");
            }
            Set<String> ids = new HashSet<>();
            for (Rule rule : plan.rules()) {
                Feature feature = group.features().stream().filter(f -> f.id().equals(rule.featureId())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("未知平台特征"));
                if (!ids.add(rule.featureId()) || rule.value() == null || !Double.isFinite(rule.value()) || rule.method() == null
                        || !List.of("manual", "rms", "peak").contains(rule.method())) {
                    throw new IllegalArgumentException("特征规则重复或参数无效");
                }
                if (!rule.method().equals("manual") && feature.points().stream().noneMatch(p -> p.id().equals(rule.pointId()))) {
                    throw new IllegalArgumentException("计算来源必须为该特征的平台关联测点");
                }
            }
        }
    }

    private boolean featurePointsBound(Group group) {
        for (Feature f : group.features()) {
            if (f.points() != null && !f.points().isEmpty()) return true;
        }
        return false;
    }

    public void validate(Plan plan, RunReq raw) {
        validate(plan, raw.code(), new HashSet<>(raw.signals().stream().map(s -> s.code()).toList()));
    }

    /**
     * Tab 1 原始报文联动算法编码：统一输出 1128 子系统对象格式。
     */
    public List<Packet> packets(Plan plan, String collector, JsonNode raw) {
        List<String> fields = new ArrayList<>();
        raw.get("fields").forEach(n -> fields.add(n.asText()));
        validate(plan, collector, new HashSet<>(fields));
        Catalog cat = catalog(plan.catalogId());
        Group group = group(plan);

        boolean isPlc = isPlcGroup(group);
        String route = isPlc ? "gy" : "jx";
        String topic = "process/v1/algorithm/" + plan.producerCode() + "/" + route + "/result/up";
        long tsUs = raw.get("ts").longValue();

        Map<Feature, Double> computed = new LinkedHashMap<>();
        if (plan.sendFeature()) {
            for (Feature f : group.features()) {
                Rule r = plan.rules().stream().filter(x -> x.featureId().equals(f.id())).findFirst().orElseThrow();
                double value = r.value();
                if (!r.method().equals("manual")) {
                    SourcePoint source = f.points().stream().filter(p -> p.id().equals(r.pointId())).findFirst().orElseThrow();
                    JsonNode row = raw.get("values").get(fields.indexOf(source.code()));
                    double accumulated = 0;
                    for (JsonNode n : row) {
                        accumulated = r.method().equals("rms")
                                ? accumulated + n.doubleValue() * n.doubleValue()
                                : Math.max(accumulated, Math.abs(n.doubleValue()));
                    }
                    value = r.method().equals("rms") ? Math.sqrt(accumulated / row.size()) : accumulated;
                }
                if (!Double.isFinite(value)) throw new IllegalArgumentException("计算产生非有限数值");
                computed.put(f, round4(value));
            }
        }

        String subsystem = group.effectiveSubsystemCode();
        String compKey = group.componentCode() != null && !group.componentCode().isBlank() ? group.componentCode() : group.deviceCode();
        Map<String, Object> subMap = new LinkedHashMap<>();

        if (!isPlc) {
            boolean includeCorr = plan.includeCorrelation() == null || plan.includeCorrelation();
            Double score = (plan.score() != null && Double.isFinite(plan.score()) && plan.score() >= 0 && plan.score() <= 100)
                    ? round2(plan.score()) : null;
            Double dqScore = (plan.dqScore() != null && Double.isFinite(plan.dqScore()) && plan.dqScore() >= 0 && plan.dqScore() <= 100)
                    ? round2(plan.dqScore()) : 0.0;
            Integer dataLen = plan.dataLen() != null && plan.dataLen() >= 0 ? plan.dataLen() : inferDataLen(group);
            Map<String, Object> comp = buildMechanicalComponent(
                    group, tsUs, computed, score, dqScore,
                    plan.sendDiag() ? plan.healthState() : 0,
                    plan.sendDiag() ? plan.faultAlarmFlag() : 0,
                    dataLen, includeCorr, false
            );
            subMap.put(compKey, comp);
        } else {
            Double score = (plan.score() != null && Double.isFinite(plan.score()) && plan.score() >= 0 && plan.score() <= 100)
                    ? round2(plan.score()) : null;
            Map<String, Object> comp = buildProcessComponent(group, tsUs, computed, score);
            subMap.put(compKey, comp);
            boolean includeImp = plan.includeImportance() != null && plan.includeImportance();
            subMap.put("feature_importance", buildFeatureImportance(cat, subsystem, List.of(group), tsUs, includeImp, false));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(subsystem, subMap);
        return List.of(new Packet(topic, payload));
    }

    public List<Packet> buildAllPackets(PushAllReq req, long tsUs) {
        return buildAllPackets(req, tsUs, 0L);
    }

    /**
     * Tab 2 / 全厂推送及持续循环：严格按 1128 报文结构生成 jx / gy / control 三类主题报文。
     */
    public List<Packet> buildAllPackets(PushAllReq req, long tsUs, long elapsedSeconds) {
        String producer = validateProducerCode((req.producerCode() != null && !req.producerCode().isBlank()) ? req.producerCode() : "ALG_SIM_01");
        String mode = (req.mode() != null && !req.mode().isBlank()) ? req.mode().trim().toLowerCase(Locale.ROOT) : "all";
        if (!ALLOWED_MODES.contains(mode)) {
            throw new IllegalArgumentException("不支持的推送模式: " + req.mode());
        }
        if ("device".equals(mode) && (req.deviceCode() == null || req.deviceCode().isBlank())) {
            throw new IllegalArgumentException("device 模式必须指定 deviceCode");
        }
        if ("subsystem".equals(mode) && (req.subsystemCode() == null || req.subsystemCode().isBlank())) {
            throw new IllegalArgumentException("subsystem 模式必须指定 subsystemCode");
        }
        if ("single".equals(mode) && (req.groupKey() == null || req.groupKey().isBlank())) {
            throw new IllegalArgumentException("single 模式必须指定 groupKey");
        }
        if ("selected".equals(mode) && (req.groupKeys() == null || req.groupKeys().isEmpty())) {
            throw new IllegalArgumentException("selected 模式必须指定至少一个 groupKey");
        }
        String scenario = req.scenario() != null ? req.scenario() : "normal";
        boolean addNoise = req.addNoise() == null || req.addNoise();
        boolean includeCorr = req.includeCorrelation() == null || req.includeCorrelation();
        boolean includeImp = req.includeImportance() == null || req.includeImportance();

        validatePushAllParameters(req);

        if ("control".equals(mode)) {
            return List.of(buildControlPacket(producer, req.control(), tsUs, addNoise));
        }

        Catalog cat = catalog(req.catalogId());

        List<Group> selected = new ArrayList<>();
        for (Group g : cat.groups()) {
            boolean isPlc = isPlcGroup(g);
            if ("jx".equals(mode) && isPlc) continue;
            if ("gy".equals(mode) && !isPlc) continue;
            if ("device".equals(mode) && !g.deviceCode().equalsIgnoreCase(req.deviceCode())) continue;
            if ("subsystem".equals(mode) && !g.effectiveSubsystemCode().equalsIgnoreCase(req.subsystemCode())) continue;
            if ("single".equals(mode) && !g.key().equalsIgnoreCase(req.groupKey())) continue;
            if ("selected".equals(mode) && !req.groupKeys().contains(g.key())) continue;
            selected.add(g);
        }
        if (selected.isEmpty()) throw new IllegalArgumentException("未匹配到待推送的算法组 (mode=" + mode + ")");

        List<Packet> packets = new ArrayList<>();

        // 1. 状态表征 / 机械算法 (jx) -> process/v1/algorithm/{producer}/jx/result/up
        List<Group> jxList = selected.stream().filter(g -> !isPlcGroup(g)).toList();
        if (!jxList.isEmpty()) {
            Map<String, Map<String, Object>> subsystemRoot = new LinkedHashMap<>();
            for (Group g : jxList) {
                int healthState = req.healthState() != null ? req.healthState() : 0;
                int faultFlag = req.faultAlarmFlag() != null ? req.faultAlarmFlag() : 0;
                double score = req.jxScore() != null ? req.jxScore() : 94.5;
                double dqScore = req.dqScore() != null ? req.dqScore() : 0.0;

                ComponentFaultConfig fc = findFaultConfig(req.faults(), g);
                if (fc != null) {
                    int delay = fc.delaySeconds() != null && fc.delaySeconds() > 0 ? fc.delaySeconds() : 0;
                    int duration = fc.durationSeconds() != null && fc.durationSeconds() > 0 ? fc.durationSeconds() : 0;
                    boolean active = (elapsedSeconds >= delay) && (duration == 0 || elapsedSeconds < (delay + duration));
                    if (active) {
                        healthState = fc.healthState() != null ? fc.healthState() : 3;
                        faultFlag = fc.faultAlarmFlag() != null ? fc.faultAlarmFlag() : 1;
                        score = fc.score() != null ? fc.score() : (healthState >= 3 ? 28.0 : (healthState == 2 ? 42.0 : 65.0));
                    } else {
                        healthState = 0;
                        faultFlag = 0;
                        score = req.jxScore() != null ? req.jxScore() : 94.5;
                    }
                } else {
                    if (("pump_cavitation".equalsIgnoreCase(scenario) || "bearing_warn".equalsIgnoreCase(scenario))
                            && (g.deviceCode().contains("FEED") || g.key().contains("P221") || g.key().contains("WHEEL") || g.key().contains("DRIVE"))) {
                        healthState = 2; faultFlag = 1; score = 42.0;
                    } else if (("exhaust_alarm".equalsIgnoreCase(scenario) || "cooler_alarm".equalsIgnoreCase(scenario))
                            && (g.deviceCode().contains("FTGT") || g.key().contains("W406") || g.deviceCode().contains("COOLER"))) {
                        healthState = 3; faultFlag = 1; score = 28.0;
                    }
                }

                if (addNoise) {
                    score += (ThreadLocalRandom.current().nextDouble() - 0.5) * 1.5;
                }
                score = clampScore(score);

                Map<Feature, Double> featValues = new LinkedHashMap<>();
                for (Feature f : g.features()) {
                    featValues.put(f, generateFeatureValue(f, healthState, addNoise));
                }
                Double jxScoreVal = (g.scoreMetric() != null && !g.scoreMetric().isBlank()) ? round2(score) : null;
                Double dqScoreVal = round2(clampScore(dqScore));

                String compKey = g.componentCode() != null && !g.componentCode().isBlank() ? g.componentCode() : g.deviceCode();
                Map<String, Object> comp = buildMechanicalComponent(
                        g, tsUs, featValues, jxScoreVal, dqScoreVal, healthState, faultFlag,
                        inferDataLen(g), includeCorr, addNoise
                );
                subsystemRoot.computeIfAbsent(g.effectiveSubsystemCode(), k -> new LinkedHashMap<>()).put(compKey, comp);
            }
            packets.add(new Packet("process/v1/algorithm/" + producer + "/jx/result/up", subsystemRoot));
        }

        // 2. 关键控制参数 / 工艺算法 (gy) -> process/v1/algorithm/{producer}/gy/result/up
        List<Group> gyList = selected.stream().filter(AlgorithmManager::isPlcGroup).toList();
        if (!gyList.isEmpty()) {
            Map<String, Map<String, Object>> subsystemRoot = new LinkedHashMap<>();
            Map<String, List<Group>> gyBySub = new LinkedHashMap<>();
            for (Group g : gyList) {
                double score = req.gyScore() != null ? req.gyScore() : 91.0;
                boolean isAnomaly = false;

                ComponentFaultConfig fc = findFaultConfig(req.faults(), g);
                if (fc != null) {
                    int delay = fc.delaySeconds() != null && fc.delaySeconds() > 0 ? fc.delaySeconds() : 0;
                    int duration = fc.durationSeconds() != null && fc.durationSeconds() > 0 ? fc.durationSeconds() : 0;
                    boolean active = (elapsedSeconds >= delay) && (duration == 0 || elapsedSeconds < (delay + duration));
                    if (active) {
                        score = fc.score() != null ? fc.score() : 52.0;
                        isAnomaly = true;
                    } else {
                        score = req.gyScore() != null ? req.gyScore() : 91.0;
                        isAnomaly = false;
                    }
                } else {
                    if (("vacuum_anomaly".equalsIgnoreCase(scenario) || "preheater_plug".equalsIgnoreCase(scenario))
                            && (g.deviceCode().contains("FILT") || g.key().contains("V116") || g.deviceCode().contains("PREHEATER") || g.key().contains("CALCINER"))) {
                        score = 52.0; isAnomaly = true;
                    }
                }

                if (addNoise) {
                    score += (ThreadLocalRandom.current().nextDouble() - 0.5) * 1.5;
                }
                score = clampScore(score);

                Map<Feature, Double> featValues = new LinkedHashMap<>();
                for (Feature f : g.features()) {
                    featValues.put(f, generateFeatureValue(f, isAnomaly ? 2 : 0, addNoise));
                }
                Double gyScoreVal = (g.scoreMetric() != null && !g.scoreMetric().isBlank()) ? round2(score) : null;
                String sub = g.effectiveSubsystemCode();
                String compKey = g.componentCode() != null && !g.componentCode().isBlank() ? g.componentCode() : g.deviceCode();
                subsystemRoot.computeIfAbsent(sub, k -> new LinkedHashMap<>())
                        .put(compKey, buildProcessComponent(g, tsUs, featValues, gyScoreVal));
                gyBySub.computeIfAbsent(sub, k -> new ArrayList<>()).add(g);
            }

            // 同级添加 feature_importance (各子系统一份)
            for (var entry : gyBySub.entrySet()) {
                subsystemRoot.get(entry.getKey()).put("feature_importance",
                        buildFeatureImportance(cat, entry.getKey(), entry.getValue(), tsUs, includeImp, addNoise));
            }

            packets.add(new Packet("process/v1/algorithm/" + producer + "/gy/result/up", subsystemRoot));
        }

        // 3. 智能调控 (control) -> 当全厂推送 (mode=all) 时同步包含
        if ("all".equalsIgnoreCase(mode)) {
            packets.add(buildControlPacket(producer, req.control(), tsUs, addNoise));
        }

        return packets;
    }

    public Packet buildControlPacket(String producerCode, ControlConfig cfg, long tsUs, boolean addNoise) {
        String producer = validateProducerCode((producerCode != null && !producerCode.isBlank()) ? producerCode : "ALG_SIM_01");
        List<String> names = (cfg != null && cfg.names() != null && !cfg.names().isEmpty())
                ? cfg.names() : DEFAULT_CONTROL_NAMES;
        int n = names.size();
        for (int i = 0; i < n; i++) {
            String name = names.get(i);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("智能调控参数名称不能为空 (index=" + i + ")");
            }
        }
        List<Double> basePresent = (cfg != null && cfg.present() != null)
                ? cfg.present() : DEFAULT_CONTROL_PRESENT.subList(0, Math.min(n, DEFAULT_CONTROL_PRESENT.size()));
        List<Double> baseLower = (cfg != null && cfg.lower() != null)
                ? cfg.lower() : DEFAULT_CONTROL_LOWER.subList(0, Math.min(n, DEFAULT_CONTROL_LOWER.size()));
        List<Double> baseUpper = (cfg != null && cfg.upper() != null)
                ? cfg.upper() : DEFAULT_CONTROL_UPPER.subList(0, Math.min(n, DEFAULT_CONTROL_UPPER.size()));

        if (basePresent.size() != n || baseLower.size() != n || baseUpper.size() != n) {
            throw new IllegalArgumentException("智能调控参数名称与数值/上下限数组长度必须一致");
        }

        List<Double> present = new ArrayList<>(n);
        List<Double> lower = new ArrayList<>(n);
        List<Double> upper = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Double loObj = baseLower.get(i);
            Double hiObj = baseUpper.get(i);
            Double valObj = basePresent.get(i);
            if (loObj == null || hiObj == null || valObj == null) {
                throw new IllegalArgumentException("智能调控参数数值与上下限不能包含 null (index=" + i + ")");
            }
            double lo = loObj;
            double hi = hiObj;
            if (!Double.isFinite(lo) || !Double.isFinite(hi) || lo > hi) {
                throw new IllegalArgumentException("智能调控建议范围无效: lower 必须 <= upper");
            }
            double val = valObj;
            if (!Double.isFinite(val)) throw new IllegalArgumentException("智能调控当前值无效");
            double loR = round4(lo);
            double hiR = round4(hi);
            if (addNoise) {
                double span = Math.max(0.01, (hi - lo) * 0.08);
                val += (ThreadLocalRandom.current().nextDouble() - 0.5) * span;
                val = Math.max(lo, Math.min(hi, val));
            }
            double valR = round4(val);
            if (addNoise) {
                valR = Math.max(loR, Math.min(hiR, valR));
            }
            present.add(valR);
            lower.add(loR);
            upper.add(hiR);
        }

        int weightSamples = (cfg != null && cfg.weightSamples() != null) ? cfg.weightSamples() : 64;
        if (weightSamples < 0 || weightSamples > 10000) {
            throw new IllegalArgumentException("收敛曲线样本点数必须为 0～10000");
        }
        List<Double> weights = new ArrayList<>(weightSamples);
        double phase = (tsUs % 10_000_000L) / 1_000_000.0;
        for (int i = 0; i < weightSamples; i++) {
            double decay = Math.exp(-3.0 * i / Math.max(weightSamples, 1));
            double val = (0.00045 * decay) * Math.sin(phase + i * 0.35);
            if (addNoise) {
                val += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.00004;
            }
            weights.add(Math.round(val * 1_000_000.0) / 1_000_000.0);
        }

        int state = (cfg != null && cfg.state() != null) ? cfg.state() : 0;

        Map<String, Object> ftgtProcess = new LinkedHashMap<>();
        ftgtProcess.put("timestamp", tsUs);
        ftgtProcess.put("ctrl_para_name", List.copyOf(names));
        ftgtProcess.put("ctrl_para_present", present);
        ftgtProcess.put("ctrl_para_state", state);
        ftgtProcess.put("ctrl_para_lower", lower);
        ftgtProcess.put("ctrl_para_upper", upper);
        ftgtProcess.put("ctrl_para_template_sample_weight", weights);

        Map<String, Object> processCtrl = new LinkedHashMap<>();
        processCtrl.put("FTGT_process", ftgtProcess);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("process_ctrl", processCtrl);

        return new Packet("process/v1/algorithm/" + producer + "/control/result/up", root);
    }

    private Map<String, Object> buildMechanicalComponent(
            Group g,
            long tsUs,
            Map<Feature, Double> featValues,
            Double jxScore,
            Double dqScore,
            int healthState,
            int faultFlag,
            int dataLen,
            boolean includeCorrelation,
            boolean addNoise
    ) {
        Map<String, Object> comp = new LinkedHashMap<>();
        comp.put("timestamp", tsUs);

        Map<String, List<Map.Entry<Feature, Double>>> groupedEntries = new LinkedHashMap<>();
        List<String> corrAxes = new ArrayList<>();

        for (var entry : featValues.entrySet()) {
            Feature f = entry.getKey();
            String fType = (f.type() != null && !f.type().isBlank()) ? f.type().toLowerCase(Locale.ROOT) : inferFeatureType(f.code(), false);
            String field = daqTypeToField(fType);
            groupedEntries.computeIfAbsent(field, k -> new ArrayList<>()).add(entry);
        }

        for (var entry : groupedEntries.entrySet()) {
            String field = entry.getKey();
            List<Map.Entry<Feature, Double>> list = entry.getValue();
            list.sort(Comparator.comparingInt(e -> e.getKey().seq()));
            List<Double> values = new ArrayList<>(list.size());
            for (var item : list) {
                values.add(item.getValue());
                if (corrAxes.size() < 64) {
                    corrAxes.add(item.getKey().code());
                }
            }
            comp.put(field, values);
        }

        if (jxScore != null) {
            comp.put("jx_score", jxScore);
        }
        if (dqScore != null) {
            comp.put("dq_score", dqScore);
        }
        comp.put("health_state", healthState);
        comp.put("data_len", dataLen);

        if (includeCorrelation && corrAxes.size() >= 2) {
            CorrelationResult corr = buildCorrelation(corrAxes, healthState, addNoise);
            comp.put("correlate_v2v", corr.matrix());
            comp.put("top10_v2v", corr.top10());
            comp.put("correlate_v2v_name_lst", corrAxes);
        } else {
            comp.put("correlate_v2v", List.of());
            comp.put("top10_v2v", List.of());
            comp.put("correlate_v2v_name_lst", corrAxes);
        }
        comp.put("fault_alarm_flag", faultFlag);
        return comp;
    }

    private Map<String, Object> buildProcessComponent(
            Group g,
            long tsUs,
            Map<Feature, Double> featValues,
            Double gyScore
    ) {
        Map<String, Object> comp = new LinkedHashMap<>();
        comp.put("timestamp", tsUs);
        List<Map.Entry<Feature, Double>> sorted = new ArrayList<>(featValues.entrySet());
        sorted.sort(Comparator.comparingInt(e -> e.getKey().seq()));
        List<Double> values = new ArrayList<>(sorted.size());
        for (var entry : sorted) {
            values.add(entry.getValue());
        }
        if (!values.isEmpty()) {
            comp.put("gy_feature", values);
        }
        if (gyScore != null) {
            comp.put("gy_score", gyScore);
        }
        // 工艺算法严禁携带 health_state 和 fault_alarm_flag
        return comp;
    }

    private Map<String, Object> buildFeatureImportance(
            Catalog cat,
            String subsystemCode,
            List<Group> subsystemGroups,
            long tsUs,
            boolean includeImportance,
            boolean addNoise
    ) {
        Map<String, Object> imp = new LinkedHashMap<>();
        imp.put("timestamp", tsUs);
        if (!includeImportance) {
            imp.put("feature_name_lst", List.of());
            imp.put("feature_importance_lst", List.of());
            return imp;
        }

        List<String> candidatePoints = new ArrayList<>();
        List<String> catalogPlc = cat.subsystemPlcPoints() != null ? cat.subsystemPlcPoints().get(subsystemCode) : null;
        if (catalogPlc != null && !catalogPlc.isEmpty()) {
            candidatePoints.addAll(catalogPlc);
        } else {
            Set<String> seen = new LinkedHashSet<>();
            for (Group g : subsystemGroups) {
                for (Feature f : g.features()) {
                    for (SourcePoint sp : f.points()) {
                        if (seen.add(sp.code())) candidatePoints.add(sp.code());
                    }
                }
            }
        }

        if (candidatePoints.isEmpty()) {
            imp.put("feature_name_lst", List.of());
            imp.put("feature_importance_lst", List.of());
            return imp;
        }

        int limit = Math.min(candidatePoints.size(), 16);
        List<String> names = List.copyOf(candidatePoints.subList(0, limit));
        List<Double> rawWeights = new ArrayList<>(limit);
        double sum = 0.0;
        for (int i = 0; i < limit; i++) {
            double w = Math.exp(-0.22 * i);
            if (addNoise) {
                w *= (0.9 + ThreadLocalRandom.current().nextDouble() * 0.2);
            }
            rawWeights.add(w);
            sum += w;
        }
        List<Double> weights = new ArrayList<>(limit);
        for (double w : rawWeights) {
            weights.add(round4(w / sum));
        }
        imp.put("feature_name_lst", names);
        imp.put("feature_importance_lst", weights);
        return imp;
    }

    private record CorrelationResult(List<List<Double>> matrix, List<List<Object>> top10) {}

    private CorrelationResult buildCorrelation(List<String> axes, int healthState, boolean addNoise) {
        int n = axes.size();
        double[][] m = new double[n][n];
        double boost = healthState >= 2 ? 0.18 : (healthState == 1 ? 0.08 : 0.0);

        record Pair(int i, int j, double r) {}
        List<Pair> pairs = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            m[i][i] = 1.0;
            for (int j = i + 1; j < n; j++) {
                double base = Math.cos((i + 1) * 0.73 - (j + 1) * 0.41) * 0.65;
                if (Math.abs(i - j) == 1) {
                    base = (i % 2 == 0 ? 0.84 : -0.78);
                }
                if (addNoise) {
                    base += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.08;
                }
                base = Math.max(-0.99, Math.min(0.99, base + Math.copySign(boost, base)));
                double r = round4(base);
                m[i][j] = r;
                m[j][i] = r;
                pairs.add(new Pair(i, j, r));
            }
        }

        pairs.sort((a, b) -> Double.compare(Math.abs(b.r()), Math.abs(a.r())));
        List<List<Object>> top10 = new ArrayList<>();
        for (int k = 0; k < Math.min(10, pairs.size()); k++) {
            Pair p = pairs.get(k);
            top10.add(List.of(p.i(), p.j(), p.r()));
        }

        List<List<Double>> matrix = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            List<Double> row = new ArrayList<>(n);
            for (int j = 0; j < n; j++) row.add(m[i][j]);
            matrix.add(row);
        }
        return new CorrelationResult(matrix, top10);
    }

    public static boolean isPlcGroup(Group g) {
        return "plc".equalsIgnoreCase(g.sourceType()) || g.algorithmCode().contains("PROCESS");
    }

    private static int inferDataLen(Group g) {
        for (Feature f : g.features()) {
            String t = f.type() != null ? f.type() : "";
            if ("ae".equalsIgnoreCase(t) || "acoustic_emission".equalsIgnoreCase(t)
                    || "noise".equalsIgnoreCase(t)
                    || "pressure".equalsIgnoreCase(t) || "differential_pressure".equalsIgnoreCase(t)) {
                return 200000;
            }
        }
        String comp = g.componentCode() != null ? g.componentCode() : "";
        if (comp.startsWith("P25") || comp.startsWith("V126") || comp.startsWith("V127") || comp.startsWith("V128")) {
            return 200000;
        }
        return 10000;
    }

    private static String inferFeatureType(String code, boolean isPlc) {
        if (isPlc) return "process";
        String upper = code == null ? "" : code.toUpperCase(Locale.ROOT);
        if (upper.contains("CUR")) return "current";
        if (upper.contains("VOL")) return "voltage";
        if (upper.contains("_AE_") || upper.contains("RING")) return "acoustic_emission";
        if (upper.contains("_NS_")) return "noise";
        if (upper.contains("_DP_")) return "differential_pressure";
        if (upper.contains("TEMP") || upper.contains("_TMP")) return "temperature";
        if (upper.contains("LEAK")) return "leak";
        return "vibration";
    }

    private ComponentFaultConfig findFaultConfig(Map<String, ComponentFaultConfig> faults, Group g) {
        if (faults == null || faults.isEmpty()) return null;
        if (faults.containsKey(g.key())) return faults.get(g.key());
        if (g.componentCode() != null && faults.containsKey(g.componentCode())) return faults.get(g.componentCode());
        for (var entry : faults.entrySet()) {
            String key = entry.getKey();
            if (key != null && !key.isBlank()) {
                if (g.key().equalsIgnoreCase(key) || (g.componentCode() != null && g.componentCode().equalsIgnoreCase(key))) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    public double generateFeatureValue(Feature f, int severity, boolean addNoise) {
        String name = (f.name() + " " + f.code() + " " + (f.unit() != null ? f.unit() : "")).toUpperCase(Locale.ROOT);
        double base = 25.0;
        if (name.contains("SEV") || name.contains("烈度")) {
            base = severity == 0 ? 1.2 : severity == 1 ? 2.8 : severity == 2 ? 5.6 : 11.4;
        } else if (name.contains("WVL_EN") || name.contains("小波")) {
            base = severity == 0 ? 0.018 : severity == 1 ? 0.045 : severity == 2 ? 0.12 : 0.35;
        } else if (name.contains("UNB") || name.contains("不平衡")) {
            base = severity == 0 ? 0.015 : severity == 1 ? 0.06 : severity == 2 ? 0.14 : 0.28;
        } else if (name.contains("VOL") || name.contains("电压")) {
            base = 375.0;
        } else if (name.contains("RMS") || name.contains("有效值")) {
            base = severity == 0 ? 1.8 : severity == 1 ? 3.5 : severity == 2 ? 7.2 : 14.8;
        } else if (name.contains("PEAK") || name.contains("峰值")) {
            base = severity == 0 ? 3.2 : severity == 1 ? 5.8 : severity == 2 ? 11.5 : 22.0;
        } else if (name.contains("TEMP") || name.contains("温度") || name.contains("℃") || name.contains("°C")) {
            base = severity == 0 ? 72.5 : severity == 1 ? 84.0 : severity == 2 ? 98.0 : 125.0;
        } else if (name.contains("PRESS") || name.contains("压力") || name.contains("MPA") || name.contains("KPA")) {
            base = severity == 0 ? 18.5 : 42.0;
        } else if (name.contains("PA") || name.contains("负压")) {
            base = severity == 0 ? -1200.0 : -3500.0;
        } else if (name.contains("CURRENT") || name.contains("CUR") || name.contains("电流") || name.contains(" A")) {
            base = severity == 0 ? 12.1 : 24.5;
        } else if (name.contains("DEV_RATE") || name.contains("偏差率")) {
            base = severity == 0 ? 0.85 : severity == 1 ? 2.4 : severity == 2 ? 5.2 : 11.5;
        } else if (name.contains("_DEV") || name.contains("偏差")) {
            base = severity == 0 ? 1.8 : severity == 1 ? 4.5 : severity == 2 ? 8.8 : 16.5;
        } else if (name.contains("SPEED") || name.contains("SPD") || name.contains("转速") || name.contains("RPM") || name.contains("R/MIN")) {
            base = 960.0;
        } else if (name.contains("FLOW") || name.contains("FLW") || name.contains("流量")) {
            base = 24.0;
        } else if (name.contains("LEVEL") || name.contains("LVL") || name.contains("料位") || name.contains("液位") || name.contains("%")) {
            base = 68.0;
        }

        if (addNoise) {
            double jitter = (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.04 * Math.abs(base);
            base += jitter;
        }
        return round4(base);
    }

    private static void validatePushAllParameters(PushAllReq req) {
        if (req.healthState() != null && (req.healthState() < 0 || req.healthState() > 3)) {
            throw new IllegalArgumentException("healthState 须在 0..3 之间");
        }
        if (req.faultAlarmFlag() != null && (req.faultAlarmFlag() < 0 || req.faultAlarmFlag() > 1)) {
            throw new IllegalArgumentException("faultAlarmFlag 须为 0 或 1");
        }
        validateOptionalScore(req.jxScore(), "jxScore");
        validateOptionalScore(req.dqScore(), "dqScore");
        validateOptionalScore(req.gyScore(), "gyScore");
        if (req.faults() != null) {
            for (var entry : req.faults().entrySet()) {
                ComponentFaultConfig fc = entry.getValue();
                if (fc == null) continue;
                String prefix = "faults[" + entry.getKey() + "]";
                if (fc.healthState() != null && (fc.healthState() < 0 || fc.healthState() > 3)) {
                    throw new IllegalArgumentException(prefix + ".healthState 须在 0..3 之间");
                }
                if (fc.faultAlarmFlag() != null && (fc.faultAlarmFlag() < 0 || fc.faultAlarmFlag() > 1)) {
                    throw new IllegalArgumentException(prefix + ".faultAlarmFlag 须为 0 或 1");
                }
                validateOptionalScore(fc.score(), prefix + ".score");
                if (fc.delaySeconds() != null && fc.delaySeconds() < 0) {
                    throw new IllegalArgumentException(prefix + ".delaySeconds 不能为负数");
                }
                if (fc.durationSeconds() != null && fc.durationSeconds() < 0) {
                    throw new IllegalArgumentException(prefix + ".durationSeconds 不能为负数");
                }
            }
        }
    }

    private static void validateOptionalScore(Double score, String name) {
        if (score != null && (!Double.isFinite(score) || score < 0.0 || score > 100.0)) {
            throw new IllegalArgumentException(name + " 须为 0..100 的有限数值");
        }
    }

    private static double clampScore(double s) {
        return Math.max(0.0, Math.min(100.0, s));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static Map<String, List<String>> copyImmutableListMap(Map<String, List<String>> src) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (var e : src.entrySet()) {
            out.put(e.getKey(), List.copyOf(e.getValue()));
        }
        return Map.copyOf(out);
    }

    private Map<String, Integer> baselineSeqByFeatureKey() {
        Catalog baseline = defaultCatalog();
        if (baseline == null || baseline.groups() == null) {
            return Map.of();
        }
        Map<String, Integer> seqMap = new HashMap<>();
        for (Group g : baseline.groups()) {
            String src = isPlcGroup(g) ? "plc" : "daq";
            for (Feature f : g.features()) {
                seqMap.put(featureSeqKey(g.deviceCode(), g.componentCode(), src, f.code()), f.seq());
            }
        }
        return seqMap;
    }

    private static String featureSeqKey(String deviceCode, String componentCode, String sourceType, String featureCode) {
        return (deviceCode == null ? "" : deviceCode)
                + "|" + (componentCode == null ? "" : componentCode)
                + "|" + (sourceType == null ? "" : sourceType)
                + "|" + (featureCode == null ? "" : featureCode);
    }

    private String field(JsonNode node, Map<String, String> mapping, String key, String fallback, boolean required) {
        JsonNode value = node.at(mapping.getOrDefault(key, fallback));
        if (value.isContainerNode()) throw new IllegalArgumentException("映射字段必须为标量: " + key);
        String result = value.isNull() || value.isMissingNode() ? "" : value.asText();
        if (required && result.isBlank()) throw new IllegalArgumentException("缺少平台字段: " + key);
        return result;
    }
}
