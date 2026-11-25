package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.ComponentFaultConfig;
import com.boomy.simulator.model.AlgorithmModels.Device;
import com.boomy.simulator.model.AlgorithmModels.Feature;
import com.boomy.simulator.model.AlgorithmModels.Group;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.AlgorithmModels.SourcePoint;
import com.boomy.simulator.model.Models.Packet;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class AlgorithmManager {
    private final PlatformManager platform;
    private final ObjectMapper mapper;
    private final Map<String, Catalog> catalogs = new LinkedHashMap<>();

    @Autowired
    public AlgorithmManager(PlatformManager platform, ObjectMapper mapper) {
        this.platform = platform;
        this.mapper = mapper;
    }

    public AlgorithmManager(PlatformManager platform) {
        this(platform, new ObjectMapper());
    }

    public synchronized Catalog load(CatalogReq request) throws Exception {
        var p = request.platform();
        var mapping = p.mapping();
        var assets = platform.load(p);
        Map<String, Device> devices = new LinkedHashMap<>();
        for (JsonNode n : platform.readList(p, request.devicesPath(), mapping.getOrDefault("devicesRoot", "/data"))) {
            Device d = new Device(field(n, mapping, "deviceId", "/id", true),
                    field(n, mapping, "deviceCode", "/code", true),
                    field(n, mapping, "deviceName", "/name", false));
            if (devices.put(d.id(), d) != null) throw new IllegalArgumentException("Duplicate platform device ID");
        }
        Map<String, JsonNode> components = new HashMap<>();
        for (JsonNode n : platform.readList(p, request.componentsPath(), mapping.getOrDefault("componentsRoot", "/data"))) {
            components.put(field(n, mapping, "componentId", "/id", true), n);
        }
        Map<String, List<JsonNode>> groups = new LinkedHashMap<>();
        for (JsonNode n : platform.readList(p, request.featuresPath(), mapping.getOrDefault("featuresRoot", "/data"))) {
            String key = field(n, mapping, "featureDeviceId", "/deviceId", true) + "|" +
                    field(n, mapping, "featureComponentId", "/componentId", false) + "|" +
                    field(n, mapping, "featureAlgorithm", "/algorithmCode", true);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(n);
        }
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
            List<Feature> features = new ArrayList<>();
            for (JsonNode n : entry.getValue()) {
                JsonNode seq = n.at(mapping.getOrDefault("featureSeq", "/seq"));
                if (!seq.isIntegralNumber() || !seq.canConvertToInt() || seq.intValue() < 0) {
                    throw new IllegalArgumentException("Invalid platform feature seq");
                }
                String id = field(n, mapping, "featureId", "/id", true);
                if (!featureIds.add(id)) throw new IllegalArgumentException("Duplicate feature ID");
                JsonNode source = n.at(mapping.getOrDefault("featurePoints", "/points"));
                if (!source.isArray()) throw new IllegalArgumentException("Platform feature points must be an array");
                List<SourcePoint> points = new ArrayList<>();
                for (JsonNode point : source) {
                    String pid = field(point, mapping, "featurePointId", "/id", true);
                    var asset = assets.points().stream().filter(a -> a.id().equals(pid)).findFirst().orElseThrow(() -> new IllegalArgumentException("Feature references an unknown point: " + pid));
                    var collector = assets.collectors().stream().filter(c -> c.id().equals(asset.collectorId())).findFirst().orElseThrow();
                    points.add(new SourcePoint(pid, asset.code(), asset.name(), collector.code()));
                }
                features.add(new Feature(id, field(n, mapping, "featureCode", "/code", true), field(n, mapping, "featureName", "/name", false), seq.intValue(), field(n, mapping, "featureUnit", "/unit", false), List.copyOf(points)));
            }
            features.sort(Comparator.comparingInt(Feature::seq));
            for (int i = 0; i < features.size(); i++) {
                if (features.get(i).seq() != i) throw new IllegalArgumentException("Platform feature seq must be contiguous from 0: " + entry.getKey());
            }
            String sourceType = field(first, mapping, "featureSourceType", "/sourceType", false);
            if (sourceType.isBlank()) {
                sourceType = field(first, mapping, "featureAlgorithm", "/algorithmCode", true).contains("PROCESS") ? "plc" : "daq";
            }
            String compCode = component == null ? null : field(component, mapping, "componentCode", "/code", true);
            String scoreMetric = "CALCINER".equalsIgnoreCase(compCode) ? null : (device.code() + "_" + compCode + "_" + ("plc".equalsIgnoreCase(sourceType) ? "PROCESS" : "MECHANICAL"));
            out.add(new Group(entry.getKey(), device.code(), device.name(), compCode, component == null ? null : field(component, mapping, "componentName", "/name", false), field(first, mapping, "featureAlgorithm", "/algorithmCode", true), sourceType, scoreMetric, List.copyOf(features)));
        }
        Catalog catalog = new Catalog(UUID.randomUUID().toString(), p.baseUrl(), List.copyOf(devices.values()), List.copyOf(out), System.currentTimeMillis());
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
                        String compCode = g.path("componentCode").isNull() ? null : g.path("componentCode").asText(null);
                        String compName = g.path("componentName").isNull() ? null : g.path("componentName").asText(null);
                        String algoCode = g.get("algorithmCode").asText();
                        String sourceType = g.path("sourceType").asText("daq");
                        List<Feature> features = new ArrayList<>();
                        if (g.has("features")) {
                            for (JsonNode f : g.get("features")) {
                                features.add(new Feature(
                                        f.get("id").asText(),
                                        f.get("code").asText(),
                                        f.path("name").asText(""),
                                        f.get("seq").asInt(),
                                        f.path("unit").asText(""),
                                        List.of()
                                ));
                            }
                        }
                        String scoreMetric = g.path("scoreMetric").isNull() ? null : g.path("scoreMetric").asText(null);
                        groups.add(new Group(key, devCode, devName, compCode, compName, algoCode, sourceType, scoreMetric, List.copyOf(features)));
                    }
                }
                c = new Catalog("baseline-algorithms-v2", "http://127.0.0.1:18880", List.copyOf(devices.values()), List.copyOf(groups), System.currentTimeMillis());
                catalogs.put(c.id(), c);
                return c;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public synchronized Catalog catalog(String catalogId) {
        Catalog c = catalogId != null && !catalogId.isBlank() ? catalogs.get(catalogId) : null;
        if (c == null) c = defaultCatalog();
        if (c == null && !catalogs.isEmpty()) c = catalogs.values().iterator().next();
        if (c == null) throw new IllegalArgumentException("未找到算法配置字典，请先同步平台或载入基线");
        return c;
    }

    public synchronized Group group(Plan plan) {
        Catalog catalog = catalog(plan.catalogId());
        return catalog.groups().stream().filter(g -> g.key().equals(plan.groupKey())).findFirst().orElseThrow(() -> new IllegalArgumentException("算法组不在平台配置中"));
    }

    public void validate(Plan plan, String collector, Set<String> fields) {
        if (plan == null) return;
        if (!plan.sendFeature() && !plan.sendDiag()) throw new IllegalArgumentException("至少选择发送特征或诊断");
        if (plan.producerCode() == null || !plan.producerCode().matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || plan.delayMs() < 0 || plan.delayMs() > 60000
                || plan.healthState() < 0 || plan.healthState() > 3 || plan.faultAlarmFlag() < 0) {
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
                Feature feature = group.features().stream().filter(f -> f.id().equals(rule.featureId())).findFirst().orElseThrow(() -> new IllegalArgumentException("未知平台特征"));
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

    public List<Packet> packets(Plan plan, String collector, JsonNode raw) {
        List<String> fields = new ArrayList<>();
        raw.get("fields").forEach(n -> fields.add(n.asText()));
        validate(plan, collector, new HashSet<>(fields));
        Group group = group(plan);

        boolean isPlc = "plc".equalsIgnoreCase(group.sourceType()) || group.algorithmCode().contains("PROCESS");
        String route = isPlc ? "gy" : "jx";
        String topic = "process/v1/algorithm/" + plan.producerCode() + "/" + route + "/result/up";

        Map<String, Object> component = new LinkedHashMap<>();
        if (group.componentCode() != null) component.put("componentCode", group.componentCode());
        component.put("algorithmCode", group.algorithmCode());
        component.put("ts", raw.get("ts").longValue());

        if (plan.score() != null && Double.isFinite(plan.score()) && plan.score() >= 0 && plan.score() <= 100) {
            component.put("score", plan.score());
        }

        if (!isPlc && plan.sendDiag()) {
            component.put("healthState", plan.healthState());
            component.put("faultAlarmFlag", plan.faultAlarmFlag());
        }

        List<Double> values = new ArrayList<>();
        for (Feature f : group.features()) {
            Rule r = plan.rules().stream().filter(x -> x.featureId().equals(f.id())).findFirst().orElseThrow();
            double value = r.value();
            if (!r.method().equals("manual")) {
                SourcePoint source = f.points().stream().filter(p -> p.id().equals(r.pointId())).findFirst().orElseThrow();
                JsonNode row = raw.get("values").get(fields.indexOf(source.code()));
                double accumulated = 0;
                for (JsonNode n : row) {
                    accumulated = r.method().equals("rms") ? accumulated + n.doubleValue() * n.doubleValue() : Math.max(accumulated, Math.abs(n.doubleValue()));
                }
                value = r.method().equals("rms") ? Math.sqrt(accumulated / row.size()) : accumulated;
            }
            if (!Double.isFinite(value)) throw new IllegalArgumentException("计算产生非有限数值");
            values.add(value);
        }
        component.put("features", values);

        Map<String, Object> system = new LinkedHashMap<>();
        system.put("deviceCode", group.deviceCode());
        system.put("components", List.of(component));

        return List.of(new Packet(topic, List.of(system)));
    }

    public List<Packet> buildAllPackets(PushAllReq req, long tsUs) {
        return buildAllPackets(req, tsUs, 0L);
    }

    public List<Packet> buildAllPackets(PushAllReq req, long tsUs, long elapsedSeconds) {
        Catalog cat = catalog(req.catalogId());
        String producer = (req.producerCode() != null && !req.producerCode().isBlank()) ? req.producerCode() : "ALG_SIM_01";
        String mode = req.mode() != null ? req.mode() : "all";
        String scenario = req.scenario() != null ? req.scenario() : "normal";
        boolean addNoise = req.addNoise() == null || req.addNoise();

        List<Group> selected = new ArrayList<>();
        for (Group g : cat.groups()) {
            boolean isPlc = "plc".equalsIgnoreCase(g.sourceType()) || g.algorithmCode().contains("PROCESS");
            if ("jx".equalsIgnoreCase(mode) && isPlc) continue;
            if ("gy".equalsIgnoreCase(mode) && !isPlc) continue;
            if ("device".equalsIgnoreCase(mode) && req.deviceCode() != null && !g.deviceCode().equalsIgnoreCase(req.deviceCode())) continue;
            if ("single".equalsIgnoreCase(mode) && req.groupKey() != null && !g.key().equalsIgnoreCase(req.groupKey())) continue;
            if ("selected".equalsIgnoreCase(mode) && req.groupKeys() != null && !req.groupKeys().isEmpty() && !req.groupKeys().contains(g.key())) continue;
            selected.add(g);
        }
        if (selected.isEmpty()) throw new IllegalArgumentException("未匹配到待推送的算法组 (mode=" + mode + ")");

        List<Packet> packets = new ArrayList<>();

        // 1. 机械算法 (jx) -> process/v1/algorithm/{producer}/jx/result/up
        List<Group> jxList = selected.stream().filter(g -> !"plc".equalsIgnoreCase(g.sourceType()) && !g.algorithmCode().contains("PROCESS")).toList();
        if (!jxList.isEmpty()) {
            Map<String, List<Map<String, Object>>> deviceSystems = new LinkedHashMap<>();
            for (Group g : jxList) {
                int healthState = req.healthState() != null ? req.healthState() : 0;
                int faultFlag = req.faultAlarmFlag() != null ? req.faultAlarmFlag() : 0;
                double score = req.jxScore() != null ? req.jxScore() : 94.5;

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
                    // 场景注入 (支持 wd-process 工艺系统工况演练及兼容旧场景)
                    if (("pump_cavitation".equalsIgnoreCase(scenario) || "bearing_warn".equalsIgnoreCase(scenario))
                            && (g.deviceCode().contains("FEED") || g.key().contains("P221") || g.key().contains("WHEEL") || g.key().contains("DRIVE"))) {
                        healthState = 2; faultFlag = 1; score = 42.0;
                    } else if (("exhaust_alarm".equalsIgnoreCase(scenario) || "cooler_alarm".equalsIgnoreCase(scenario))
                            && (g.deviceCode().contains("FTGT") || g.key().contains("W406") || g.deviceCode().contains("COOLER"))) {
                        healthState = 3; faultFlag = 1; score = 28.0;
                    }
                }

                if (addNoise) {
                    score = Math.max(0, Math.min(100, score + (ThreadLocalRandom.current().nextDouble() - 0.5) * 1.5));
                }

                Map<String, Object> comp = new LinkedHashMap<>();
                if (g.componentCode() != null) comp.put("componentCode", g.componentCode());
                comp.put("algorithmCode", g.algorithmCode());
                comp.put("ts", tsUs);
                if (g.scoreMetric() != null && !g.scoreMetric().isBlank()) {
                    comp.put("score", Math.round(score * 10.0) / 10.0);
                }
                comp.put("healthState", healthState);
                comp.put("faultAlarmFlag", faultFlag);

                List<Double> values = new ArrayList<>();
                for (Feature f : g.features()) {
                    values.add(generateFeatureValue(f, healthState, addNoise));
                }
                comp.put("features", values);

                deviceSystems.computeIfAbsent(g.deviceCode(), k -> new ArrayList<>()).add(comp);
            }

            List<Map<String, Object>> systemList = new ArrayList<>();
            for (var entry : deviceSystems.entrySet()) {
                Map<String, Object> sys = new LinkedHashMap<>();
                sys.put("deviceCode", entry.getKey());
                sys.put("components", entry.getValue());
                systemList.add(sys);
            }
            packets.add(new Packet("process/v1/algorithm/" + producer + "/jx/result/up", systemList));
        }

        // 2. 工艺算法 (gy) -> process/v1/algorithm/{producer}/gy/result/up
        List<Group> gyList = selected.stream().filter(g -> "plc".equalsIgnoreCase(g.sourceType()) || g.algorithmCode().contains("PROCESS")).toList();
        if (!gyList.isEmpty()) {
            Map<String, List<Map<String, Object>>> deviceSystems = new LinkedHashMap<>();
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
                    score = Math.max(0, Math.min(100, score + (ThreadLocalRandom.current().nextDouble() - 0.5) * 1.5));
                }

                Map<String, Object> comp = new LinkedHashMap<>();
                if (g.componentCode() != null) comp.put("componentCode", g.componentCode());
                comp.put("algorithmCode", g.algorithmCode());
                comp.put("ts", tsUs);
                if (g.scoreMetric() != null && !g.scoreMetric().isBlank()) {
                    comp.put("score", Math.round(score * 10.0) / 10.0);
                }
                // 工艺算法严禁包含 healthState 和 faultAlarmFlag

                List<Double> values = new ArrayList<>();
                for (Feature f : g.features()) {
                    values.add(generateFeatureValue(f, isAnomaly ? 2 : 0, addNoise));
                }
                comp.put("features", values);

                deviceSystems.computeIfAbsent(g.deviceCode(), k -> new ArrayList<>()).add(comp);
            }

            List<Map<String, Object>> systemList = new ArrayList<>();
            for (var entry : deviceSystems.entrySet()) {
                Map<String, Object> sys = new LinkedHashMap<>();
                sys.put("deviceCode", entry.getKey());
                sys.put("components", entry.getValue());
                systemList.add(sys);
            }
            packets.add(new Packet("process/v1/algorithm/" + producer + "/gy/result/up", systemList));
        }

        return packets;
    }

    private ComponentFaultConfig findFaultConfig(Map<String, ComponentFaultConfig> faults, Group g) {
        if (faults == null || faults.isEmpty()) return null;
        if (faults.containsKey(g.key())) return faults.get(g.key());
        if (g.componentCode() != null && faults.containsKey(g.componentCode())) return faults.get(g.componentCode());
        for (var entry : faults.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()) {
                if (g.key().contains(entry.getKey()) || (g.componentCode() != null && g.componentCode().equalsIgnoreCase(entry.getKey()))) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    public double generateFeatureValue(Feature f, int severity, boolean addNoise) {
        String name = (f.name() + " " + f.code() + " " + (f.unit() != null ? f.unit() : "")).toUpperCase(Locale.ROOT);
        double base = 25.0;
        if (name.contains("RMS") || name.contains("有效值")) {
            base = severity == 0 ? 1.8 : severity == 1 ? 3.5 : severity == 2 ? 7.2 : 14.8;
        } else if (name.contains("PEAK") || name.contains("峰值")) {
            base = severity == 0 ? 3.2 : severity == 1 ? 5.8 : severity == 2 ? 11.5 : 22.0;
        } else if (name.contains("TEMP") || name.contains("温度") || name.contains("℃") || name.contains("°C")) {
            base = severity == 0 ? 72.5 : severity == 1 ? 84.0 : severity == 2 ? 98.0 : 125.0;
        } else if (name.contains("PRESS") || name.contains("压力") || name.contains("MPA")) {
            base = severity == 0 ? 0.72 : 0.45;
        } else if (name.contains("PA") || name.contains("负压")) {
            base = severity == 0 ? -1200.0 : -3500.0;
        } else if (name.contains("CURRENT") || name.contains("电流") || name.contains(" A")) {
            base = severity == 0 ? 65.0 : 115.0;
        } else if (name.contains("SPEED") || name.contains("转速") || name.contains("RPM")) {
            base = 1450.0;
        } else if (name.contains("FLOW") || name.contains("流量")) {
            base = 240.0;
        } else if (name.contains("LEVEL") || name.contains("料位") || name.contains("%")) {
            base = 68.0;
        }

        if (addNoise) {
            double jitter = (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.04 * Math.abs(base);
            base += jitter;
        }
        return Math.round(base * 1000.0) / 1000.0;
    }

    private String field(JsonNode node, Map<String, String> mapping, String key, String fallback, boolean required) {
        JsonNode value = node.at(mapping.getOrDefault(key, fallback));
        if (value.isContainerNode()) throw new IllegalArgumentException("映射字段必须为标量: " + key);
        String result = value.isNull() || value.isMissingNode() ? "" : value.asText();
        if (required && result.isBlank()) throw new IllegalArgumentException("缺少平台字段: " + key);
        return result;
    }
}
