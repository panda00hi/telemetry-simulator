package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.CatalogReq;
import com.boomy.simulator.model.AlgorithmModels.Device;
import com.boomy.simulator.model.AlgorithmModels.SourcePoint;
import com.boomy.simulator.model.AlgorithmModels.Feature;
import com.boomy.simulator.model.AlgorithmModels.Group;
import com.boomy.simulator.model.AlgorithmModels.Catalog;
import com.boomy.simulator.model.AlgorithmModels.Plan;
import com.boomy.simulator.model.AlgorithmModels.Rule;
import com.boomy.simulator.model.Models.Packet;
import com.boomy.simulator.model.Models.RunReq;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;
import java.util.Comparator;

@Component
@RequiredArgsConstructor
public class AlgorithmManager {
    private final PlatformManager platform;
    private final Map<String,Catalog> catalogs = new LinkedHashMap<>();

    public synchronized Catalog load(CatalogReq request) throws Exception {
        var p=request.platform(); var mapping=p.mapping();
        var assets=platform.load(p);
        Map<String,Device> devices=new LinkedHashMap<>();
        for(JsonNode n:platform.readList(p,request.devicesPath(),mapping.getOrDefault("devicesRoot","/data"))) {
            Device d=new Device(field(n,mapping,"deviceId","/id",true),field(n,mapping,"deviceCode","/code",true),field(n,mapping,"deviceName","/name",false));
            if(devices.put(d.id(),d)!=null)throw new IllegalArgumentException("Duplicate platform device ID");
        }
        Map<String,JsonNode> components=new HashMap<>();
        for(JsonNode n:platform.readList(p,request.componentsPath(),mapping.getOrDefault("componentsRoot","/data")))
            components.put(field(n,mapping,"componentId","/id",true),n);
        Map<String,List<JsonNode>> groups=new LinkedHashMap<>();
        for(JsonNode n:platform.readList(p,request.featuresPath(),mapping.getOrDefault("featuresRoot","/data"))) {
            String key=field(n,mapping,"featureDeviceId","/deviceId",true)+"|"+field(n,mapping,"featureComponentId","/componentId",false)+"|"+field(n,mapping,"featureAlgorithm","/algorithmCode",true);
            groups.computeIfAbsent(key,k->new ArrayList<>()).add(n);
        }
        List<Group> out=new ArrayList<>(); Set<String> featureIds=new HashSet<>();
        for(var entry:groups.entrySet()) {
            JsonNode first=entry.getValue().getFirst();
            Device device=devices.get(field(first,mapping,"featureDeviceId","/deviceId",true));
            if(device==null)throw new IllegalArgumentException("Feature references unknown platform device");
            String componentId=field(first,mapping,"featureComponentId","/componentId",false);
            JsonNode component=components.get(componentId);
            if(!componentId.isBlank() && (component==null || !field(component,mapping,"componentDeviceId","/deviceId",true).equals(device.id())))
                throw new IllegalArgumentException("Feature component ownership mismatch");
            List<Feature> features=new ArrayList<>();
            for(JsonNode n:entry.getValue()) {
                JsonNode seq=n.at(mapping.getOrDefault("featureSeq","/seq"));
                if(!seq.isIntegralNumber() || !seq.canConvertToInt() || seq.intValue()<0)throw new IllegalArgumentException("Invalid platform feature seq");
                String id=field(n,mapping,"featureId","/id",true);
                if(!featureIds.add(id))throw new IllegalArgumentException("Duplicate feature ID");
                JsonNode source=n.at(mapping.getOrDefault("featurePoints","/points"));
                if(!source.isArray())throw new IllegalArgumentException("Platform feature points must be an array");
                List<SourcePoint> points=new ArrayList<>();
                for(JsonNode point:source) {
                    String pid=field(point,mapping,"featurePointId","/id",true);
                    var asset=assets.points().stream().filter(a->a.id().equals(pid)).findFirst().orElseThrow(()->new IllegalArgumentException("Feature references an unknown point: "+pid));
                    var collector=assets.collectors().stream().filter(c->c.id().equals(asset.collectorId())).findFirst().orElseThrow();
                    points.add(new SourcePoint(pid,asset.code(),asset.name(),collector.code()));
                }
                features.add(new Feature(id,field(n,mapping,"featureCode","/code",true),field(n,mapping,"featureName","/name",false),seq.intValue(),field(n,mapping,"featureUnit","/unit",false),List.copyOf(points)));
            }
            features.sort(Comparator.comparingInt(Feature::seq));
            for(int i=0;i<features.size();i++)if(features.get(i).seq()!=i)throw new IllegalArgumentException("Platform feature seq must be contiguous from 0: "+entry.getKey());
            out.add(new Group(entry.getKey(),device.code(),device.name(),component==null?null:field(component,mapping,"componentCode","/code",true),component==null?null:field(component,mapping,"componentName","/name",false),field(first,mapping,"featureAlgorithm","/algorithmCode",true),List.copyOf(features)));
        }
        Catalog catalog=new Catalog(UUID.randomUUID().toString(),p.baseUrl(),List.copyOf(devices.values()),List.copyOf(out),System.currentTimeMillis());
        catalogs.put(catalog.id(),catalog); while(catalogs.size()>8)catalogs.remove(catalogs.keySet().iterator().next());
        return catalog;
    }

    public synchronized Group group(Plan plan) {
        Catalog catalog=catalogs.get(plan.catalogId());
        if(catalog==null)throw new IllegalArgumentException("特征配置已过期，请重新从平台读取");
        return catalog.groups().stream().filter(g->g.key().equals(plan.groupKey())).findFirst().orElseThrow(()->new IllegalArgumentException("算法组不在平台配置中"));
    }
    public void validate(Plan plan, String collector, Set<String> fields) {
        if(plan==null)return;
        if(!plan.sendFeature()&&!plan.sendDiag())throw new IllegalArgumentException("至少选择发送特征或诊断");
        if(plan.producerCode()==null||!plan.producerCode().matches("[A-Za-z_][A-Za-z0-9_]{0,63}")||plan.delayMs()<0||plan.delayMs()>60000
                ||plan.healthState()<0||plan.healthState()>3||plan.faultAlarmFlag()<0)throw new IllegalArgumentException("算法发送参数无效");
        Group group=group(plan);
        Set<String> inputs=new HashSet<>();
        for(Feature feature:group.features())for(SourcePoint source:feature.points()) {
            if(!source.collectorCode().equals(collector)||!fields.contains(source.code()))
                throw new IllegalArgumentException("来源原始包不包含平台关联测点: "+source.code()+"（当前支持单采集器完整来源包）");
            inputs.add(source.id());
        }
        if(inputs.isEmpty())throw new IllegalArgumentException("平台算法组未关联原始测点，无法验证来源");
        if(plan.sendFeature()) {
            if(plan.rules()==null||plan.rules().size()!=group.features().size())throw new IllegalArgumentException("必须为平台组内每个特征设置模拟规则");
            Set<String> ids=new HashSet<>();
            for(Rule rule:plan.rules()) {
                Feature feature=group.features().stream().filter(f->f.id().equals(rule.featureId())).findFirst().orElseThrow(()->new IllegalArgumentException("未知平台特征"));
                if(!ids.add(rule.featureId())||rule.value()==null||!Double.isFinite(rule.value())||rule.method()==null
                        ||!List.of("manual","rms","peak").contains(rule.method()))throw new IllegalArgumentException("特征规则重复或参数无效");
                if(!rule.method().equals("manual")&&feature.points().stream().noneMatch(p->p.id().equals(rule.pointId())))throw new IllegalArgumentException("计算来源必须为该特征的平台关联测点");
            }
        }
    }
    public void validate(Plan plan, RunReq raw) { validate(plan,raw.code(),new HashSet<>(raw.signals().stream().map(s->s.code()).toList())); }

    public List<Packet> packets(Plan plan,String collector,JsonNode raw) {
        List<String> fields=new ArrayList<>(); raw.get("fields").forEach(n->fields.add(n.asText()));
        validate(plan,collector,new HashSet<>(fields)); Group group=group(plan);
        Map<String,Object> component=new LinkedHashMap<>();
        if(group.componentCode()!=null)component.put("componentCode",group.componentCode());
        component.put("algorithmCode",group.algorithmCode());component.put("healthState",plan.healthState());component.put("faultAlarmFlag",plan.faultAlarmFlag());
        Map<String,Object> root=new LinkedHashMap<>();root.put("deviceCode",group.deviceCode());root.put("ts",raw.get("ts").longValue());
        List<Packet> packets=new ArrayList<>();
        if(plan.sendFeature()) {
            List<Double> values=new ArrayList<>();
            for(Feature f:group.features()) {
                Rule r=plan.rules().stream().filter(x->x.featureId().equals(f.id())).findFirst().orElseThrow();double value=r.value();
                if(!r.method().equals("manual")) {
                    SourcePoint source=f.points().stream().filter(p->p.id().equals(r.pointId())).findFirst().orElseThrow();
                    JsonNode row=raw.get("values").get(fields.indexOf(source.code()));
                    double accumulated=0;for(JsonNode n:row)accumulated=r.method().equals("rms")?accumulated+n.doubleValue()*n.doubleValue():Math.max(accumulated,Math.abs(n.doubleValue()));
                    value=r.method().equals("rms")?Math.sqrt(accumulated/row.size()):accumulated;
                }
                if(!Double.isFinite(value))throw new IllegalArgumentException("计算产生非有限数值");values.add(value);
            }
            Map<String,Object> c=new LinkedHashMap<>(component);c.put("features",values);
            Map<String,Object> body=new LinkedHashMap<>(root);body.put("components",List.of(c));
            packets.add(new Packet("phm/v1/algorithm/"+plan.producerCode()+"/feature/up",body));
        }
        if(plan.sendDiag()) { Map<String,Object> body=new LinkedHashMap<>(root);body.put("components",List.of(component));packets.add(new Packet("phm/v1/algorithm/"+plan.producerCode()+"/diag/up",body)); }
        return packets;
    }
    private String field(JsonNode node,Map<String,String> mapping,String key,String fallback,boolean required) {
        JsonNode value=node.at(mapping.getOrDefault(key,fallback));
        if(value.isContainerNode())throw new IllegalArgumentException("映射字段必须为标量: "+key);
        String result=value.isNull()||value.isMissingNode()?"":value.asText();
        if(required&&result.isBlank())throw new IllegalArgumentException("缺少平台字段: "+key);
        return result;
    }
}
