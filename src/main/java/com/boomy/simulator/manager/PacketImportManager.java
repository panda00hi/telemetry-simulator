package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketInspection;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopReq;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketLoopsStatus;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReceipt;
import com.boomy.simulator.model.AlgorithmModels.CustomPacketReq;
import com.boomy.simulator.model.AlgorithmModels.Feature;
import com.boomy.simulator.model.AlgorithmModels.Group;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Component
@RequiredArgsConstructor
public class PacketImportManager {
    private static final String DEFAULT_PRODUCER_CODE = "ALGO_SIM";
    private static final String DEFAULT_RAW_TOPIC_TEMPLATE = "process/v1/collector/{collectorCode}/telemetry/up";
    private static final Set<String> ALLOWED_KINDS = Set.of("auto", "jx", "gy", "control", "raw_daq", "raw_plc", "custom");
    private static final Set<String> JX_FEATURE_FIELDS = Set.of(
            "vib_feature", "current_feature", "voltage_feature", "noise_feature",
            "ae_feature", "pressure_feature", "temp_feature"
    );
    private static final Set<String> JX_INDICATOR_FIELDS = Set.of(
            "vib_feature", "current_feature", "voltage_feature", "noise_feature",
            "ae_feature", "pressure_feature", "temp_feature",
            "jx_score", "dq_score", "correlate_v2v", "correlate_v2v_name_lst",
            "top10_v2v", "health_state", "fault_alarm_flag", "data_len"
    );
    private static final Set<String> REQUIRED_CONTROL_NAMES = Set.of(
            "PLC_FTGT_AIR_FLOW_SET_1",
            "PLC_FTGT_SCR_SPD_SET_1",
            "PLC_FTGT_OPEN_PCT_1",
            "PLC_FTGT_OPEN_PCT_3"
    );
    private static final List<String> PERTURB_FEATURE_FIELDS = List.of(
            "vib_feature", "current_feature", "voltage_feature", "noise_feature",
            "ae_feature", "pressure_feature", "temp_feature", "gy_feature"
    );
    private static final List<String> PERTURB_SCORE_FIELDS = List.of(
            "jx_score", "dq_score", "gy_score"
    );
    private static final Set<String> CUSTOM_SKIP_KEYS = Set.of(
            "timestamp", "ts", "timestamps", "id", "state", "flag", "len", "mode", "interval", "seq"
    );

    private static final String DEFAULT_TASK_ID = "default";
    private static final int MAX_CONCURRENT_LOOPS = 16;
    private static final int MAX_TRACKED_LOOPS = 32;
    private static final int MAX_RETAINED_PAYLOAD_BYTES = 262_144;
    private static final double CORRELATION_TOLERANCE = 1e-4 + 1e-9;

    private final AlgorithmManager algorithms;
    private final SimulationManager simulation;
    private final ObjectMapper mapper;

    private final AtomicBoolean hooksRegistered = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, LoopSlot> loopSlots = new ConcurrentHashMap<>();
    private final AtomicLong slotSequence = new AtomicLong(0);
    private final Object loopLifecycleLock = new Object();

    @PostConstruct
    void initHooks() {
        ensureHooksRegistered();
    }

    private void ensureHooksRegistered() {
        if (hooksRegistered.compareAndSet(false, true)) {
            simulation.setPacketLoopRunningCountSupplier(this::runningLoopCount);
            simulation.addStopAllHook(this::stopAllLoops);
        }
    }

    public int runningLoopCount() {
        return (int) loopSlots.values().stream().filter(s -> s.running.get()).count();
    }

    public CustomPacketInspection inspect(CustomPacketReq req) throws Exception {
        if (req == null || req.payload() == null || req.payload().isNull()) {
            throw new IllegalArgumentException("报文 JSON 不能为空");
        }
        if (!req.payload().isObject() || req.payload().isEmpty()) {
            throw new IllegalArgumentException("报文根节点必须为非空 JSON 对象");
        }

        String requestedKind = req.kind() == null || req.kind().isBlank()
                ? "auto"
                : req.kind().trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_KINDS.contains(requestedKind)) {
            throw new IllegalArgumentException("不支持的报文类型: " + req.kind());
        }

        ObjectNode working = (ObjectNode) req.payload().deepCopy();
        String detectedKind = "auto".equals(requestedKind) ? detectKind(working, req) : requestedKind;
        String topic = resolveTopic(detectedKind, req);
        int maxBytes = isAlgorithmKind(detectedKind)
                ? SimulationManager.MAX_ALGORITHM_BYTES
                : SimulationManager.MAX_RAW_BYTES;

        byte[] initialEncoded = mapper.writeValueAsBytes(working);
        if (initialEncoded.length > maxBytes) {
            throw new IllegalArgumentException("报文超过大小限制 (" + initialEncoded.length + " / " + maxBytes + " bytes)");
        }

        List<String> subsystems = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        int[] counts = validateAndAnalyze(detectedKind, working, subsystems, warnings, req.catalogId());

        boolean rewrite = req.rewriteTimestamp() == null || req.rewriteTimestamp();
        long nowUs = SimulationManager.currentMicroseconds();
        boolean rewritten = rewrite && refreshTimestamps(detectedKind, working, nowUs);
        Long timestampUs = extractTimestamp(detectedKind, working);

        byte[] encoded = rewritten ? mapper.writeValueAsBytes(working) : initialEncoded;
        if (encoded.length > maxBytes) {
            throw new IllegalArgumentException("报文超过大小限制 (" + encoded.length + " / " + maxBytes + " bytes)");
        }

        return new CustomPacketInspection(
                detectedKind,
                topic,
                encoded.length,
                maxBytes,
                timestampUs,
                rewritten,
                List.copyOf(subsystems),
                counts[0],
                counts[1],
                List.copyOf(warnings),
                working
        );
    }

    public CustomPacketReceipt publish(CustomPacketReq req) throws Exception {
        CustomPacketInspection inspected = inspect(req);
        int bytes = simulation.publishRawJson(
                inspected.topic(),
                inspected.payload(),
                inspected.maxBytes(),
                inspected.detectedKind()
        );
        return new CustomPacketReceipt(
                inspected.detectedKind(),
                inspected.topic(),
                bytes,
                inspected.timestampUs(),
                inspected.rewrittenTimestamp(),
                inspected.subsystems(),
                inspected.componentCount(),
                inspected.featureGroupCount(),
                inspected.warnings(),
                inspected.payload(),
                "confirmed"
        );
    }

    public CustomPacketLoopStatus startLoop(CustomPacketLoopReq req) throws Exception {
        if (req == null) {
            throw new IllegalArgumentException("持续发送配置不能为空");
        }
        String taskId = normalizeTaskId(req.taskId());
        int intervalMs = req.intervalMs() != null ? req.intervalMs() : 1000;
        if (intervalMs < 50 || intervalMs > 60000) {
            throw new IllegalArgumentException("发送间隔 intervalMs 须在 50～60000 ms 之间");
        }
        double jitterPct = req.jitterPct() != null ? req.jitterPct() : 2.0;
        if (Double.isNaN(jitterPct) || Double.isInfinite(jitterPct) || jitterPct < 0.0 || jitterPct > 50.0) {
            throw new IllegalArgumentException("微调幅度 jitterPct 须在 0.0～50.0% 之间");
        }
        Integer maxCount = (req.maxCount() != null && req.maxCount() > 0) ? req.maxCount() : null;

        if (!simulation.isConnected()) {
            throw new IllegalArgumentException("请先连接 MQTT");
        }

        CustomPacketInspection inspected = inspect(new CustomPacketReq(
                req.kind(),
                req.topic(),
                req.producerCode(),
                req.collectorCode(),
                req.topicTemplate(),
                req.rewriteTimestamp(),
                req.fileName(),
                req.payload(),
                req.catalogId()
        ));

        ensureHooksRegistered();

        final ObjectNode baseline = (ObjectNode) req.payload().deepCopy();
        final String detectedKind = inspected.detectedKind();
        final String topic = inspected.topic();
        final int maxBytes = inspected.maxBytes();
        final boolean rewrite = req.rewriteTimestamp() == null || req.rewriteTimestamp();
        final String fileName = req.fileName() != null ? req.fileName() : "";

        LoopSlot slot;
        synchronized (loopLifecycleLock) {
            if (!simulation.isConnected()) {
                throw new IllegalArgumentException("请先连接 MQTT");
            }
            LoopSlot current = loopSlots.get(taskId);
            if (current != null) {
                stopSlot(current);
            }
            long otherRunning = loopSlots.values().stream()
                    .filter(s -> s != current && s.running.get())
                    .count();
            if (otherRunning >= MAX_CONCURRENT_LOOPS) {
                throw new IllegalArgumentException("最多同时运行 " + MAX_CONCURRENT_LOOPS + " 个持续发送任务");
            }
            slot = current != null ? current : loopSlots.computeIfAbsent(taskId, id -> new LoopSlot(id, slotSequence.incrementAndGet()));
            synchronized (slot) {
                slot.detectedKind = detectedKind;
                slot.topic = topic;
                slot.fileName = fileName;
                slot.intervalMs = intervalMs;
                slot.jitterPct = jitterPct;
                slot.maxCount = maxCount;
                slot.sentCount.set(0);
                slot.failedCount.set(0);
                slot.lastSentAt = null;
                slot.lastTimestampUs = null;
                slot.lastBytes = 0;
                slot.lastError = "";
                slot.lastPayload = null;
                slot.running.set(true);

                final LoopSlot activeSlot = slot;
                final Thread worker = Thread.ofVirtual().name("custom-packet-loop-" + taskId).unstarted(() -> {
                    long lastTs = 0L;
                    String lastLoggedError = "";
                    long intervalNs = intervalMs * 1_000_000L;
                    long deadline = System.nanoTime();
                    try {
                        while (activeSlot.running.get() && !Thread.currentThread().isInterrupted()) {
                            if (maxCount != null && activeSlot.sentCount.get() >= maxCount) {
                                break;
                            }
                            try {
                                if (!simulation.isConnected()) {
                                    activeSlot.lastError = "MQTT 已断开";
                                    if (!activeSlot.lastError.equals(lastLoggedError)) {
                                        simulation.logEvent(detectedKind, "warn", "JSON 持续回放 [" + taskId + "] 等待 MQTT 重连");
                                        lastLoggedError = activeSlot.lastError;
                                    }
                                    Thread.sleep(Math.min(intervalMs, 1000));
                                    deadline = System.nanoTime();
                                    continue;
                                }
                                ObjectNode tickPayload = baseline.deepCopy();
                                if (jitterPct > 0.0) {
                                    perturbPayload(detectedKind, tickPayload, jitterPct);
                                }
                                if (rewrite) {
                                    long nowUs = SimulationManager.currentMicroseconds();
                                    if (nowUs <= lastTs) {
                                        nowUs = lastTs + 1;
                                    }
                                    lastTs = nowUs;
                                    refreshTimestamps(detectedKind, tickPayload, nowUs);
                                }
                                Long tsUs = extractTimestamp(detectedKind, tickPayload);
                                int bytes = simulation.publishRawJson(topic, tickPayload, maxBytes, detectedKind, true);
                                long sent = activeSlot.sentCount.incrementAndGet();
                                activeSlot.lastSentAt = System.currentTimeMillis();
                                activeSlot.lastTimestampUs = tsUs;
                                activeSlot.lastBytes = bytes;
                                activeSlot.lastError = "";
                                lastLoggedError = "";
                                activeSlot.lastPayload = (activeSlot.running.get() && bytes <= MAX_RETAINED_PAYLOAD_BYTES) ? tickPayload : null;
                                if (maxCount != null && sent >= maxCount) {
                                    break;
                                }
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            } catch (Exception ex) {
                                if (!activeSlot.running.get() || Thread.currentThread().isInterrupted()) {
                                    break;
                                }
                                activeSlot.failedCount.incrementAndGet();
                                activeSlot.lastError = ex.getMessage() != null ? ex.getMessage() : "持续发送异常";
                                if (!activeSlot.lastError.equals(lastLoggedError)) {
                                    simulation.logEvent(detectedKind, "error", "JSON 持续回放 [" + taskId + "] 失败: " + activeSlot.lastError);
                                    lastLoggedError = activeSlot.lastError;
                                }
                            }
                            if (!activeSlot.running.get() || Thread.currentThread().isInterrupted()) {
                                break;
                            }
                            deadline += intervalNs;
                            long waitNs = deadline - System.nanoTime();
                            if (waitNs > 0) {
                                Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                            } else {
                                deadline = System.nanoTime();
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        synchronized (activeSlot) {
                            if (activeSlot.thread == Thread.currentThread()) {
                                activeSlot.running.set(false);
                                activeSlot.thread = null;
                                activeSlot.lastPayload = null;
                            }
                        }
                        simulation.logEvent(detectedKind, "info", "JSON 持续回放 [" + taskId + "] 已停止，累计发送 " + activeSlot.sentCount.get() + " 包");
                    }
                });
                slot.thread = worker;
                worker.start();
                simulation.logEvent(detectedKind, "info", "启动 JSON 持续回放 [" + taskId + "] -> " + topic + " (" + intervalMs + "ms)");
            }
            pruneStoppedSlots();
        }
        return slot.snapshot(true);
    }

    public CustomPacketLoopStatus stopLoop() {
        return stopLoop(null);
    }

    public CustomPacketLoopStatus stopLoop(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            stopAllLoops();
            return loopStatus();
        }
        String normalized = normalizeTaskId(taskId);
        LoopSlot slot = loopSlots.get(normalized);
        if (slot == null) {
            return emptyLoopStatus(normalized);
        }
        stopSlot(slot);
        return slot.snapshot();
    }

    @PreDestroy
    public CustomPacketLoopsStatus stopAllLoops() {
        List<Thread> toJoin = new ArrayList<>();
        synchronized (loopLifecycleLock) {
            for (LoopSlot slot : loopSlots.values()) {
                Thread t;
                synchronized (slot) {
                    slot.running.set(false);
                    slot.lastPayload = null;
                    t = slot.thread;
                    slot.thread = null;
                }
                if (t != null) {
                    t.interrupt();
                    toJoin.add(t);
                }
            }
            for (Thread t : toJoin) {
                if (t != Thread.currentThread()) {
                    try {
                        t.join(1500);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
            for (LoopSlot slot : loopSlots.values()) {
                slot.lastPayload = null;
            }
        }
        return loopsStatus();
    }

    public CustomPacketLoopStatus loopStatus() {
        LoopSlot defaultSlot = loopSlots.get(DEFAULT_TASK_ID);
        if (defaultSlot != null) {
            return defaultSlot.snapshot();
        }
        LoopSlot firstRunning = loopSlots.values().stream()
                .filter(s -> s.running.get())
                .min(Comparator.comparingLong(s -> s.order))
                .orElse(null);
        if (firstRunning != null) {
            return firstRunning.snapshot();
        }
        LoopSlot latest = loopSlots.values().stream()
                .max(Comparator.comparingLong(s -> s.order))
                .orElse(null);
        return latest != null ? latest.snapshot() : emptyLoopStatus(DEFAULT_TASK_ID);
    }

    public CustomPacketLoopStatus loopStatus(String taskId) {
        String normalized = normalizeTaskId(taskId);
        LoopSlot slot = loopSlots.get(normalized);
        return slot != null ? slot.snapshot() : emptyLoopStatus(normalized);
    }

    public CustomPacketLoopsStatus loopsStatus() {
        return loopsStatus(false);
    }

    public CustomPacketLoopsStatus loopsStatus(boolean includePayload) {
        List<CustomPacketLoopStatus> tasks = loopSlots.values().stream()
                .sorted(Comparator.comparingLong(s -> s.order))
                .limit(MAX_TRACKED_LOOPS)
                .map(s -> s.snapshot(includePayload))
                .toList();
        int runningCount = (int) tasks.stream().filter(CustomPacketLoopStatus::running).count();
        return new CustomPacketLoopsStatus(runningCount, tasks);
    }

    public CustomPacketLoopsStatus removeLoop(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return clearStoppedLoops();
        }
        String normalized = normalizeTaskId(taskId);
        synchronized (loopLifecycleLock) {
            LoopSlot slot = loopSlots.get(normalized);
            if (slot != null) {
                if (slot.running.get()) {
                    throw new IllegalArgumentException("任务仍在运行，请先停止后再移除: " + normalized);
                }
                loopSlots.remove(normalized, slot);
            }
        }
        return loopsStatus();
    }

    public CustomPacketLoopsStatus clearStoppedLoops() {
        synchronized (loopLifecycleLock) {
            loopSlots.entrySet().removeIf(entry -> !entry.getValue().running.get());
        }
        return loopsStatus();
    }

    private void stopSlot(LoopSlot slot) {
        Thread t;
        synchronized (slot) {
            slot.running.set(false);
            slot.lastPayload = null;
            t = slot.thread;
            slot.thread = null;
        }
        if (t != null) {
            t.interrupt();
            if (t != Thread.currentThread()) {
                try {
                    t.join(1500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void pruneStoppedSlots() {
        if (loopSlots.size() <= MAX_TRACKED_LOOPS) {
            return;
        }
        List<LoopSlot> stoppedOldestFirst = loopSlots.values().stream()
                .filter(s -> !s.running.get())
                .sorted(Comparator.comparingLong(s -> s.order))
                .toList();
        int excess = loopSlots.size() - MAX_TRACKED_LOOPS;
        for (int i = 0; i < stoppedOldestFirst.size() && excess > 0; i++) {
            LoopSlot candidate = stoppedOldestFirst.get(i);
            if (!candidate.running.get() && loopSlots.remove(candidate.taskId, candidate)) {
                excess--;
            }
        }
    }

    private static String normalizeTaskId(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TASK_ID;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 64 || trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("taskId 长度须在 1～64 个字符之间且不含非法字符");
        }
        return trimmed;
    }

    private static CustomPacketLoopStatus emptyLoopStatus(String taskId) {
        return new CustomPacketLoopStatus(
                taskId, false, "", "", "", 1000, 2.0, null, 0L, 0L, null, null, 0, "", null
        );
    }

    private static final class LoopSlot {
        final String taskId;
        final long order;
        final AtomicBoolean running = new AtomicBoolean(false);
        volatile Thread thread;
        volatile String detectedKind = "";
        volatile String topic = "";
        volatile String fileName = "";
        volatile int intervalMs = 1000;
        volatile double jitterPct = 2.0;
        volatile Integer maxCount = null;
        final AtomicLong sentCount = new AtomicLong(0);
        final AtomicLong failedCount = new AtomicLong(0);
        volatile Long lastSentAt = null;
        volatile Long lastTimestampUs = null;
        volatile int lastBytes = 0;
        volatile String lastError = "";
        volatile JsonNode lastPayload = null;

        LoopSlot(String taskId, long order) {
            this.taskId = taskId;
            this.order = order;
        }

        CustomPacketLoopStatus snapshot() {
            return snapshot(true);
        }

        CustomPacketLoopStatus snapshot(boolean includePayload) {
            return new CustomPacketLoopStatus(
                    taskId,
                    running.get(),
                    detectedKind,
                    topic,
                    fileName,
                    intervalMs,
                    jitterPct,
                    maxCount,
                    sentCount.get(),
                    failedCount.get(),
                    lastSentAt,
                    lastTimestampUs,
                    lastBytes,
                    lastError,
                    includePayload ? lastPayload : null
            );
        }
    }

    void perturbPayload(String kind, ObjectNode root, double jitterPct) {
        if (root == null || jitterPct <= 0.0) {
            return;
        }
        double p = jitterPct / 100.0;
        switch (kind) {
            case "jx", "gy" -> perturbAlgorithmTree(root, p);
            case "control" -> perturbControl(root, p);
            case "raw_daq", "raw_plc" -> perturbRawValues(root, p);
            default -> perturbCustomNode(root, p);
        }
    }

    private void perturbAlgorithmTree(ObjectNode root, double p) {
        Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
        while (subIt.hasNext()) {
            JsonNode subVal = subIt.next().getValue();
            if (!(subVal instanceof ObjectNode subObj)) continue;
            Iterator<Map.Entry<String, JsonNode>> compIt = subObj.fields();
            while (compIt.hasNext()) {
                Map.Entry<String, JsonNode> compEntry = compIt.next();
                if (!(compEntry.getValue() instanceof ObjectNode compObj)) continue;
                if ("feature_importance".equals(compEntry.getKey())) {
                    perturbFeatureImportance(compObj, p);
                    continue;
                }
                perturbAlgorithmComponent(compObj, p);
            }
        }
    }

    private void perturbAlgorithmComponent(ObjectNode compObj, double p) {
        for (String field : PERTURB_FEATURE_FIELDS) {
            JsonNode node = compObj.get(field);
            if (!(node instanceof ArrayNode arr)) continue;
            for (int i = 0; i < arr.size(); i++) {
                JsonNode el = arr.get(i);
                if (el != null && el.isNumber()) {
                    arr.set(i, perturbScalar4(el.asDouble(), p));
                }
            }
        }
        for (String scoreField : PERTURB_SCORE_FIELDS) {
            JsonNode sc = compObj.get(scoreField);
            if (sc != null && sc.isNumber()) {
                double base = sc.asDouble();
                if (Math.abs(base) > 1e-9) {
                    double next = clamp(base * (1.0 + uniform(p)), 0.0, 100.0);
                    compObj.put(scoreField, round4(next));
                }
            }
        }
        JsonNode corrNode = compObj.get("correlate_v2v");
        if (corrNode instanceof ArrayNode matrix && !matrix.isEmpty()) {
            int n = matrix.size();
            boolean validSquare = true;
            for (int i = 0; i < n; i++) {
                JsonNode row = matrix.get(i);
                if (!(row instanceof ArrayNode rowArr) || rowArr.size() != n) {
                    validSquare = false;
                    break;
                }
            }
            if (validSquare) {
                for (int i = 0; i < n; i++) {
                    ArrayNode rowI = (ArrayNode) matrix.get(i);
                    rowI.set(i, 1.0);
                    for (int j = i + 1; j < n; j++) {
                        ArrayNode rowJ = (ArrayNode) matrix.get(j);
                        JsonNode cell = rowI.get(j);
                        if (cell != null && cell.isNumber()) {
                            double next = round4(clamp(cell.asDouble() + uniform(p) * 0.5, -1.0, 1.0));
                            rowI.set(j, next);
                            rowJ.set(i, next);
                        }
                    }
                }
                JsonNode top10Node = compObj.get("top10_v2v");
                if (top10Node instanceof ArrayNode top10) {
                    List<JsonNode> updatedEntries = new ArrayList<>(top10.size());
                    for (int k = 0; k < top10.size(); k++) {
                        JsonNode item = top10.get(k);
                        if (item instanceof ArrayNode entry && entry.size() >= 3
                                && entry.get(0).isIntegralNumber() && entry.get(1).isIntegralNumber()) {
                            int r = entry.get(0).asInt();
                            int c = entry.get(1).asInt();
                            if (r >= 0 && r < n && c >= 0 && c < n) {
                                JsonNode mVal = matrix.get(r).get(c);
                                if (mVal != null && mVal.isNumber()) {
                                    entry.set(2, mVal.asDouble());
                                }
                            }
                        }
                        updatedEntries.add(item);
                    }
                    updatedEntries.sort((a, b) -> {
                        double va = (a instanceof ArrayNode ea && ea.size() >= 3 && ea.get(2).isNumber())
                                ? Math.abs(ea.get(2).asDouble()) : -1.0;
                        double vb = (b instanceof ArrayNode eb && eb.size() >= 3 && eb.get(2).isNumber())
                                ? Math.abs(eb.get(2).asDouble()) : -1.0;
                        return Double.compare(vb, va);
                    });
                    top10.removeAll();
                    for (JsonNode entry : updatedEntries) {
                        top10.add(entry);
                    }
                }
            }
        }
    }

    private void perturbFeatureImportance(ObjectNode fiObj, double p) {
        JsonNode weightsNode = fiObj.get("feature_importance_lst");
        if (!(weightsNode instanceof ArrayNode weights) || weights.isEmpty()) return;
        double baselineSum = 0.0;
        boolean allNonNegative = true;
        int numericCount = 0;
        for (int i = 0; i < weights.size(); i++) {
            JsonNode el = weights.get(i);
            if (el != null && el.isNumber()) {
                double v = el.asDouble();
                baselineSum += v;
                if (v < 0.0) allNonNegative = false;
                numericCount++;
            }
        }
        double[] perturbed = new double[weights.size()];
        boolean[] isNum = new boolean[weights.size()];
        double perturbedSum = 0.0;
        for (int i = 0; i < weights.size(); i++) {
            JsonNode el = weights.get(i);
            if (el != null && el.isNumber()) {
                double base = el.asDouble();
                double u = uniform(p);
                double next = Math.abs(base) < 1e-6 ? base + u * 0.01 : base * (1.0 + u);
                if (base >= 0.0) {
                    next = Math.max(0.0, next);
                }
                perturbed[i] = next;
                isNum[i] = true;
                perturbedSum += next;
            }
        }
        if (allNonNegative && numericCount > 0 && baselineSum >= 0.95 && baselineSum <= 1.05 && perturbedSum > 0.0) {
            double roundedSum = 0.0;
            int maxIdx = -1;
            double maxVal = -1.0;
            for (int i = 0; i < weights.size(); i++) {
                if (!isNum[i]) continue;
                double scaled = round6(perturbed[i] / perturbedSum);
                perturbed[i] = scaled;
                roundedSum += scaled;
                if (scaled > maxVal) {
                    maxVal = scaled;
                    maxIdx = i;
                }
            }
            if (maxIdx >= 0) {
                double adjusted = round6(perturbed[maxIdx] + (1.0 - roundedSum));
                if (adjusted >= 0.0) {
                    perturbed[maxIdx] = adjusted;
                }
            }
            for (int i = 0; i < weights.size(); i++) {
                if (isNum[i]) {
                    weights.set(i, perturbed[i]);
                }
            }
        } else {
            for (int i = 0; i < weights.size(); i++) {
                if (isNum[i]) {
                    weights.set(i, round6(perturbed[i]));
                }
            }
        }
    }

    private void perturbControl(ObjectNode root, double p) {
        JsonNode ftgtNode = root.path("process_ctrl").path("FTGT_process");
        if (!(ftgtNode instanceof ObjectNode ftgt)) return;
        if (ftgt.get("ctrl_para_present") instanceof ArrayNode present
                && ftgt.get("ctrl_para_lower") instanceof ArrayNode lower
                && ftgt.get("ctrl_para_upper") instanceof ArrayNode upper) {
            int len = Math.min(present.size(), Math.min(lower.size(), upper.size()));
            for (int i = 0; i < len; i++) {
                JsonNode pNode = present.get(i);
                JsonNode loNode = lower.get(i);
                JsonNode hiNode = upper.get(i);
                if (pNode != null && pNode.isNumber() && loNode != null && loNode.isNumber() && hiNode != null && hiNode.isNumber()) {
                    double base = pNode.asDouble();
                    double lo = loNode.asDouble();
                    double hi = hiNode.asDouble();
                    double u = uniform(p);
                    double raw = Math.abs(base) < 1e-6 ? base + u * 0.01 : base * (1.0 + u);
                    double clamped = clamp(round4(clamp(raw, lo, hi)), lo, hi);
                    present.set(i, clamped);
                }
            }
        }
        if (ftgt.get("ctrl_para_template_sample_weight") instanceof ArrayNode weights) {
            for (int i = 0; i < weights.size(); i++) {
                JsonNode w = weights.get(i);
                if (w != null && w.isNumber()) {
                    double base = w.asDouble();
                    double u = uniform(p);
                    double next = Math.abs(base) < 1e-6 ? base + u * 0.0001 : base * (1.0 + u);
                    weights.set(i, round6(next));
                }
            }
        }
    }

    private void perturbRawValues(ObjectNode root, double p) {
        JsonNode valuesNode = root.get("values");
        if (!(valuesNode instanceof ArrayNode values)) return;
        for (JsonNode rowNode : values) {
            if (!(rowNode instanceof ArrayNode row) || row.isEmpty()) continue;
            boolean allBinary = true;
            boolean allInteger = true;
            boolean hasBoolean = false;
            for (JsonNode el : row) {
                if (el != null && el.isBoolean()) {
                    hasBoolean = true;
                    continue;
                }
                if (el == null || !el.isNumber()) {
                    allBinary = false;
                    allInteger = false;
                    break;
                }
                double v = el.asDouble();
                if (!Double.isFinite(v)) {
                    allBinary = false;
                    allInteger = false;
                    break;
                }
                if (v != 0.0 && v != 1.0) {
                    allBinary = false;
                }
                if (!el.isIntegralNumber()) {
                    allInteger = false;
                }
            }
            if (allBinary || hasBoolean) continue;
            for (int i = 0; i < row.size(); i++) {
                JsonNode el = row.get(i);
                if (el != null && el.isNumber()) {
                    double next = perturbScalar4(el.asDouble(), p);
                    if (allInteger) {
                        long rounded = Math.round(next);
                        if (el.isIntegralNumber()) {
                            row.set(i, rounded);
                        } else {
                            row.set(i, (double) rounded);
                        }
                    } else {
                        row.set(i, next);
                    }
                }
            }
        }
    }

    private void perturbCustomNode(JsonNode node, double p) {
        if (node instanceof ObjectNode obj) {
            Iterator<Map.Entry<String, JsonNode>> it = obj.fields();
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
            while (it.hasNext()) {
                entries.add(it.next());
            }
            for (Map.Entry<String, JsonNode> entry : entries) {
                String key = entry.getKey();
                if (CUSTOM_SKIP_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                JsonNode val = entry.getValue();
                if (val != null && val.isNumber()) {
                    obj.put(key, perturbScalar4(val.asDouble(), p));
                } else if (val != null && (val.isObject() || val.isArray())) {
                    perturbCustomNode(val, p);
                }
            }
        } else if (node instanceof ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode el = arr.get(i);
                if (el != null && el.isNumber()) {
                    arr.set(i, perturbScalar4(el.asDouble(), p));
                } else if (el != null && (el.isObject() || el.isArray())) {
                    perturbCustomNode(el, p);
                }
            }
        }
    }

    private static double uniform(double p) {
        return ThreadLocalRandom.current().nextDouble(-p, p);
    }

    private static double perturbScalar4(double base, double p) {
        double u = uniform(p);
        double next = Math.abs(base) < 1e-6 ? base + u * 0.01 : base * (1.0 + u);
        return round4(next);
    }

    private static double round4(double x) {
        return Math.rint(x * 10000.0) / 10000.0;
    }

    private static double round6(double x) {
        return Math.rint(x * 1_000_000.0) / 1_000_000.0;
    }

    private static double clamp(double x, double min, double max) {
        return Math.max(min, Math.min(max, x));
    }

    private static boolean isAlgorithmKind(String kind) {
        return "jx".equals(kind) || "gy".equals(kind) || "control".equals(kind);
    }

    private static final int MAX_RAW_SAMPLES = 400_000;

    private String detectKind(ObjectNode root, CustomPacketReq req) {
        if (root.has("process_ctrl") && root.get("process_ctrl").isObject()
                && root.get("process_ctrl").has("FTGT_process")) {
            return "control";
        }
        if (root.has("fields") && root.get("fields").isArray()
                && root.has("values") && root.get("values").isArray()) {
            if (root.has("timestamps") && root.get("timestamps").isArray()) {
                return "raw_plc";
            }
            String collectorHint = req != null && req.collectorCode() != null ? req.collectorCode().trim() : "";
            String topicHint = req != null && req.topic() != null ? req.topic().trim() : "";
            if (collectorHint.toUpperCase(Locale.ROOT).startsWith("PLC_")
                    || topicHint.toUpperCase(Locale.ROOT).contains("/PLC_")) {
                return "raw_plc";
            }
            JsonNode fields = root.get("fields");
            if (fields.size() > 64) {
                return "raw_plc";
            }
            if (!root.has("interval") && !root.has("tsMode")) {
                for (JsonNode f : fields) {
                    if (f != null && f.isTextual() && f.asText().toUpperCase(Locale.ROOT).startsWith("PLC_")) {
                        return "raw_plc";
                    }
                }
            }
            return "raw_daq";
        }
        boolean looksGy = false;
        boolean looksJx = false;
        Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
        while (subIt.hasNext()) {
            JsonNode subVal = subIt.next().getValue();
            if (!subVal.isObject()) continue;
            Iterator<Map.Entry<String, JsonNode>> compIt = subVal.fields();
            while (compIt.hasNext()) {
                Map.Entry<String, JsonNode> compEntry = compIt.next();
                if ("feature_importance".equals(compEntry.getKey())) {
                    looksGy = true;
                    continue;
                }
                JsonNode compVal = compEntry.getValue();
                if (!compVal.isObject()) continue;
                if (compVal.has("gy_feature") || compVal.has("gy_score")) {
                    looksGy = true;
                }
                for (String key : JX_INDICATOR_FIELDS) {
                    if (compVal.has(key)) {
                        looksJx = true;
                        break;
                    }
                }
            }
        }
        if (looksGy) return "gy";
        if (looksJx) return "jx";
        throw new IllegalArgumentException("无法自动识别报文类型，请手动选择 kind (jx/gy/control/raw_daq/raw_plc/custom)");
    }

    private String resolveTopic(String kind, CustomPacketReq req) {
        if (req.topic() != null && !req.topic().isBlank()) {
            String explicit = req.topic().trim();
            if (explicit.contains("+") || explicit.contains("#") || explicit.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("自定义 Topic 不能包含通配符 (+/#) 或空字符");
            }
            return explicit;
        }
        if (isAlgorithmKind(kind)) {
            String producer = (req.producerCode() != null && !req.producerCode().isBlank())
                    ? req.producerCode().trim()
                    : DEFAULT_PRODUCER_CODE;
            AlgorithmManager.validateProducerCode(producer);
            return "process/v1/algorithm/" + producer + "/" + kind + "/result/up";
        }
        if ("raw_daq".equals(kind) || "raw_plc".equals(kind)) {
            String collector = req.collectorCode() == null ? "" : req.collectorCode().trim();
            if (!collector.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
                throw new IllegalArgumentException("原始报文须填写合法的 collectorCode（或显式指定 topic）");
            }
            String template = (req.topicTemplate() != null && !req.topicTemplate().isBlank())
                    ? req.topicTemplate().trim()
                    : DEFAULT_RAW_TOPIC_TEMPLATE;
            if (!template.contains("{collectorCode}") || template.contains("+") || template.contains("#")
                    || template.indexOf('\0') >= 0
                    || template.replace("{collectorCode}", "").contains("{")
                    || template.replace("{collectorCode}", "").contains("}")) {
                throw new IllegalArgumentException("Topic 模板必须包含 {collectorCode}，且不能含通配符或未知占位符");
            }
            return template.replace("{collectorCode}", collector);
        }
        throw new IllegalArgumentException("custom 模式必须显式指定 topic");
    }

    private boolean refreshTimestamps(String kind, ObjectNode root, long nowUs) {
        boolean changed = false;
        switch (kind) {
            case "jx", "gy" -> {
                Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
                while (subIt.hasNext()) {
                    JsonNode subNode = subIt.next().getValue();
                    if (!subNode.isObject()) continue;
                    Iterator<Map.Entry<String, JsonNode>> compIt = subNode.fields();
                    while (compIt.hasNext()) {
                        Map.Entry<String, JsonNode> entry = compIt.next();
                        if (!(entry.getValue() instanceof ObjectNode obj)) continue;
                        if (obj.has("timestamp")) {
                            obj.put("timestamp", nowUs);
                            changed = true;
                        }
                    }
                }
            }
            case "control" -> {
                JsonNode ftgt = root.path("process_ctrl").path("FTGT_process");
                if (ftgt instanceof ObjectNode obj && obj.has("timestamp")) {
                    obj.put("timestamp", nowUs);
                    changed = true;
                }
            }
            case "raw_daq" -> {
                if (root.has("ts") && !root.get("ts").isNull()) {
                    root.put("ts", nowUs);
                    changed = true;
                }
            }
            case "raw_plc" -> {
                JsonNode tsArrNode = root.get("timestamps");
                if (tsArrNode instanceof ArrayNode arr && !arr.isEmpty()) {
                    JsonNode lastNode = arr.get(arr.size() - 1);
                    if (lastNode.isIntegralNumber()) {
                        long delta = nowUs - lastNode.asLong();
                        for (int i = 0; i < arr.size(); i++) {
                            JsonNode item = arr.get(i);
                            if (item.isIntegralNumber()) {
                                arr.set(i, item.asLong() + delta);
                            }
                        }
                        changed = true;
                        if (root.has("ts") && root.get("ts").isIntegralNumber()) {
                            root.put("ts", root.get("ts").asLong() + delta);
                        }
                    }
                } else if (root.has("ts") && root.get("ts").isIntegralNumber()) {
                    root.put("ts", nowUs);
                    changed = true;
                }
            }
            default -> {
                // custom: do not mutate unknown structure
            }
        }
        return changed;
    }

    private Long extractTimestamp(String kind, ObjectNode root) {
        return switch (kind) {
            case "jx", "gy" -> {
                Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
                while (subIt.hasNext()) {
                    JsonNode subNode = subIt.next().getValue();
                    if (!subNode.isObject()) continue;
                    Iterator<Map.Entry<String, JsonNode>> compIt = subNode.fields();
                    while (compIt.hasNext()) {
                        Map.Entry<String, JsonNode> entry = compIt.next();
                        if ("feature_importance".equals(entry.getKey())) continue;
                        JsonNode ts = entry.getValue().path("timestamp");
                        if (ts.isIntegralNumber()) yield ts.asLong();
                    }
                }
                yield null;
            }
            case "control" -> {
                JsonNode ts = root.path("process_ctrl").path("FTGT_process").path("timestamp");
                yield ts.isIntegralNumber() ? ts.asLong() : null;
            }
            case "raw_daq" -> {
                JsonNode ts = root.path("ts");
                yield ts.isIntegralNumber() ? ts.asLong() : null;
            }
            case "raw_plc" -> {
                JsonNode arr = root.path("timestamps");
                if (arr.isArray() && !arr.isEmpty() && arr.get(arr.size() - 1).isIntegralNumber()) {
                    yield arr.get(arr.size() - 1).asLong();
                }
                JsonNode ts = root.path("ts");
                yield ts.isIntegralNumber() ? ts.asLong() : null;
            }
            default -> {
                JsonNode ts = root.path("timestamp");
                if (ts.isIntegralNumber()) yield ts.asLong();
                JsonNode rawTs = root.path("ts");
                yield rawTs.isIntegralNumber() ? rawTs.asLong() : null;
            }
        };
    }

    private int[] validateAndAnalyze(String kind, ObjectNode root, List<String> subsystemsOut, List<String> warningsOut, String catalogId) {
        return switch (kind) {
            case "jx" -> validateJx(root, subsystemsOut, warningsOut, catalogId);
            case "gy" -> validateGy(root, subsystemsOut, warningsOut, catalogId);
            case "control" -> validateControl(root, subsystemsOut);
            case "raw_daq" -> validateRawDaq(root);
            case "raw_plc" -> validateRawPlc(root);
            default -> new int[]{0, 0};
        };
    }

    private Catalog resolveCatalog(String catalogId) {
        if (catalogId != null && !catalogId.isBlank()) {
            try {
                return algorithms.catalog(catalogId);
            } catch (IllegalArgumentException ignored) {
                return algorithms.defaultCatalog();
            }
        }
        return algorithms.defaultCatalog();
    }

    private int[] validateJx(ObjectNode root, List<String> subsystemsOut, List<String> warningsOut, String catalogId) {
        int componentCount = 0;
        int featureGroupCount = 0;
        Set<String> presentSubsystems = new LinkedHashSet<>();
        Map<String, ObjectNode> presentComponents = new LinkedHashMap<>();

        Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
        while (subIt.hasNext()) {
            Map.Entry<String, JsonNode> subEntry = subIt.next();
            String subCode = subEntry.getKey();
            JsonNode subVal = subEntry.getValue();
            if (!subVal.isObject() || subVal.isEmpty()) {
                throw new IllegalArgumentException("jx 子系统节点必须为非空对象: " + subCode);
            }
            presentSubsystems.add(subCode);
            Iterator<Map.Entry<String, JsonNode>> compIt = subVal.fields();
            while (compIt.hasNext()) {
                Map.Entry<String, JsonNode> compEntry = compIt.next();
                String compCode = compEntry.getKey();
                JsonNode compVal = compEntry.getValue();
                if ("feature_importance".equals(compCode)) {
                    throw new IllegalArgumentException("jx 机械算法报文不能包含 feature_importance: " + subCode);
                }
                if (!compVal.isObject()) {
                    throw new IllegalArgumentException("jx 部件节点必须为对象: " + subCode + "." + compCode);
                }
                componentCount++;
                presentComponents.put(subCode + "/" + compCode, (ObjectNode) compVal);
                requireValidTimestamp(compVal, subCode + "." + compCode);

                boolean hasHealth = compVal.has("health_state");
                boolean hasFault = compVal.has("fault_alarm_flag");
                if (hasHealth != hasFault) {
                    throw new IllegalArgumentException("jx 报文 health_state 与 fault_alarm_flag 必须成对出现: " + compCode);
                }
                if (hasHealth) {
                    requireIntRange(compVal.get("health_state"), 0, 3, compCode + ".health_state");
                    requireIntRange(compVal.get("fault_alarm_flag"), 0, 1, compCode + ".fault_alarm_flag");
                }
                if (compVal.hasNonNull("jx_score")) {
                    requireRangeNumber(compVal.get("jx_score"), 0.0, 100.0, compCode + ".jx_score");
                }
                if (compVal.hasNonNull("dq_score")) {
                    requireRangeNumber(compVal.get("dq_score"), 0.0, 100.0, compCode + ".dq_score");
                }
                if (compVal.hasNonNull("data_len")) {
                    JsonNode dataLenNode = compVal.get("data_len");
                    if (!dataLenNode.isIntegralNumber() || dataLenNode.asLong() < 0) {
                        throw new IllegalArgumentException(compCode + ".data_len 必须为非负整数");
                    }
                }

                for (String field : JX_FEATURE_FIELDS) {
                    if (compVal.has(field)) {
                        JsonNode arr = compVal.get(field);
                        if (!arr.isArray()) {
                            throw new IllegalArgumentException(compCode + "." + field + " 必须为数组");
                        }
                        requireFiniteNumberArray(arr, compCode + "." + field, true);
                        featureGroupCount++;
                    }
                }

                if (compVal.has("correlate_v2v") || compVal.has("top10_v2v") || compVal.has("correlate_v2v_name_lst")) {
                    JsonNode names = compVal.get("correlate_v2v_name_lst");
                    JsonNode matrix = compVal.get("correlate_v2v");
                    JsonNode top10 = compVal.get("top10_v2v");
                    if (matrix != null && !matrix.isNull() && !matrix.isArray()) {
                        throw new IllegalArgumentException("correlate_v2v 必须为数组: " + compCode);
                    }
                    if (top10 != null && !top10.isNull() && !top10.isArray()) {
                        throw new IllegalArgumentException("top10_v2v 必须为数组: " + compCode);
                    }
                    if (names != null && !names.isNull()) {
                        if (!names.isArray()) {
                            throw new IllegalArgumentException("correlate_v2v_name_lst 必须为数组: " + compCode);
                        }
                        if (names.size() > 64) {
                            throw new IllegalArgumentException("correlate_v2v_name_lst 长度不能超过 64: " + compCode);
                        }
                    }
                    if (top10 != null && top10.isArray() && top10.size() > 10) {
                        throw new IllegalArgumentException("top10_v2v 长度不能超过 10: " + compCode);
                    }
                    boolean matrixEmpty = isAbsentOrEmptyArray(matrix);
                    boolean topEmpty = isAbsentOrEmptyArray(top10);
                    if (matrixEmpty && !topEmpty) {
                        throw new IllegalArgumentException("correlate_v2v 为空时 top10_v2v 也必须为空: " + compCode);
                    }
                    if (!matrixEmpty) {
                        if (names == null || !names.isArray() || names.isEmpty()) {
                            throw new IllegalArgumentException("correlate_v2v 非空时 correlate_v2v_name_lst 必须为非空数组: " + compCode);
                        }
                        int n = names.size();
                        for (int i = 0; i < n; i++) {
                            JsonNode axisNode = names.get(i);
                            if (axisNode == null || !axisNode.isTextual() || axisNode.asText().isBlank()) {
                                throw new IllegalArgumentException("correlate_v2v_name_lst[" + i + "] 必须为非空字符串: " + compCode);
                            }
                        }
                        if (matrix.size() != n) {
                            throw new IllegalArgumentException("correlate_v2v 矩阵行数与 correlate_v2v_name_lst 长度不一致: " + compCode);
                        }
                        double[][] rows = new double[n][n];
                        for (int r = 0; r < n; r++) {
                            JsonNode row = matrix.get(r);
                            if (!row.isArray() || row.size() != n) {
                                throw new IllegalArgumentException("correlate_v2v 必须为 N×N 方阵: " + compCode);
                            }
                            for (int c = 0; c < n; c++) {
                                rows[r][c] = requireRangeNumber(row.get(c), -1.0, 1.0, compCode + ".correlate_v2v[" + r + "][" + c + "]");
                            }
                        }
                        for (int i = 0; i < n; i++) {
                            if (Math.abs(rows[i][i] - 1.0) > CORRELATION_TOLERANCE) {
                                throw new IllegalArgumentException("correlate_v2v 对角线必须为 1: " + compCode);
                            }
                            for (int j = i + 1; j < n; j++) {
                                if (Math.abs(rows[i][j] - rows[j][i]) > CORRELATION_TOLERANCE) {
                                    throw new IllegalArgumentException("correlate_v2v 矩阵必须对称: " + compCode);
                                }
                            }
                        }
                        if (!topEmpty) {
                            for (int k = 0; k < top10.size(); k++) {
                                JsonNode pair = top10.get(k);
                                if (!pair.isArray() || pair.size() != 3) {
                                    throw new IllegalArgumentException("top10_v2v[" + k + "] 必须为 [i, j, r] 三元组: " + compCode);
                                }
                                JsonNode iNode = pair.get(0);
                                JsonNode jNode = pair.get(1);
                                if (iNode == null || !iNode.isIntegralNumber() || jNode == null || !jNode.isIntegralNumber()) {
                                    throw new IllegalArgumentException("top10_v2v[" + k + "] 下标必须为整数: " + compCode);
                                }
                                int iIdx = iNode.asInt();
                                int jIdx = jNode.asInt();
                                if (iIdx < 0 || iIdx >= n || jIdx < 0 || jIdx >= n) {
                                    throw new IllegalArgumentException("top10_v2v[" + k + "] 下标越界: " + compCode);
                                }
                                double coeff = requireRangeNumber(pair.get(2), -1.0, 1.0, compCode + ".top10_v2v[" + k + "][2]");
                                if (Math.abs(coeff - rows[iIdx][jIdx]) > CORRELATION_TOLERANCE) {
                                    throw new IllegalArgumentException("top10_v2v 相关系数与矩阵值不一致: " + compCode);
                                }
                            }
                        }
                    }
                }
            }
        }
        if (componentCount < 1 || componentCount > 100) {
            throw new IllegalArgumentException("jx 报文部件数量须在 1～100 之间，当前: " + componentCount);
        }
        subsystemsOut.addAll(presentSubsystems);

        // Non-blocking partial-packet comparison against catalog
        Catalog baseline = resolveCatalog(catalogId);
        if (baseline != null) {
            Set<String> baselineDaqSubs = new LinkedHashSet<>();
            Map<String, Map<String, Integer>> expectedFieldsByComp = new HashMap<>();
            int baselineDaqComps = 0;
            for (Group g : baseline.groups()) {
                if (AlgorithmManager.isPlcGroup(g)) continue;
                baselineDaqComps++;
                baselineDaqSubs.add(g.effectiveSubsystemCode());
                Map<String, Integer> fieldCounts = new LinkedHashMap<>();
                for (Feature f : g.features()) {
                    String field = AlgorithmManager.daqTypeToField(f.type());
                    fieldCounts.merge(field, 1, Integer::sum);
                }
                String expectedCompKey = (g.componentCode() != null && !g.componentCode().isBlank()) ? g.componentCode() : g.deviceCode();
                expectedFieldsByComp.put(g.effectiveSubsystemCode() + "/" + expectedCompKey, fieldCounts);
            }
            if (presentSubsystems.size() < baselineDaqSubs.size() || componentCount < baselineDaqComps) {
                warningsOut.add("局部板卡报文（按原包保留不补齐）：当前包含 " + presentSubsystems.size() + "/" + baselineDaqSubs.size()
                        + " 个子系统 (" + String.join(", ", presentSubsystems) + ")，" + componentCount + "/" + baselineDaqComps + " 个 DAQ 部件");
            }
            Map<String, List<String>> omittedFieldComps = new LinkedHashMap<>();
            for (var entry : presentComponents.entrySet()) {
                Map<String, Integer> expected = expectedFieldsByComp.get(entry.getKey());
                if (expected == null) continue;
                String compName = entry.getKey().substring(entry.getKey().indexOf('/') + 1);
                ObjectNode compObj = entry.getValue();
                for (var fe : expected.entrySet()) {
                    if (!compObj.has(fe.getKey())) {
                        omittedFieldComps.computeIfAbsent(fe.getKey(), k -> new ArrayList<>()).add(compName);
                    } else if (compObj.get(fe.getKey()).size() != fe.getValue()) {
                        warningsOut.add("部件 " + compName + " 的 " + fe.getKey() + " 长度为 "
                                + compObj.get(fe.getKey()).size() + "（基线配置为 " + fe.getValue() + "）");
                    }
                }
            }
            for (var entry : omittedFieldComps.entrySet()) {
                warningsOut.add("部分部件未包含 " + entry.getKey() + "（按原包保留）: " + String.join(", ", entry.getValue()));
            }
        }
        return new int[]{componentCount, featureGroupCount};
    }

    private int[] validateGy(ObjectNode root, List<String> subsystemsOut, List<String> warningsOut, String catalogId) {
        int componentCount = 0;
        int featureGroupCount = 0;
        Set<String> presentSubsystems = new LinkedHashSet<>();

        Catalog baseline = resolveCatalog(catalogId);
        Set<String> baselinePlcSubs = new LinkedHashSet<>();
        Map<String, Group> baselinePlcByComp = new LinkedHashMap<>();
        if (baseline != null) {
            for (Group g : baseline.groups()) {
                if (!AlgorithmManager.isPlcGroup(g)) continue;
                baselinePlcSubs.add(g.effectiveSubsystemCode());
                String expectedCompKey = (g.componentCode() != null && !g.componentCode().isBlank()) ? g.componentCode() : g.deviceCode();
                baselinePlcByComp.put(g.effectiveSubsystemCode() + "/" + expectedCompKey, g);
            }
        }

        Iterator<Map.Entry<String, JsonNode>> subIt = root.fields();
        while (subIt.hasNext()) {
            Map.Entry<String, JsonNode> subEntry = subIt.next();
            String subCode = subEntry.getKey();
            JsonNode subVal = subEntry.getValue();
            if (!subVal.isObject() || subVal.isEmpty()) {
                throw new IllegalArgumentException("gy 子系统节点必须为非空对象: " + subCode);
            }
            presentSubsystems.add(subCode);
            Set<Long> compTimestamps = new HashSet<>();
            JsonNode importanceNode = null;

            Iterator<Map.Entry<String, JsonNode>> compIt = subVal.fields();
            while (compIt.hasNext()) {
                Map.Entry<String, JsonNode> compEntry = compIt.next();
                String key = compEntry.getKey();
                JsonNode val = compEntry.getValue();
                if ("feature_importance".equals(key)) {
                    importanceNode = val;
                    continue;
                }
                if (!val.isObject()) {
                    throw new IllegalArgumentException("gy 部件节点必须为对象: " + subCode + "." + key);
                }
                componentCount++;
                compTimestamps.add(requireValidTimestamp(val, subCode + "." + key));
                if (val.has("health_state") || val.has("fault_alarm_flag")) {
                    throw new IllegalArgumentException("gy 工艺算法报文严禁包含 health_state 或 fault_alarm_flag: " + subCode + "." + key);
                }
                Group expectedGroup = baselinePlcByComp.get(subCode + "/" + key);
                if (val.hasNonNull("gy_score")) {
                    requireRangeNumber(val.get("gy_score"), 0.0, 100.0, subCode + "." + key + ".gy_score");
                    if (expectedGroup != null && (expectedGroup.scoreMetric() == null || expectedGroup.scoreMetric().isBlank())) {
                        throw new IllegalArgumentException("部件未配置工艺评分目标，不能发送非空 gy_score: " + subCode + "." + key);
                    }
                }
                if (val.has("gy_feature")) {
                    JsonNode gyFeat = val.get("gy_feature");
                    if (!gyFeat.isArray()) {
                        throw new IllegalArgumentException(key + ".gy_feature 必须为数组");
                    }
                    requireFiniteNumberArray(gyFeat, key + ".gy_feature", true);
                    if (expectedGroup != null && gyFeat.size() != expectedGroup.features().size()) {
                        warningsOut.add("部件 " + key + " 的 gy_feature 长度为 "
                                + gyFeat.size() + "（基线配置为 " + expectedGroup.features().size() + "）");
                    }
                    featureGroupCount++;
                }
            }

            if (importanceNode != null) {
                if (!importanceNode.isObject()) {
                    throw new IllegalArgumentException(subCode + ".feature_importance 必须为对象");
                }
                JsonNode names = importanceNode.get("feature_name_lst");
                JsonNode weights = importanceNode.get("feature_importance_lst");
                if (names == null || !names.isArray() || weights == null || !weights.isArray()) {
                    throw new IllegalArgumentException(subCode + ".feature_importance 必须包含 feature_name_lst 与 feature_importance_lst 数组");
                }
                if (names.size() != weights.size()) {
                    throw new IllegalArgumentException(subCode + ".feature_importance 名称数组与权重数组长度不一致 (" + names.size() + " vs " + weights.size() + ")");
                }
                if (names.size() > 512) {
                    throw new IllegalArgumentException(subCode + ".feature_importance 长度不能超过 512");
                }
                requireFiniteNumberArray(weights, subCode + ".feature_importance.feature_importance_lst", false);
                if (importanceNode.hasNonNull("timestamp")) {
                    requireValidTimestamp(importanceNode, subCode + ".feature_importance");
                } else if (!names.isEmpty() && compTimestamps.isEmpty()) {
                    throw new IllegalArgumentException(subCode + ".feature_importance 缺少 timestamp 且同子系统无部件时间戳");
                }
            }
        }
        if (componentCount < 1 || componentCount > 100) {
            throw new IllegalArgumentException("gy 报文部件数量须在 1～100 之间，当前: " + componentCount);
        }
        subsystemsOut.addAll(presentSubsystems);

        if (baseline != null) {
            int baselinePlcComps = baselinePlcByComp.size();
            if (presentSubsystems.size() < baselinePlcSubs.size() || componentCount < baselinePlcComps) {
                warningsOut.add("局部工艺报文（按原包保留不补齐）：当前包含 " + presentSubsystems.size() + "/" + baselinePlcSubs.size()
                        + " 个子系统 (" + String.join(", ", presentSubsystems) + ")，" + componentCount + "/" + baselinePlcComps + " 个 PLC 部件");
            }
        }
        return new int[]{componentCount, featureGroupCount};
    }

    private int[] validateControl(ObjectNode root, List<String> subsystemsOut) {
        JsonNode processCtrl = root.get("process_ctrl");
        if (processCtrl == null || !processCtrl.isObject()) {
            throw new IllegalArgumentException("control 报文缺少 process_ctrl 对象");
        }
        JsonNode ftgt = processCtrl.get("FTGT_process");
        if (ftgt == null || !ftgt.isObject()) {
            throw new IllegalArgumentException("control 报文缺少 process_ctrl.FTGT_process 对象");
        }
        requireValidTimestamp(ftgt, "process_ctrl.FTGT_process");
        if (!ftgt.has("ctrl_para_state") || !ftgt.get("ctrl_para_state").isIntegralNumber()) {
            throw new IllegalArgumentException("control 报文缺少整数 ctrl_para_state");
        }
        JsonNode names = ftgt.get("ctrl_para_name");
        JsonNode present = ftgt.get("ctrl_para_present");
        JsonNode lower = ftgt.get("ctrl_para_lower");
        JsonNode upper = ftgt.get("ctrl_para_upper");
        if (names == null || !names.isArray() || names.size() != 4
                || present == null || !present.isArray() || present.size() != 4
                || lower == null || !lower.isArray() || lower.size() != 4
                || upper == null || !upper.isArray() || upper.size() != 4) {
            throw new IllegalArgumentException("control 报文的 ctrl_para_name/present/lower/upper 必须均为长度为 4 的数组");
        }
        Set<String> nameSet = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            nameSet.add(names.get(i).asText(""));
            if (!present.get(i).isNumber() || !lower.get(i).isNumber() || !upper.get(i).isNumber()
                    || !Double.isFinite(present.get(i).asDouble())
                    || !Double.isFinite(lower.get(i).asDouble())
                    || !Double.isFinite(upper.get(i).asDouble())) {
                throw new IllegalArgumentException("control 参数数值必须为有限数字");
            }
            if (lower.get(i).asDouble() > upper.get(i).asDouble()) {
                throw new IllegalArgumentException("control 参数上下限无效: ctrl_para_lower[" + i + "] > ctrl_para_upper[" + i + "]");
            }
        }
        if (!nameSet.equals(REQUIRED_CONTROL_NAMES)) {
            throw new IllegalArgumentException("control 报文 ctrl_para_name 必须包含全部 4 个规定控制点");
        }
        if (ftgt.hasNonNull("ctrl_para_template_sample_weight")) {
            JsonNode weights = ftgt.get("ctrl_para_template_sample_weight");
            if (!weights.isArray() || weights.size() > 10000) {
                throw new IllegalArgumentException("ctrl_para_template_sample_weight 必须为长度 <= 10000 的数组");
            }
            requireFiniteNumberArray(weights, "process_ctrl.FTGT_process.ctrl_para_template_sample_weight", false);
        }
        subsystemsOut.add("FTGT");
        return new int[]{1, 1};
    }

    private int[] validateRawDaq(ObjectNode root) {
        if (root.has("timestamps")) {
            throw new IllegalArgumentException("DAQ 原始报文不能包含 timestamps 字段");
        }
        if (root.has("interval")) {
            JsonNode interval = root.get("interval");
            if (interval == null || !interval.isIntegralNumber()
                    || interval.asLong() <= 0 || interval.asLong() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("DAQ 原始报文 interval 必须为正整数");
            }
        }
        if (root.has("tsMode")) {
            JsonNode tsMode = root.get("tsMode");
            if (tsMode == null || !tsMode.isIntegralNumber()
                    || (tsMode.asInt() != -1 && tsMode.asInt() != 0)) {
                throw new IllegalArgumentException("DAQ 原始报文 tsMode 必须为 0 或 -1");
            }
        }
        if (root.has("ts") && (!root.get("ts").isIntegralNumber() || root.get("ts").asLong() < 0)) {
            throw new IllegalArgumentException("DAQ 原始报文 ts 必须为非负整数微秒时间戳");
        }
        JsonNode fields = root.get("fields");
        JsonNode values = root.get("values");
        if (fields == null || !fields.isArray() || fields.isEmpty() || fields.size() > 64) {
            throw new IllegalArgumentException("DAQ 原始报文 fields 必须为 1～64 个测点的数组");
        }
        validateUniqueFieldNames(fields, "DAQ");
        if (values == null || !values.isArray() || values.size() != fields.size()) {
            throw new IllegalArgumentException("DAQ 原始报文 values 行数必须与 fields 数量一致");
        }
        int expectedLen = -1;
        for (int r = 0; r < values.size(); r++) {
            JsonNode row = values.get(r);
            if (!row.isArray() || row.isEmpty()) {
                throw new IllegalArgumentException("DAQ 原始报文 values 每行必须为非空数组");
            }
            if (row.size() > MAX_RAW_SAMPLES) {
                throw new IllegalArgumentException("DAQ 原始报文单通道采样点数超过上限 (" + MAX_RAW_SAMPLES + ")");
            }
            if (expectedLen < 0) expectedLen = row.size();
            else if (row.size() != expectedLen) {
                throw new IllegalArgumentException("DAQ 原始报文 values 各通道采样长度必须一致");
            }
            requireFiniteNumberOrBooleanArray(row, "DAQ.values[" + r + "]");
        }
        return new int[]{1, fields.size()};
    }

    private int[] validateRawPlc(ObjectNode root) {
        JsonNode fields = root.get("fields");
        JsonNode values = root.get("values");
        if (fields == null || !fields.isArray() || fields.isEmpty()) {
            throw new IllegalArgumentException("PLC 原始报文 fields 必须为非空数组");
        }
        validateUniqueFieldNames(fields, "PLC");
        if (values == null || !values.isArray() || values.size() != fields.size()) {
            throw new IllegalArgumentException("PLC 原始报文 values 行数必须与 fields 数量一致");
        }
        int sampleCount = -1;
        for (int r = 0; r < values.size(); r++) {
            JsonNode row = values.get(r);
            if (!row.isArray() || row.isEmpty()) {
                throw new IllegalArgumentException("PLC 原始报文 values 每行必须为非空数组");
            }
            if (row.size() > MAX_RAW_SAMPLES) {
                throw new IllegalArgumentException("PLC 原始报文单通道采样点数超过上限 (" + MAX_RAW_SAMPLES + ")");
            }
            if (sampleCount < 0) sampleCount = row.size();
            else if (row.size() != sampleCount) {
                throw new IllegalArgumentException("PLC 原始报文 values 各通道采样长度必须一致");
            }
            requireFiniteNumberOrBooleanArray(row, "PLC.values[" + r + "]");
        }

        if (root.has("timestamps")) {
            if (root.has("interval") || root.has("tsMode")) {
                throw new IllegalArgumentException("PLC 原始报文使用 timestamps 时不能同时包含 interval 或 tsMode 字段");
            }
            JsonNode timestamps = root.get("timestamps");
            if (timestamps == null || !timestamps.isArray() || timestamps.isEmpty()) {
                throw new IllegalArgumentException("PLC 原始报文 timestamps 必须为非空数组");
            }
            if (timestamps.size() != sampleCount) {
                throw new IllegalArgumentException("PLC 原始报文 values 每行长度必须与 timestamps 一致");
            }
            long prev = -1;
            for (JsonNode ts : timestamps) {
                if (!ts.isIntegralNumber() || ts.asLong() < 0) {
                    throw new IllegalArgumentException("PLC timestamps 必须为非负整数微秒时间戳");
                }
                long cur = ts.asLong();
                if (prev >= 0 && cur <= prev) {
                    throw new IllegalArgumentException("PLC timestamps 必须严格递增");
                }
                prev = cur;
            }
            if (root.has("ts")) {
                JsonNode ts = root.get("ts");
                if (!ts.isIntegralNumber() || ts.asLong() < 0) {
                    throw new IllegalArgumentException("PLC 原始报文 ts 必须为非负整数微秒时间戳");
                }
                if (ts.asLong() != timestamps.get(0).asLong()) {
                    throw new IllegalArgumentException("PLC 原始报文 ts 必须与 timestamps[0] 一致");
                }
            }
        } else {
            JsonNode ts = root.get("ts");
            if (ts == null || !ts.isIntegralNumber() || ts.asLong() < 0) {
                throw new IllegalArgumentException("PLC 原始报文省略 timestamps 时必须提供非负整数微秒 ts");
            }
            if (root.has("tsMode")) {
                JsonNode tsMode = root.get("tsMode");
                if (tsMode == null || !tsMode.isIntegralNumber()
                        || (tsMode.asInt() != -1 && tsMode.asInt() != 0)) {
                    throw new IllegalArgumentException("PLC 原始报文 tsMode 必须为 0 或 -1");
                }
            }
            if (root.has("interval")) {
                JsonNode interval = root.get("interval");
                if (interval == null || !interval.isIntegralNumber()
                        || interval.asLong() <= 0 || interval.asLong() > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("PLC 原始报文 interval 必须为正整数");
                }
            } else if (sampleCount > 1) {
                throw new IllegalArgumentException("PLC 多样本报文必须提供 timestamps 或明确 interval");
            }
        }
        return new int[]{1, fields.size()};
    }

    private static void requireFiniteNumberOrBooleanArray(JsonNode arr, String path) {
        for (int i = 0; i < arr.size(); i++) {
            JsonNode el = arr.get(i);
            if (el == null || el.isNull()) {
                throw new IllegalArgumentException(path + "[" + i + "] 不能为 null");
            }
            if (el.isBoolean()) {
                continue;
            }
            if (!el.isNumber() || !Double.isFinite(el.asDouble())) {
                throw new IllegalArgumentException(path + "[" + i + "] 必须为有限数字或布尔值");
            }
        }
    }

    private static void requireFiniteNumberArray(JsonNode arr, String path, boolean allowNull) {
        for (int i = 0; i < arr.size(); i++) {
            JsonNode el = arr.get(i);
            if (el == null || el.isNull()) {
                if (allowNull) continue;
                throw new IllegalArgumentException(path + "[" + i + "] 不能为 null");
            }
            if (!el.isNumber() || !Double.isFinite(el.asDouble())) {
                throw new IllegalArgumentException(path + "[" + i + "] 必须为有限数字");
            }
        }
    }

    private static void validateUniqueFieldNames(JsonNode fields, String label) {
        Set<String> seen = new HashSet<>();
        for (JsonNode f : fields) {
            if (f == null || !f.isTextual() || f.asText().isBlank()) {
                throw new IllegalArgumentException(label + " 原始报文 fields 不能包含空测点名");
            }
            String name = f.asText();
            if (!seen.add(name)) {
                throw new IllegalArgumentException(label + " 原始报文 fields 存在重复测点: " + name);
            }
        }
    }

    private static long requireValidTimestamp(JsonNode node, String path) {
        JsonNode ts = node.get("timestamp");
        if (ts == null || !ts.isIntegralNumber() || ts.asLong() < 0) {
            throw new IllegalArgumentException("缺少有效的非负微秒 timestamp: " + path);
        }
        return ts.asLong();
    }

    private static boolean isAbsentOrEmptyArray(JsonNode node) {
        return node == null || node.isNull() || (node.isArray() && node.isEmpty());
    }

    private static double requireRangeNumber(JsonNode node, double min, double max, String path) {
        if (node == null || !node.isNumber() || !Double.isFinite(node.asDouble())) {
            throw new IllegalArgumentException(path + " 必须为有限数字");
        }
        double val = node.asDouble();
        if (val < min || val > max) {
            throw new IllegalArgumentException(path + " 超出有效范围 [" + min + ", " + max + "]");
        }
        return val;
    }

    private static int requireIntRange(JsonNode node, int min, int max, String path) {
        if (node == null || !node.isIntegralNumber() || node.asInt() < min || node.asInt() > max) {
            throw new IllegalArgumentException(path + " 必须为 " + min + ".." + max + " 的整数");
        }
        return node.asInt();
    }
}
