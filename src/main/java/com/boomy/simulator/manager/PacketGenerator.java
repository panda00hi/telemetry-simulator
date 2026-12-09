package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

@Component
public class PacketGenerator {
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    private static final Set<String> VALID_TYPES = Set.of("daq", "plc");
    private static final Set<String> VALID_KINDS = Set.of("constant", "sine", "noise", "drift", "toggle", "counter");
    private static final Set<String> RESERVED_FIELDS = Set.of(
            "timestamp", "ts", "sample_index", "sample_count", "sample_start_us", "interval_us", "collector_code", "type"
    );

    public void validate(RunReq r) {
        if (!CODE_PATTERN.matcher(r.code()).matches()) throw new IllegalArgumentException("采集器 code 格式不正确");
        if (!VALID_TYPES.contains(r.type())) throw new IllegalArgumentException("不支持的采集器类型");
        if (r.samples() < 1 || r.samples() > 1000000 || r.intervalUs() < 1 || r.intervalUs() > Integer.MAX_VALUE
                || r.publishMs() < 10 || r.publishMs() > 86400000 || r.count() < 0
                || !Double.isFinite(r.jitter()) || r.jitter() < 0 || r.jitter() > 0.9) {
            throw new IllegalArgumentException("采样或上报参数超出范围");
        }
        if (r.signals().isEmpty() || r.signals().size() > 1000 || (long) r.samples() * r.signals().size() > 10000000) {
            throw new IllegalArgumentException("每包支持 1～1000 个测点，最多 10000000 个数值");
        }
        if (r.type().equals("daq") && r.signals().size() > 64) {
            throw new IllegalArgumentException("DAQ 板卡每包最多支持 64 个测点/通道");
        }
        if (r.type().equals("daq") && (long) r.samples() * r.intervalUs() > r.publishMs() * 1000L) {
            throw new IllegalArgumentException("DAQ 采样跨度（点数 × 采样间隔）不能大于上报周期");
        }
        if (r.type().equals("plc") && Math.ceil((r.samples() - 1) * r.intervalUs() * (1 + r.jitter())) >= r.publishMs() * 1000) {
            throw new IllegalArgumentException("PLC 最大批次跨度必须小于上报周期");
        }
        if (!r.topicTemplate().contains("{collectorCode}") || r.topicTemplate().contains("+") || r.topicTemplate().contains("#")
                || r.topicTemplate().indexOf('\0') >= 0 || r.topicTemplate().replace("{collectorCode}", "").contains("{")
                || r.topicTemplate().replace("{collectorCode}", "").contains("}")) {
            throw new IllegalArgumentException("Topic 必须包含 {collectorCode}，且不能含通配符或未知占位符");
        }
        HashSet<String> fields = new HashSet<>();
        for (Signal s : r.signals()) {
            if (!CODE_PATTERN.matcher(s.code()).matches() || !fields.add(s.code())
                    || RESERVED_FIELDS.contains(s.code().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("测点 code 非法、重复或为保留字段: " + s.code());
            }
            if (!VALID_KINDS.contains(s.kind())) {
                throw new IllegalArgumentException("未知信号类型: " + s.kind());
            }
            for (double v : new double[]{s.offset(), s.amplitude(), s.frequency(), s.phase(), s.noise(), s.min(), s.max(), s.step(), s.period()}) {
                if (!Double.isFinite(v) || Math.abs(v) > 1e12) throw new IllegalArgumentException("信号参数必须为有限数，绝对值不超过 1e12");
            }
            if (s.amplitude() < 0 || s.frequency() < 0 || s.noise() < 0 || s.max() < s.min() || s.period() <= 0) {
                throw new IllegalArgumentException("幅值、频率、噪声不能为负；周期须大于零，最大值不能小于最小值");
            }
            if (s.kind().equals("counter") && s.step() < 0) throw new IllegalArgumentException("累计计数步长不能为负");
        }
    }

    public Packet generate(RunReq r, long startUs, long sampleOffset) {
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        boolean isPlc = r.type().equals("plc");
        List<Long> times = new ArrayList<>(r.samples());
        long current = startUs;
        for (int i = 0; i < r.samples(); i++) {
            if (i > 0) {
                double jitter = isPlc ? rng.nextDouble(-1, 1) * r.jitter() : 0;
                current = Math.addExact(current, Math.max(1, Math.round(r.intervalUs() * (1 + jitter))));
            }
            times.add(current);
        }
        double intervalSec = r.intervalUs() / 1_000_000.0;
        List<List<Double>> values = new ArrayList<>(r.signals().size());
        for (Signal signal : r.signals()) {
            int normMode = resolveNormMode(signal.dataType());
            double omega = 2 * Math.PI * signal.frequency();
            double phaseRad = Math.toRadians(signal.phase());
            double driftOmega = 2 * Math.PI / signal.period();
            double noiseAmp = signal.noise();
            List<Double> row = new ArrayList<>(r.samples());
            for (int i = 0; i < r.samples(); i++) {
                long index = sampleOffset + i;
                double seconds = index * intervalSec;
                double val = switch (signal.kind()) {
                    case "constant" -> signal.offset();
                    case "sine" -> signal.offset() + signal.amplitude() * Math.sin(omega * seconds + phaseRad)
                            + (noiseAmp > 0 ? rng.nextDouble(-1, 1) * noiseAmp : 0.0);
                    case "noise" -> signal.offset() + rng.nextDouble(-1, 1) * signal.amplitude();
                    case "drift" -> signal.offset() + signal.amplitude() * Math.sin(driftOmega * seconds)
                            + (noiseAmp > 0 ? rng.nextDouble(-1, 1) * noiseAmp : 0.0);
                    case "toggle" -> ((long) Math.floor(seconds / signal.period()) % 2 == 0) ? signal.min() : signal.max();
                    case "counter" -> signal.offset() + signal.step() * index;
                    default -> throw new IllegalArgumentException("未知信号类型");
                };
                if (normMode == 1) {
                    val = Math.rint(val);
                } else if (normMode == 2) {
                    val = val > 0.5 ? 1.0 : 0.0;
                }
                row.add(val);
            }
            values.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (r.type().equals("daq")) {
            body.put("ts", times.getLast()); body.put("tsMode", -1); body.put("interval", r.intervalUs());
        } else {
            body.put("ts", times.getFirst()); body.put("timestamps", times);
        }
        body.put("fields", r.signals().stream().map(Signal::code).toList());
        body.put("values", values);
        return new Packet(r.topicTemplate().replace("{collectorCode}", r.code()), body);
    }

    private static int resolveNormMode(String dataType) {
        if (dataType == null) {
            return 0;
        }
        String dt = dataType.toLowerCase(Locale.ROOT);
        if (dt.equals("integer") || dt.equals("int")) {
            return 1;
        }
        if (dt.equals("boolean") || dt.equals("bool")) {
            return 2;
        }
        return 0;
    }
}
