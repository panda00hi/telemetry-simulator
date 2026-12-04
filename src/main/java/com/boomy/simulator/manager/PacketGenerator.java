package com.boomy.simulator.manager;

import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.RunReq;
import com.boomy.simulator.model.Models.Signal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class PacketGenerator {
    public void validate(RunReq r) {
        if (!r.code().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) throw new IllegalArgumentException("采集器 code 格式不正确");
        if (!List.of("daq", "plc").contains(r.type())) throw new IllegalArgumentException("不支持的采集器类型");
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
            if (!s.code().matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || !fields.add(s.code())
                    || List.of("timestamp", "ts", "sample_index", "sample_count", "sample_start_us", "interval_us", "collector_code", "type").contains(s.code().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("测点 code 非法、重复或为保留字段: " + s.code());
            }
            if (!List.of("constant", "sine", "noise", "drift", "toggle", "counter").contains(s.kind())) {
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
        List<Long> times = new ArrayList<>(r.samples());
        long current = startUs;
        for (int i = 0; i < r.samples(); i++) {
            if (i > 0) {
                double jitter = r.type().equals("plc") ? ThreadLocalRandom.current().nextDouble(-1, 1) * r.jitter() : 0;
                current = Math.addExact(current, Math.max(1, Math.round(r.intervalUs() * (1 + jitter))));
            }
            times.add(current);
        }
        List<List<Double>> values = new ArrayList<>();
        for (Signal signal : r.signals()) {
            List<Double> row = new ArrayList<>(r.samples());
            for (int i = 0; i < r.samples(); i++) {
                double seconds = (sampleOffset + i) * r.intervalUs() / 1000000.0;
                row.add(value(signal, seconds, sampleOffset + i));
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

    private double value(Signal s, double seconds, long index) {
        double random = ThreadLocalRandom.current().nextDouble(-1, 1);
        double val = switch (s.kind()) {
            case "constant" -> s.offset();
            case "sine" -> s.offset() + s.amplitude() * Math.sin(2 * Math.PI * s.frequency() * seconds + Math.toRadians(s.phase())) + random * s.noise();
            case "noise" -> s.offset() + random * s.amplitude();
            case "drift" -> s.offset() + s.amplitude() * Math.sin(2 * Math.PI * seconds / s.period()) + random * s.noise();
            case "toggle" -> ((long) Math.floor(seconds / s.period()) % 2 == 0) ? s.min() : s.max();
            case "counter" -> s.offset() + s.step() * index;
            default -> throw new IllegalArgumentException("未知信号类型");
        };
        if (s.dataType() != null) {
            String dt = s.dataType().toLowerCase(Locale.ROOT);
            if (dt.equals("integer") || dt.equals("int")) {
                return Math.rint(val);
            }
            if (dt.equals("boolean") || dt.equals("bool")) {
                return val > 0.5 ? 1.0 : 0.0;
            }
        }
        return val;
    }
}
