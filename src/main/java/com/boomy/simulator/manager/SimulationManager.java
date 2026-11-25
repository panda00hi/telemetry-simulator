package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.BrokerReq;
import com.boomy.simulator.model.AlgorithmModels.BatchInfo;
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
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ConcurrentMap;

@Component
@RequiredArgsConstructor
public class SimulationManager {
    private final PacketGenerator generator;
    private final ObjectMapper mapper;
    private final AlgorithmManager algorithms;
    private final Map<String,Batch> batches=new LinkedHashMap<>();
    private long batchBytes;
    private final Semaphore algorithmSlots=new Semaphore(4);
    private final Set<Thread> algorithmTasks=ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final ArrayDeque<LogEntry> logs = new ArrayDeque<>();
    private volatile MqttAsyncClient client;
    private String broker = "";

    // 算法全量持续循环状态 (机械基于板卡 1s，工艺基于 PLC 50ms)
    private volatile Thread algorithmLoopThreadJx = null;
    private volatile Thread algorithmLoopThreadGy = null;
    private final AtomicBoolean algorithmLoopRunning = new AtomicBoolean(false);
    private final AtomicLong algorithmPacketsSent = new AtomicLong(0);
    private final AtomicLong algorithmGroupsSent = new AtomicLong(0);
    private volatile long algorithmLastTs = 0;
    private volatile int algorithmLoopIntervalMs = 2000;
    private volatile int algorithmJxIntervalMs = 1000;
    private volatile int algorithmGyIntervalMs = 50;
    private volatile String algorithmLastError = "";

    public static long currentMicroseconds() {
        Instant now = Instant.now();
        long micros = now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000L;
        if (micros % 1000L == 0) {
            long sub = now.getNano() % 1_000L;
            micros += (sub != 0 ? sub : ThreadLocalRandom.current().nextLong(1, 1000));
        }
        return micros;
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
        if (jobs.values().stream().anyMatch(j -> j.running) || !algorithmTasks.isEmpty()) throw new IllegalArgumentException("请先停止全部采集器，再切换 MQTT");
        if (!req.host().matches("[A-Za-z0-9.:-]+")) throw new IllegalArgumentException("Broker 只填写 IP 或域名，不含协议和路径");
        disconnect();
        String host = req.host().contains(":") && !req.host().startsWith("[") ? "[" + req.host() + "]" : req.host();
        String uri = (req.tls() ? "ssl://" : "tcp://") + host + ":" + req.port();
        MqttAsyncClient candidate = new MqttAsyncClient(uri, "sim-" + UUID.randomUUID().toString().substring(0, 12), new MemoryPersistence());
        MqttConnectOptions options = new MqttConnectOptions();
        options.setConnectionTimeout(5); options.setKeepAliveInterval(30);
        options.setAutomaticReconnect(true); options.setCleanSession(true); options.setMaxInflight(100);
        if (req.username() != null && !req.username().isBlank()) options.setUserName(req.username());
        if (req.password() != null && !req.password().isEmpty()) options.setPassword(req.password().toCharArray());
        try {
            candidate.connect(options).waitForCompletion(7000);
            client = candidate; broker = uri; log("", "info", "MQTT 已连接 " + uri);
        } catch (Exception ex) {
            candidate.close(true);
            throw new IllegalArgumentException("MQTT 连接失败，请检查地址、端口、认证及 TLS 设置");
        }
    }

    public synchronized void start(List<RunReq> requests) {
        if (client == null || !client.isConnected()) throw new IllegalArgumentException("请先连接 MQTT");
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
        // All requests are checked before any job is started.
        for (RunReq r : requests) {
            Job job = new Job(r); jobs.put(r.code(), job);
            job.thread.start(); log(r.code(), "info", "开始发送，QoS 1 / retain=false");
        }
    }

    public synchronized void stop(List<String> codes) {
        if(codes.isEmpty())algorithmTasks.forEach(Thread::interrupt);
        for (Job job : jobs.values()) {
            if (codes.isEmpty() || codes.contains(job.req.code())) {
                job.cancelled = true; job.running = false; job.thread.interrupt();
                job.pending.forEach(Thread::interrupt);
            }
        }
    }

    public synchronized Status status() {
        List<RunStatus> states = jobs.values().stream().map(j -> new RunStatus(j.req.code(), j.state(), j.published,
                j.bytes, j.failures, j.lastSentAt, j.lastPacketBytes, j.error)).sorted((a, b) -> a.code().compareTo(b.code())).toList();
        List<LogEntry> entries;
        synchronized (logs) { entries = new ArrayList<>(logs); }
        return new Status(client != null && client.isConnected(), broker, states, entries, algorithmTasks.size(), loopStatus());
    }

    @PreDestroy
    public synchronized void disconnect() throws Exception {
        stop(List.of());
        stopLoop();
        algorithmTasks.forEach(Thread::interrupt);
        for (Job j : jobs.values()) if (j.thread.isAlive()) j.thread.join(1500);
        for (Thread t : List.copyOf(algorithmTasks)) t.join(1500);
        if (client != null) {
            try { if (client.isConnected()) client.disconnectForcibly(1000, 1000); }
            finally { client.close(true); client = null; broker = ""; }
        }
        jobs.clear();
        synchronized(batches){batches.clear();batchBytes=0;}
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
    public synchronized PushAllReceipt pushAll(PushAllReq req) throws Exception {
        if (client == null || !client.isConnected()) throw new IllegalArgumentException("请先连接 MQTT");
        long ts = resolveTimestamp(req.ts());
        List<Packet> packets = algorithms.buildAllPackets(req, ts);
        List<String> topics = new ArrayList<>();
        int totalGroups = 0, jxCount = 0, gyCount = 0;
        Set<String> devices = new HashSet<>();

        for (Packet p : packets) {
            topics.add(p.topic());
            if (p.payload() instanceof List<?> devList) {
                for (Object devObj : devList) {
                    if (devObj instanceof Map<?, ?> devMap) {
                        devices.add(String.valueOf(devMap.get("deviceCode")));
                        if (devMap.get("components") instanceof List<?> comps) {
                            totalGroups += comps.size();
                            if (p.topic().contains("/jx/")) jxCount += comps.size();
                            else if (p.topic().contains("/gy/")) gyCount += comps.size();
                        }
                    }
                }
            }
            client.publish(p.topic(), mapper.writeValueAsBytes(p.payload()), 1, false).waitForCompletion(5000);
            algorithmPacketsSent.incrementAndGet();
        }
        algorithmGroupsSent.addAndGet(totalGroups);
        algorithmLastTs = ts;
        log("", "info", "已向 Broker 推送算法结果: " + totalGroups + " 组部件 (" + packets.size() + " 工业报文: " + String.join(", ", topics) + ")");
        return new PushAllReceipt(ts, totalGroups, jxCount, gyCount, devices.size(), topics, packets, "confirmed");
    }

    public List<Packet> previewAll(PushAllReq req) {
        long ts = resolveTimestamp(req.ts());
        return algorithms.buildAllPackets(req, ts);
    }

    public synchronized LoopStatus startLoop(LoopReq req) {
        if (client == null || !client.isConnected()) throw new IllegalArgumentException("请先连接 MQTT");
        stopLoop();
        algorithmJxIntervalMs = req.jxIntervalMs() != null && req.jxIntervalMs() > 0 ? req.jxIntervalMs() : 1000;
        algorithmGyIntervalMs = req.gyIntervalMs() != null && req.gyIntervalMs() > 0 ? req.gyIntervalMs() : 50;
        algorithmLoopIntervalMs = req.intervalMs() > 0 ? req.intervalMs() : algorithmJxIntervalMs;
        algorithmLoopRunning.set(true);
        algorithmLastError = "";
        final long loopStartTimeMs = System.currentTimeMillis();

        // 1. 机械算法推流 (基于板卡测点，默认 1000ms / 1s 一次)
        algorithmLoopThreadJx = Thread.ofVirtual().name("algo-loop-jx").unstarted(() -> {
            long intervalNs = algorithmJxIntervalMs * 1_000_000L;
            long deadline = System.nanoTime();
            while (algorithmLoopRunning.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    MqttAsyncClient mqtt = client;
                    if (mqtt == null || !mqtt.isConnected()) {
                        algorithmLastError = "MQTT 已断开";
                        Thread.sleep(1000);
                        continue;
                    }
                    long ts = currentMicroseconds();
                    long elapsedSec = (System.currentTimeMillis() - loopStartTimeMs) / 1000L;
                    PushAllReq pushReq = new PushAllReq(req.catalogId(), req.producerCode(), "jx", null, null, null,
                            req.healthState(), req.faultAlarmFlag(), req.jxScore(), req.gyScore(),
                            req.scenario(), req.addNoise() == null || req.addNoise(), ts, req.faults());
                    List<Packet> packets = algorithms.buildAllPackets(pushReq, ts, elapsedSec);
                    int count = 0;
                    for (Packet p : packets) {
                        if (!algorithmLoopRunning.get() || Thread.currentThread().isInterrupted()) break;
                        mqtt.publish(p.topic(), mapper.writeValueAsBytes(p.payload()), 1, false).waitForCompletion(5000);
                        algorithmPacketsSent.incrementAndGet();
                        if (p.payload() instanceof List<?> devList) {
                            for (Object devObj : devList) {
                                if (devObj instanceof Map<?, ?> devMap && devMap.get("components") instanceof List<?> comps) {
                                    count += comps.size();
                                }
                            }
                        }
                    }
                    algorithmGroupsSent.addAndGet(count);
                    algorithmLastTs = ts;
                    algorithmLastError = "";

                    deadline += intervalNs;
                    long waitNs = deadline - System.nanoTime();
                    if (waitNs > 0) Thread.sleep(waitNs / 1_000_000, (int) (waitNs % 1_000_000));
                    else deadline = System.nanoTime();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    algorithmLastError = e.getMessage() != null ? e.getMessage() : "机械算法持续推流异常";
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        });

        // 2. 工艺算法推流 (基于 PLC 测点，默认 50ms 一次)
        algorithmLoopThreadGy = Thread.ofVirtual().name("algo-loop-gy").unstarted(() -> {
            long intervalNs = algorithmGyIntervalMs * 1_000_000L;
            long deadline = System.nanoTime();
            while (algorithmLoopRunning.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    MqttAsyncClient mqtt = client;
                    if (mqtt == null || !mqtt.isConnected()) {
                        Thread.sleep(1000);
                        continue;
                    }
                    long ts = currentMicroseconds();
                    long elapsedSec = (System.currentTimeMillis() - loopStartTimeMs) / 1000L;
                    PushAllReq pushReq = new PushAllReq(req.catalogId(), req.producerCode(), "gy", null, null, null,
                            req.healthState(), req.faultAlarmFlag(), req.jxScore(), req.gyScore(),
                            req.scenario(), req.addNoise() == null || req.addNoise(), ts, req.faults());
                    List<Packet> packets = algorithms.buildAllPackets(pushReq, ts, elapsedSec);
                    int count = 0;
                    for (Packet p : packets) {
                        if (!algorithmLoopRunning.get() || Thread.currentThread().isInterrupted()) break;
                        mqtt.publish(p.topic(), mapper.writeValueAsBytes(p.payload()), 1, false).waitForCompletion(5000);
                        algorithmPacketsSent.incrementAndGet();
                        if (p.payload() instanceof List<?> devList) {
                            for (Object devObj : devList) {
                                if (devObj instanceof Map<?, ?> devMap && devMap.get("components") instanceof List<?> comps) {
                                    count += comps.size();
                                }
                            }
                        }
                    }
                    algorithmGroupsSent.addAndGet(count);
                    algorithmLastTs = ts;

                    deadline += intervalNs;
                    long waitNs = deadline - System.nanoTime();
                    if (waitNs > 0) Thread.sleep(waitNs / 1_000_000, (int) (waitNs % 1_000_000));
                    else deadline = System.nanoTime();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    algorithmLastError = e.getMessage() != null ? e.getMessage() : "工艺算法持续推流异常";
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
            }
        });

        algorithmLoopThreadJx.start();
        algorithmLoopThreadGy.start();
        log("", "info", "启动全量算法持续推流 (机械 " + algorithmJxIntervalMs + "ms 板卡源 + 工艺 " + algorithmGyIntervalMs + "ms PLC源)");
        return loopStatus();
    }

    public synchronized LoopStatus stopLoop() {
        boolean wasRunning = algorithmLoopRunning.getAndSet(false);
        if (algorithmLoopThreadJx != null) {
            algorithmLoopThreadJx.interrupt();
            algorithmLoopThreadJx = null;
        }
        if (algorithmLoopThreadGy != null) {
            algorithmLoopThreadGy.interrupt();
            algorithmLoopThreadGy = null;
        }
        if (wasRunning) {
            log("", "info", "全量算法持续推流已停止");
        }
        return loopStatus();
    }

    public LoopStatus loopStatus() {
        return new LoopStatus(algorithmLoopRunning.get(), algorithmLoopIntervalMs, algorithmJxIntervalMs, algorithmGyIntervalMs, algorithmPacketsSent.get(), algorithmGroupsSent.get(), algorithmLastTs, algorithmLastError);
    }

    private Batch remember(RunReq req,Packet packet,byte[] bytes) {
        long ts = 0L;
        if (packet.payload() instanceof Map<?,?> map && map.get("ts") instanceof Number n) {
            ts = n.longValue();
        }
        Batch b=new Batch(UUID.randomUUID().toString(),req.code(),ts,req.samples(),req.signals().stream().map(s->s.code()).toList(),bytes);
        synchronized(batches){
            batches.put(b.id,b);batchBytes+=bytes.length;
            while(batches.size()>32||batchBytes>32000000){String first=batches.keySet().iterator().next();batchBytes-=batches.remove(first).raw.length;}
        }
        return b;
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
                    mqtt.publish(p.topic(),mapper.writeValueAsBytes(p.payload()),1,false).waitForCompletion(5000);
                    batch.feature = true; batch.diag = true;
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

    private void log(String code, String level, String message) {
        synchronized (logs) {
            logs.addFirst(new LogEntry(System.currentTimeMillis(), code, level, message));
            while (logs.size() > 200) logs.removeLast();
        }
    }

    private final class Job {
        final RunReq req;
        final Thread thread;
        volatile boolean running = true, cancelled;
        final Set<Thread> pending=ConcurrentHashMap.newKeySet();
        volatile long published, bytes, failures, lastPacketBytes;
        volatile Long lastSentAt;
        volatile String error = "";
        volatile String phase = "running";
        Job(RunReq req) { this.req = req; thread = Thread.ofVirtual().name("collector-" + req.code()).unstarted(this::run); }
        String state() { if(!running&&!pending.isEmpty())return "finishing"; return running ? phase : thread.isAlive() ? "stopping" : error.isEmpty() ? "stopped" : "error"; }
        void run() {
            long intervalNs = req.publishMs() * 1000000;
            long deadline = System.nanoTime();
            long start = currentMicroseconds() - (long) Math.ceil((req.samples() - 1) * req.intervalUs() * (1 + (req.type().equals("plc") ? req.jitter() : 0)));
            long offset = 0;
            boolean paused = false;
            try {
                while (running && (req.count() == 0 || published < req.count())) {
                    MqttAsyncClient mqtt = client;
                    if (mqtt == null || !mqtt.isConnected()) {
                        phase = "reconnecting"; paused = true; Thread.sleep(250); continue;
                    }
                    if (paused) {
                        // Resume at current time rather than replaying an unbounded offline backlog.
                        start = Math.max(start, currentMicroseconds() - (long) Math.ceil((req.samples() - 1) * req.intervalUs() * (1 + (req.type().equals("plc") ? req.jitter() : 0))));
                        deadline = System.nanoTime(); paused = false;
                    }
                    phase = "running";
                    Packet packet = generator.generate(req, start, offset);
                    byte[] payload = mapper.writeValueAsBytes(packet.payload());
                    if (payload.length > 16000000) throw new IllegalArgumentException("报文超过 16MB，请减少测点或点数");
                    try {
                        mqtt.publish(packet.topic(), payload, 1, false).waitForCompletion(5000);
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
                running = false; log(req.code(), "info", "已停止，Broker 确认 " + published + " 包");
            }
        }
    }
}
