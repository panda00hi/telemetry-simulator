package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.BrokerReq;
import com.boomy.simulator.model.AlgorithmModels.BatchInfo;
import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.LoopReq;
import com.boomy.simulator.model.AlgorithmModels.LoopStatus;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.PushAllReq;
import com.boomy.simulator.model.AlgorithmModels.PushAllReceipt;
import com.boomy.simulator.model.AlgorithmModels.SendReq;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import com.boomy.simulator.model.Models.LogEntry;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.RunStatus;
import com.boomy.simulator.model.Models.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ConcurrentMap;
import java.util.function.IntSupplier;

@Component
@RequiredArgsConstructor
public class SimulationManager {
    public static final int MAX_ALGORITHM_BYTES = 1_048_576;
    public static final int MAX_RAW_BYTES = 67_108_864;
    private static final int MAX_BATCHES_PER_COLLECTOR = 6;
    private static final long MAX_BATCH_BYTES = 128_000_000L;
    private static final long MAX_CLOCK_ROLLBACK_WAIT_US = 10_000_000L;

    private final PacketGenerator generator;
    private final ObjectMapper mapper;
    private final AlgorithmManager algorithms;
    private final Map<String, Batch> batches = new LinkedHashMap<>();
    private final Map<String, ArrayDeque<String>> batchesByCollector = new LinkedHashMap<>();
    private final Map<String, Long> batchBytesByCollector = new LinkedHashMap<>();
    private long batchBytes;
    private final Semaphore algorithmSlots=new Semaphore(4);
    private final Set<Thread> algorithmTasks=ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final Set<Runnable> disconnectHooks = ConcurrentHashMap.newKeySet();
    private final Set<Runnable> stopAllHooks = ConcurrentHashMap.newKeySet();
    private final ArrayDeque<LogEntry> logs = new ArrayDeque<>();
    private volatile MqttAsyncClient client;
    private volatile BrokerConfig brokerConfig;
    private volatile String broker = "";
    private volatile IntSupplier packetLoopRunningCountSupplier = () -> 0;

    private record BrokerConfig(String uri, String username, char[] password) {
        void clearSecret() {
            if (password != null) {
                Arrays.fill(password, '\0');
            }
        }
    }

    // 算法全量持续循环状态 (机械 1s + 工艺 50ms + 智能调控 1s)
    private volatile Thread algorithmLoopThreadJx = null;
    private volatile Thread algorithmLoopThreadGy = null;
    private volatile Thread algorithmLoopThreadControl = null;
    private final AtomicBoolean algorithmLoopRunning = new AtomicBoolean(false);
    private final AtomicLong algoLoopGeneration = new AtomicLong(0);
    private final AtomicLong algorithmPacketsSent = new AtomicLong(0);
    private final AtomicLong algorithmGroupsSent = new AtomicLong(0);
    private final AtomicLong customPacketsSent = new AtomicLong(0);
    private volatile long algorithmLastTs = 0;
    private volatile int algorithmLoopIntervalMs = 2000;
    private volatile int algorithmJxIntervalMs = 1000;
    private volatile int algorithmGyIntervalMs = 50;
    private volatile int algorithmControlIntervalMs = 1000;
    private final ConcurrentMap<String, String> algorithmTrackErrors = new ConcurrentHashMap<>();

    public static long currentMicroseconds() {
        Instant now = Instant.now();
        long micros = now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000L;
        if (micros % 1000L == 0) {
            micros -= 1L;
        }
        return micros;
    }

    private static long maxBatchSpanUs(RunReq req) {
        return (long) Math.ceil((req.samples() - 1) * req.intervalUs() * (1 + (req.type().equals("plc") ? req.jitter() : 0)));
    }

    public static long resolveTimestamp(Long requestedTs) {
        long nowUs = currentMicroseconds();
        if (requestedTs == null || requestedTs <= 0) {
            return nowUs;
        }
        if (requestedTs % 1000L == 0) {
            long sub = nowUs % 1000L;
            return requestedTs + (sub != 0 ? sub : ThreadLocalRandom.current().nextLong(1, 1000));
        }
        return requestedTs;
    }

    public synchronized void connect(BrokerReq req) throws Exception {
        if (jobs.values().stream().anyMatch(j -> j.running)
                || !algorithmTasks.isEmpty()
                || algorithmLoopRunning.get()
                || packetLoopRunningCountSupplier.getAsInt() > 0) {
            throw new IllegalArgumentException("请先停止全部采集器与持续推流任务，再切换 MQTT");
        }
        if (!req.host().matches("[A-Za-z0-9.:-]+")) throw new IllegalArgumentException("Broker 只填写 IP 或域名，不含协议和路径");
        disconnect();
        String host = req.host().contains(":") && !req.host().startsWith("[") ? "[" + req.host() + "]" : req.host();
        String uri = (req.tls() ? "ssl://" : "tcp://") + host + ":" + req.port();
        String username = req.username() != null && !req.username().isBlank() ? req.username() : null;
        char[] password = req.password() != null && !req.password().isEmpty() ? req.password().toCharArray() : null;
        BrokerConfig config = new BrokerConfig(uri, username, password);
        try {
            MqttAsyncClient candidate = openClient(config, "sim-" + UUID.randomUUID().toString().substring(0, 12), "");
            client = candidate;
            brokerConfig = config;
            broker = uri;
            log("", "info", "MQTT 已连接 " + uri);
        } catch (Exception ex) {
            config.clearSecret();
            throw new IllegalArgumentException(describeConnectFailure(uri, ex));
        }
    }

    private static String describeConnectFailure(String uri, Exception ex) {
        MqttException mqttEx = findCause(ex, MqttException.class);
        if (mqttEx != null) {
            switch (mqttEx.getReasonCode()) {
                case MqttException.REASON_CODE_FAILED_AUTHENTICATION:
                    return "MQTT 认证失败（用户名或密码错误），请在系统设置中重新核对用户名和密码（刷新页面后密码需重新填写）";
                case MqttException.REASON_CODE_NOT_AUTHORIZED:
                    return "MQTT 未授权（Broker 拒绝该账号或 ClientId 接入），请检查权限配置";
                case MqttException.REASON_CODE_INVALID_CLIENT_ID:
                    return "MQTT ClientId 被拒绝，请检查 Broker 接入规则";
                default:
                    break;
            }
        }
        if (findCause(ex, SSLException.class) != null) {
            return "MQTT TLS 握手失败 (" + uri + ")，请确认是否应关闭 TLS 或检查系统信任证书";
        }
        if (findCause(ex, UnknownHostException.class) != null) {
            return "无法解析 Broker 主机地址 (" + uri + ")，请检查 IP 或域名拼写";
        }
        if (findCause(ex, ConnectException.class) != null || findCause(ex, SocketTimeoutException.class) != null) {
            return "无法连接到 Broker (" + uri + ")，请检查 IP、端口、服务状态与防火墙";
        }
        String detail = mqttEx != null && mqttEx.getMessage() != null ? mqttEx.getMessage() : ex.getMessage();
        return "MQTT 连接失败 (" + uri + ")" + (detail != null && !detail.isBlank() ? ": " + detail : "，请检查地址、端口、认证及 TLS 设置");
    }

    private static void publishWithConfirm(MqttAsyncClient mqtt, String topic, byte[] encoded) {
        try {
            mqtt.publish(topic, encoded, 1, false).waitForCompletion(5000);
        } catch (Exception ex) {
            MqttException mqttEx = findCause(ex, MqttException.class);
            String detail = mqttEx != null && mqttEx.getMessage() != null
                    ? mqttEx.getMessage()
                    : (ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            throw new IllegalArgumentException("MQTT 发布失败 (" + topic + "): " + detail);
        }
    }

    private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
        }
        return null;
    }

    private MqttAsyncClient openClient(BrokerConfig config, String clientId, String logCode) throws Exception {
        MqttAsyncClient candidate = new MqttAsyncClient(config.uri(), clientId, new MemoryPersistence());
        candidate.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                if (reconnect) {
                    log(logCode, "info", "MQTT 自动重连成功 " + serverURI);
                }
            }

            @Override
            public void connectionLost(Throwable cause) {
                String detail = cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : "";
                log(logCode, "warn", "MQTT 连接已断开，等待自动重连" + detail);
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                // Simulator is publish-only.
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
                // Delivery tracked via waitForCompletion.
            }
        });
        MqttConnectOptions options = new MqttConnectOptions();
        options.setConnectionTimeout(5);
        options.setKeepAliveInterval(30);
        options.setAutomaticReconnect(true);
        options.setCleanSession(true);
        options.setMaxInflight(512);
        if (config.username() != null) options.setUserName(config.username());
        if (config.password() != null) options.setPassword(config.password().clone());
        try {
            candidate.connect(options).waitForCompletion(7000);
            return candidate;
        } catch (Exception ex) {
            closeClientQuietly(candidate);
            throw ex;
        }
    }

    private static void closeClientQuietly(MqttAsyncClient mqtt) {
        if (mqtt == null) return;
        try {
            if (mqtt.isConnected()) mqtt.disconnectForcibly(1000, 1000);
        } catch (Exception ignored) {
        }
        try {
            mqtt.close(true);
        } catch (Exception ignored) {
        }
    }

    private static String collectorClientId(String collectorCode) {
        String safe = collectorCode.replaceAll("[^A-Za-z0-9_-]", "_");
        if (safe.length() > 24) {
            safe = safe.substring(0, 24);
        }
        return "sim-" + safe + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public synchronized void start(List<RunReq> requests) {
        BrokerConfig config = brokerConfig;
        if (client == null || !client.isConnected() || config == null) throw new IllegalArgumentException("请先连接 MQTT");
        HashSet<String> codes = new HashSet<>();
        for (RunReq r : requests) {
            generator.validate(r);
            algorithms.validate(r.algorithm(),r);
            if (!codes.add(r.code())) throw new IllegalArgumentException("重复采集器: " + r.code());
            Job old = jobs.get(r.code());
            if (old != null && (old.running || old.thread.isAlive() || !old.pending.isEmpty())) throw new IllegalArgumentException("采集器尚未停止: " + r.code());
        }
        if (jobs.values().stream().filter(j -> j.running).count() + requests.size() > 100) {
            throw new IllegalArgumentException("最多同时运行 100 台采集器");
        }
        // All requests are checked before any dedicated MQTT channel or job is started.
        List<MqttAsyncClient> opened = new ArrayList<>(requests.size());
        try {
            for (RunReq r : requests) {
                opened.add(openClient(config, collectorClientId(r.code()), r.code()));
            }
        } catch (Exception ex) {
            for (MqttAsyncClient mqtt : opened) {
                closeClientQuietly(mqtt);
            }
            throw new IllegalArgumentException("采集器独立 MQTT 通道连接失败: " + describeConnectFailure(config.uri(), ex));
        }
        long staggerDaqCount = requests.stream().filter(r -> "daq".equals(r.type()) && r.publishMs() >= 500).count();
        int daqIndex = 0;
        for (int i = 0; i < requests.size(); i++) {
            RunReq r = requests.get(i);
            long initialDelayMs = 0L;
            if (staggerDaqCount > 1 && "daq".equals(r.type()) && r.publishMs() >= 500) {
                long stepMs = Math.min(125L, r.publishMs() / staggerDaqCount);
                initialDelayMs = daqIndex * stepMs;
                daqIndex++;
            }
            Job job = new Job(r, opened.get(i), initialDelayMs);
            jobs.put(r.code(), job);
            job.thread.start();
            log(r.code(), "info", "开始发送，独立 MQTT 通道，QoS 1 / retain=false");
        }
    }

    public synchronized void stop(List<String> codes) {
        boolean stopAll = codes == null || codes.isEmpty();
        if (stopAll) {
            stopLoop();
            algorithmTasks.forEach(Thread::interrupt);
            for (Runnable hook : stopAllHooks) {
                try {
                    hook.run();
                } catch (Exception ignored) {
                    // Ensure collector stop proceeds even if a listener fails.
                }
            }
        }
        for (Job job : jobs.values()) {
            if (stopAll || codes.contains(job.req.code())) {
                job.cancelled = true; job.running = false; job.thread.interrupt();
                job.pending.forEach(Thread::interrupt);
            }
        }
    }

    public Status status() {
        List<RunStatus> states = jobs.values().stream().map(j -> new RunStatus(j.req.code(), j.state(), j.published,
                j.bytes, j.failures, j.lastSentAt, j.lastPacketBytes, j.error)).sorted((a, b) -> a.code().compareTo(b.code())).toList();
        List<LogEntry> entries;
        synchronized (logs) { entries = new ArrayList<>(logs); }
        MqttAsyncClient mqtt = client;
        return new Status(mqtt != null && mqtt.isConnected(), broker, states, entries,
                algorithmTasks.size(), loopStatus(), packetLoopRunningCountSupplier.getAsInt());
    }

    public void setPacketLoopRunningCountSupplier(IntSupplier supplier) {
        if (supplier != null) {
            this.packetLoopRunningCountSupplier = supplier;
        }
    }

    public boolean isConnected() {
        MqttAsyncClient mqtt = client;
        return mqtt != null && mqtt.isConnected();
    }

    public void addDisconnectHook(Runnable hook) {
        if (hook != null) {
            disconnectHooks.add(hook);
        }
    }

    public void addStopAllHook(Runnable hook) {
        if (hook != null) {
            stopAllHooks.add(hook);
        }
    }

    @PreDestroy
    public synchronized void disconnect() throws Exception {
        stop(List.of());
        stopLoop();
        for (Runnable hook : disconnectHooks) {
            try {
                hook.run();
            } catch (Exception ignored) {
                // Ensure MQTT disconnect proceeds even if a listener fails.
            }
        }
        algorithmTasks.forEach(Thread::interrupt);
        for (Job j : jobs.values()) if (j.thread.isAlive()) j.thread.join(1500);
        for (Job j : jobs.values()) j.closeClient();
        for (Thread t : List.copyOf(algorithmTasks)) t.join(1500);
        MqttAsyncClient current = client;
        BrokerConfig oldConfig = brokerConfig;
        brokerConfig = null;
        if (oldConfig != null) oldConfig.clearSecret();
        if (current != null) {
            closeClientQuietly(current);
            client = null;
            broker = "";
        }
        jobs.clear();
        synchronized (batches) {
            batches.clear();
            batchesByCollector.clear();
            batchBytesByCollector.clear();
            batchBytes = 0;
        }
        synchronized (logs) { logs.clear(); }
    }

    public List<BatchInfo> batches() {
        synchronized(batches){return batches.values().stream().map(Batch::info).toList().reversed();}
    }
    private Batch batch(String id) {
        synchronized(batches){Batch b=batches.get(id);if(b==null)throw new IllegalArgumentException("原始包已过期，请发送新包并选择来源");return b;}
    }
    public List<Packet> previewAlgorithm(SendReq req) throws Exception {
        Batch b=batch(req.batchId());return algorithms.packets(req.plan(),b.code,mapper.readTree(b.raw));
    }
    public synchronized BatchInfo sendAlgorithm(SendReq req) throws Exception {
        if(client==null||!client.isConnected())throw new IllegalArgumentException("请先连接 MQTT");
        Batch b=batch(req.batchId());
        algorithms.packets(req.plan(),b.code,mapper.readTree(b.raw));
        schedule(b,req.plan(),null);return b.info();
    }
    public PushAllReceipt pushAll(PushAllReq req) throws Exception {
        MqttAsyncClient mqtt = client;
        if (mqtt == null || !mqtt.isConnected()) throw new IllegalArgumentException("请先连接 MQTT");
        long ts = resolveTimestamp(req.ts());
        List<Packet> packets = algorithms.buildAllPackets(req, ts);
        List<String> topics = new ArrayList<>();
        List<byte[]> encodedPayloads = new ArrayList<>(packets.size());
        int totalGroups = 0, jxCount = 0, gyCount = 0, controlCount = 0;
        Set<String> scopes = new HashSet<>();

        for (Packet p : packets) {
            byte[] encoded = mapper.writeValueAsBytes(p.payload());
            if (encoded.length > MAX_ALGORITHM_BYTES) {
                throw new IllegalArgumentException("算法报文超过 1 MiB 限制 (" + encoded.length + " bytes): " + p.topic());
            }
            encodedPayloads.add(encoded);
        }

        for (int i = 0; i < packets.size(); i++) {
            Packet p = packets.get(i);
            byte[] encoded = encodedPayloads.get(i);
            topics.add(p.topic());
            int count = countPacketComponents(p, scopes);
            if (p.topic().contains("/jx/")) {
                jxCount += count;
                totalGroups += count;
            } else if (p.topic().contains("/gy/")) {
                gyCount += count;
                totalGroups += count;
            } else if (p.topic().contains("/control/")) {
                controlCount += count;
                totalGroups += count;
            }
            publishWithConfirm(mqtt, p.topic(), encoded);
            algorithmPacketsSent.incrementAndGet();
        }
        algorithmGroupsSent.addAndGet(totalGroups);
        algorithmLastTs = ts;
        log("", "info", "已向 Broker 推送算法结果: " + totalGroups + " 组对象 (" + packets.size() + " 工业报文: " + String.join(", ", topics) + ")");
        return new PushAllReceipt(ts, totalGroups, jxCount, gyCount, controlCount, scopes.size(), topics, packets, "confirmed");
    }

    private static int countPacketComponents(Packet p, Set<String> scopes) {
        if (!(p.payload() instanceof Map<?, ?> rootMap)) return 0;
        if (p.topic().contains("/control/")) {
            if (rootMap.get("process_ctrl") instanceof Map<?, ?> ctrlMap) {
                if (scopes != null) scopes.add("FTGT");
                return ctrlMap.size();
            }
            return 0;
        }
        int count = 0;
        for (var entry : rootMap.entrySet()) {
            if (scopes != null) scopes.add(String.valueOf(entry.getKey()));
            if (entry.getValue() instanceof Map<?, ?> compMap) {
                for (var compKey : compMap.keySet()) {
                    if (!"feature_importance".equals(String.valueOf(compKey))) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    public List<Packet> previewAll(PushAllReq req) {
        long ts = resolveTimestamp(req.ts());
        return algorithms.buildAllPackets(req, ts);
    }

    public synchronized LoopStatus startLoop(LoopReq req) {
        if (client == null || !client.isConnected()) throw new IllegalArgumentException("请先连接 MQTT");
        if (req == null) throw new IllegalArgumentException("持续推流参数不能为空");

        int jxMs = req.jxIntervalMs() != null ? req.jxIntervalMs() : 1000;
        int gyMs = req.gyIntervalMs() != null ? req.gyIntervalMs() : 50;
        int ctrlMs = req.controlIntervalMs() != null ? req.controlIntervalMs() : 1000;
        if (jxMs < 50 || jxMs > 60000) throw new IllegalArgumentException("jxIntervalMs 须在 50～60000 ms 之间");
        if (gyMs < 50 || gyMs > 60000) throw new IllegalArgumentException("gyIntervalMs 须在 50～60000 ms 之间");
        if (ctrlMs < 50 || ctrlMs > 60000) throw new IllegalArgumentException("controlIntervalMs 须在 50～60000 ms 之间");
        int mainMs = req.intervalMs() > 0 ? req.intervalMs() : jxMs;
        if (req.intervalMs() < 0 || mainMs < 50 || mainMs > 60000) {
            throw new IllegalArgumentException("intervalMs 须在 50～60000 ms 之间");
        }

        String producer = AlgorithmManager.validateProducerCode(
                req.producerCode() != null && !req.producerCode().isBlank() ? req.producerCode() : "ALG_SIM_01");
        Catalog cat = algorithms.catalog(req.catalogId());
        boolean hasJx = cat.groups().stream().anyMatch(g -> !AlgorithmManager.isPlcGroup(g));
        boolean hasGy = cat.groups().stream().anyMatch(AlgorithmManager::isPlcGroup);
        final boolean includeControl = req.includeControl() == null || req.includeControl();
        if (!hasJx && !hasGy && !includeControl) {
            throw new IllegalArgumentException("当前算法配置字典中没有可推流的算法组");
        }
        if (includeControl) {
            algorithms.buildControlPacket(producer, req.control(), currentMicroseconds(), false);
        }

        stopLoop();
        algorithmJxIntervalMs = jxMs;
        algorithmGyIntervalMs = gyMs;
        algorithmControlIntervalMs = ctrlMs;
        algorithmLoopIntervalMs = mainMs;
        final long generation = algoLoopGeneration.incrementAndGet();
        algorithmLoopRunning.set(true);
        algorithmTrackErrors.clear();
        final long loopStartTimeMs = System.currentTimeMillis();

        List<String> startedTracks = new ArrayList<>();
        if (hasJx) {
            algorithmLoopThreadJx = createAlgoLoopTrack("algo-loop-jx", "jx", algorithmJxIntervalMs, req, loopStartTimeMs, generation);
            algorithmLoopThreadJx.start();
            startedTracks.add("机械 " + algorithmJxIntervalMs + "ms");
        }
        if (hasGy) {
            algorithmLoopThreadGy = createAlgoLoopTrack("algo-loop-gy", "gy", algorithmGyIntervalMs, req, loopStartTimeMs, generation);
            algorithmLoopThreadGy.start();
            startedTracks.add("工艺 " + algorithmGyIntervalMs + "ms");
        }
        if (includeControl) {
            algorithmLoopThreadControl = createAlgoLoopTrack("algo-loop-control", "control", algorithmControlIntervalMs, req, loopStartTimeMs, generation);
            algorithmLoopThreadControl.start();
            startedTracks.add("智能调控 " + algorithmControlIntervalMs + "ms");
        }

        log("", "info", "启动全量算法持续推流 (" + String.join(" + ", startedTracks) + ")");
        return loopStatus();
    }

    private Thread createAlgoLoopTrack(String threadName, String mode, int intervalMs, LoopReq req, long loopStartTimeMs, long generation) {
        return Thread.ofVirtual().name(threadName).unstarted(() -> {
            long intervalNs = intervalMs * 1_000_000L;
            long deadline = System.nanoTime();
            while (algorithmLoopRunning.get() && algoLoopGeneration.get() == generation && !Thread.currentThread().isInterrupted()) {
                try {
                    MqttAsyncClient mqtt = client;
                    if (mqtt == null || !mqtt.isConnected()) {
                        algorithmTrackErrors.put(mode, "MQTT 已断开");
                        Thread.sleep(1000);
                        deadline = System.nanoTime();
                        continue;
                    }
                    long ts = currentMicroseconds();
                    long elapsedSec = (System.currentTimeMillis() - loopStartTimeMs) / 1000L;
                    PushAllReq pushReq = new PushAllReq(
                            req.catalogId(), req.producerCode(), mode, null, null, null, null,
                            req.healthState(), req.faultAlarmFlag(), req.jxScore(), req.dqScore(), req.gyScore(),
                            req.scenario(), req.addNoise() == null || req.addNoise(),
                            req.includeCorrelation(), req.includeImportance(), req.control(), ts, req.faults()
                    );
                    List<Packet> packets = algorithms.buildAllPackets(pushReq, ts, elapsedSec);
                    int count = 0;
                    for (Packet p : packets) {
                        if (!algorithmLoopRunning.get() || algoLoopGeneration.get() != generation || Thread.currentThread().isInterrupted()) break;
                        byte[] encoded = mapper.writeValueAsBytes(p.payload());
                        if (encoded.length > MAX_ALGORITHM_BYTES) {
                            throw new IllegalArgumentException("算法报文超过 1 MiB 限制 (" + encoded.length + " bytes): " + p.topic());
                        }
                        mqtt.publish(p.topic(), encoded, 1, false).waitForCompletion(5000);
                        algorithmPacketsSent.incrementAndGet();
                        count += countPacketComponents(p, null);
                    }
                    algorithmGroupsSent.addAndGet(count);
                    algorithmLastTs = ts;
                    algorithmTrackErrors.remove(mode);

                    deadline += intervalNs;
                    long waitNs = deadline - System.nanoTime();
                    if (waitNs > 0) Thread.sleep(waitNs / 1_000_000, (int) (waitNs % 1_000_000));
                    else deadline = System.nanoTime();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!algorithmLoopRunning.get() || algoLoopGeneration.get() != generation || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    algorithmTrackErrors.put(mode, e.getMessage() != null ? e.getMessage() : (mode + " 算法持续推流异常"));
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    deadline = System.nanoTime();
                }
            }
        });
    }

    public synchronized LoopStatus stopLoop() {
        boolean wasRunning = algorithmLoopRunning.getAndSet(false);
        algoLoopGeneration.incrementAndGet();
        Thread tJx = algorithmLoopThreadJx;
        Thread tGy = algorithmLoopThreadGy;
        Thread tCtrl = algorithmLoopThreadControl;
        algorithmLoopThreadJx = null;
        algorithmLoopThreadGy = null;
        algorithmLoopThreadControl = null;
        if (tJx != null) tJx.interrupt();
        if (tGy != null) tGy.interrupt();
        if (tCtrl != null) tCtrl.interrupt();
        joinQuietly(tJx, 2000);
        joinQuietly(tGy, 2000);
        joinQuietly(tCtrl, 2000);
        if (wasRunning) {
            log("", "info", "全量算法持续推流已停止");
        }
        return loopStatus();
    }

    private static void joinQuietly(Thread t, long timeoutMs) {
        if (t != null && t != Thread.currentThread() && t.isAlive()) {
            try {
                t.join(timeoutMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public LoopStatus loopStatus() {
        return new LoopStatus(algorithmLoopRunning.get(), algorithmLoopIntervalMs, algorithmJxIntervalMs,
                algorithmGyIntervalMs, algorithmControlIntervalMs, algorithmPacketsSent.get(),
                algorithmGroupsSent.get(), algorithmLastTs, currentAlgorithmLastError());
    }

    private String currentAlgorithmLastError() {
        if (algorithmTrackErrors.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        for (String track : List.of("jx", "gy", "control")) {
            String err = algorithmTrackErrors.get(track);
            if (err != null && !err.isBlank()) {
                parts.add(track + ": " + err);
            }
        }
        return String.join("; ", parts);
    }

    Batch remember(RunReq req, Packet packet, byte[] bytes) {
        long ts = 0L;
        if (packet.payload() instanceof Map<?, ?> map && map.get("ts") instanceof Number n) {
            ts = n.longValue();
        }
        Batch b = new Batch(UUID.randomUUID().toString(), req.code(), ts, req.samples(), req.signals().stream().map(s -> s.code()).toList(), bytes);
        synchronized (batches) {
            batches.put(b.id, b);
            batchBytes += bytes.length;
            ArrayDeque<String> queue = batchesByCollector.computeIfAbsent(b.code, k -> new ArrayDeque<>());
            queue.addLast(b.id);
            batchBytesByCollector.merge(b.code, (long) bytes.length, Long::sum);
            while (queue.size() > MAX_BATCHES_PER_COLLECTOR) {
                evictOldestFromCollectorLocked(b.code);
            }
            while (batchBytes > MAX_BATCH_BYTES && !batches.isEmpty()) {
                String victimCollector = pickEvictionCollectorLocked();
                if (victimCollector == null) {
                    break;
                }
                evictOldestFromCollectorLocked(victimCollector);
            }
        }
        return b;
    }

    private String pickEvictionCollectorLocked() {
        String best = null;
        int bestMulti = -1;
        int bestCount = -1;
        long bestBytes = -1L;
        for (var entry : batchesByCollector.entrySet()) {
            ArrayDeque<String> q = entry.getValue();
            if (q.isEmpty()) continue;
            int count = q.size();
            int multi = count > 1 ? 1 : 0;
            long colBytes = batchBytesByCollector.getOrDefault(entry.getKey(), 0L);
            if (multi > bestMulti
                    || (multi == bestMulti && colBytes > bestBytes)
                    || (multi == bestMulti && colBytes == bestBytes && count > bestCount)) {
                best = entry.getKey();
                bestMulti = multi;
                bestCount = count;
                bestBytes = colBytes;
            }
        }
        return best;
    }

    private void evictOldestFromCollectorLocked(String collectorCode) {
        ArrayDeque<String> q = batchesByCollector.get(collectorCode);
        if (q == null || q.isEmpty()) return;
        String id = q.removeFirst();
        Batch removed = batches.remove(id);
        if (removed != null) {
            batchBytes = Math.max(0L, batchBytes - removed.raw.length);
            long remaining = batchBytesByCollector.getOrDefault(collectorCode, 0L) - removed.raw.length;
            if (remaining <= 0L || q.isEmpty()) {
                batchBytesByCollector.remove(collectorCode);
            } else {
                batchBytesByCollector.put(collectorCode, remaining);
            }
        }
        if (q.isEmpty()) {
            batchesByCollector.remove(collectorCode);
        }
    }
    private void schedule(Batch batch,Plan plan,Job owner) {
        synchronized(batch){
            if(!batch.state.equals("raw-confirmed"))throw new IllegalArgumentException("该来源包已有算法发送任务，请选择新包；未知回执不可盲目重发");
            if(!algorithmSlots.tryAcquire())throw new IllegalArgumentException("算法待发送任务已达4个，请缩短延迟或降低原始发送频率");
            batch.state="pending";
        }
        Thread task=Thread.ofVirtual().name("algorithm-"+batch.id).unstarted(()->{
            try {
                Thread.sleep(plan.delayMs());
                if(owner!=null&&owner.cancelled)throw new InterruptedException();
                List<Packet> packets=algorithms.packets(plan,batch.code,mapper.readTree(batch.raw));
                for(Packet p:packets){
                    if(Thread.currentThread().isInterrupted() || owner!=null&&owner.cancelled)throw new InterruptedException();
                    MqttAsyncClient mqtt=client;if(mqtt==null||!mqtt.isConnected())throw new IllegalStateException("MQTT 已断开，算法任务未自动重试");
                    byte[] encoded = mapper.writeValueAsBytes(p.payload());
                    if (encoded.length > MAX_ALGORITHM_BYTES) throw new IllegalArgumentException("算法报文超过 1 MiB 限制 (" + encoded.length + " bytes)");
                    mqtt.publish(p.topic(),encoded,1,false).waitForCompletion(5000);
                    boolean isGy = p.topic().contains("/gy/");
                    if (plan.sendFeature()) batch.feature = true;
                    if (plan.sendDiag() && !isGy) batch.diag = true;
                }
                batch.state="confirmed";log(batch.code,"info","算法 Broker 确认，来源 ts="+batch.ts);
            }catch(InterruptedException e){batch.state="cancelled";batch.error="算法任务已取消；已提交部分需核对平台";Thread.currentThread().interrupt();}
            catch(Exception e){batch.state="error";batch.error=e instanceof IllegalArgumentException||e instanceof IllegalStateException?e.getMessage():"算法发布未确认，请核对平台后再操作";log(batch.code,"error",batch.error);}
            finally{algorithmSlots.release();algorithmTasks.remove(Thread.currentThread());if(owner!=null)owner.pending.remove(Thread.currentThread());}
        });
        algorithmTasks.add(task);if(owner!=null)owner.pending.add(task);task.start();
    }
    private static final class Batch {
        final String id,code;final long ts,createdAt=System.currentTimeMillis();final int samples;final List<String> fields;final byte[] raw;
        volatile boolean feature,diag;volatile String state="raw-confirmed",error="";
        Batch(String id,String code,long ts,int samples,List<String> fields,byte[] raw){this.id=id;this.code=code;this.ts=ts;this.samples=samples;this.fields=fields;this.raw=raw;}
        BatchInfo info(){return new BatchInfo(id,code,ts,createdAt,samples,fields,feature,diag,state,error);}
    }

    public int publishRawJson(String topic, JsonNode payload, int maxBytes, String logTag) throws Exception {
        return publishRawJson(topic, payload, maxBytes, logTag, false);
    }

    public int publishRawJson(String topic, JsonNode payload, int maxBytes, String logTag, boolean silentLog) throws Exception {
        MqttAsyncClient mqtt = client;
        if (mqtt == null || !mqtt.isConnected()) {
            throw new IllegalArgumentException("请先连接 MQTT");
        }
        if (topic == null || topic.isBlank() || topic.contains("+") || topic.contains("#") || topic.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("MQTT Topic 无效");
        }
        if (payload == null || payload.isNull()) {
            throw new IllegalArgumentException("报文内容不能为空");
        }
        byte[] encoded = mapper.writeValueAsBytes(payload);
        if (maxBytes > 0 && encoded.length > maxBytes) {
            throw new IllegalArgumentException("报文超过大小限制 (" + encoded.length + " / " + maxBytes + " bytes)");
        }
        publishWithConfirm(mqtt, topic, encoded);
        customPacketsSent.incrementAndGet();
        if (!silentLog) {
            String tag = (logTag != null && !logTag.isBlank()) ? logTag : "custom";
            log(tag, "info", "已发布指定 JSON 报文 -> " + topic + " (" + encoded.length + " bytes, QoS 1 / retain=false)");
        }
        return encoded.length;
    }

    public void logEvent(String code, String level, String message) {
        log(code, level, message);
    }

    private void log(String code, String level, String message) {
        synchronized (logs) {
            logs.addFirst(new LogEntry(System.currentTimeMillis(), code, level, message));
            while (logs.size() > 200) logs.removeLast();
        }
    }

    private final class Job {
        final RunReq req;
        final MqttAsyncClient mqttClient;
        final long initialDelayMs;
        final Thread thread;
        final AtomicBoolean clientClosed = new AtomicBoolean(false);
        volatile boolean running = true, cancelled;
        final Set<Thread> pending=ConcurrentHashMap.newKeySet();
        volatile long published, bytes, failures, lastPacketBytes;
        volatile Long lastSentAt;
        volatile String error = "";
        volatile String phase = "running";
        Job(RunReq req, MqttAsyncClient mqttClient, long initialDelayMs) {
            this.req = req;
            this.mqttClient = mqttClient;
            this.initialDelayMs = initialDelayMs;
            this.thread = Thread.ofVirtual().name("collector-" + req.code()).unstarted(this::run);
        }
        void closeClient() {
            if (clientClosed.compareAndSet(false, true)) {
                closeClientQuietly(mqttClient);
            }
        }
        String state() { if(!running&&!pending.isEmpty())return "finishing"; return running ? phase : thread.isAlive() ? "stopping" : error.isEmpty() ? "stopped" : "error"; }
        void run() {
            long intervalNs = req.publishMs() * 1000000L;
            long spanUs = maxBatchSpanUs(req);
            long offset = 0;
            boolean paused = false;
            try {
                if (initialDelayMs > 0) {
                    Thread.sleep(initialDelayMs);
                }
                long deadline = System.nanoTime();
                long start = currentMicroseconds() - spanUs;
                while (running && (req.count() == 0 || published < req.count())) {
                    if (!mqttClient.isConnected()) {
                        phase = "reconnecting"; paused = true; Thread.sleep(250); continue;
                    }
                    if (paused) {
                        // Resume at current time rather than replaying an unbounded offline backlog.
                        start = Math.max(start, currentMicroseconds() - spanUs);
                        deadline = System.nanoTime(); paused = false;
                    }
                    long endTs = start + spanUs;
                    long nowUs = currentMicroseconds();
                    if (endTs > nowUs) {
                        if (endTs - nowUs > MAX_CLOCK_ROLLBACK_WAIT_US) {
                            log(req.code(), "warn", "检测到系统时钟大幅回拨，已按当前系统时间重置采样窗口");
                            start = nowUs - spanUs;
                            deadline = System.nanoTime();
                        } else {
                            while (running && !Thread.currentThread().isInterrupted()) {
                                nowUs = currentMicroseconds();
                                long remainingUs = endTs - nowUs;
                                if (remainingUs <= 0) {
                                    break;
                                }
                                long waitNs = Math.min(remainingUs * 1000L, 250_000_000L);
                                Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                            }
                            if (!running || Thread.currentThread().isInterrupted()) {
                                break;
                            }
                            deadline = System.nanoTime();
                        }
                    }
                    phase = "running";
                    Packet packet = generator.generate(req, start, offset);
                    byte[] payload = mapper.writeValueAsBytes(packet.payload());
                    if (payload.length > MAX_RAW_BYTES) throw new IllegalArgumentException("报文超过 64MB，请减少测点或点数");
                    try {
                        mqttClient.publish(packet.topic(), payload, 1, false).waitForCompletion(5000);
                    } catch (Exception ex) {
                        if (!running || Thread.currentThread().isInterrupted()) break;
                        failures++; error = "MQTT 发布未确认，已停止；平台是否接收需要核对，避免自动重复发送";
                        log(req.code(), "error", error); break;
                    }
                    published++; bytes += payload.length; lastPacketBytes = payload.length; lastSentAt = System.currentTimeMillis();
                    Batch source=remember(req,packet,payload);
                    if(req.algorithm()!=null) {
                        try{schedule(source,req.algorithm(),this);}
                        catch(IllegalArgumentException e){source.state="error";source.error=e.getMessage();log(req.code(),"error",source.error);}
                    }
                    start += req.publishMs() * 1000; offset += req.samples();
                    if (req.count() != 0 && published >= req.count()) break;
                    deadline += intervalNs;
                    long now = System.nanoTime();
                    if (now > deadline + intervalNs) {
                        log(req.code(), "warn", "发送耗时超过周期，已跳过积压时段");
                        long skipped = (now - deadline) / intervalNs;
                        start += skipped * req.publishMs() * 1000; offset += skipped * req.samples();
                        deadline += skipped * intervalNs;
                    }
                    long waitNs = deadline - System.nanoTime();
                    if (waitNs > 0) Thread.sleep(waitNs / 1000000, (int) (waitNs % 1000000));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                failures++; error = "生成或发送失败: " + ex.getClass().getSimpleName(); log(req.code(), "error", error);
            } finally {
                running = false;
                closeClient();
                log(req.code(), "info", "已停止，Broker 确认 " + published + " 包");
            }
        }
    }
}
