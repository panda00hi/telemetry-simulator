package com.boomy.simulator.manager;

import com.boomy.simulator.model.AlgorithmModels.LookupReq;
import com.boomy.simulator.model.AlgorithmModels.SubscribeReq;
import com.boomy.simulator.model.Models.PlatformReq;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;

@Component
@RequiredArgsConstructor
public class VerificationManager {
    private final ObjectMapper mapper;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Semaphore slots=new Semaphore(8);
    public SseEmitter subscribe(SubscribeReq req) {
        if(!req.target().matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || req.clientId().length()>128
                || req.events().size()>3 || !List.of("RAW_DATA","ALGO_FEATURE","STATUS_DASHBOARD").containsAll(req.events()))throw new IllegalArgumentException("订阅目标或事件无效");

        SseEmitter emitter=new SseEmitter(31*60*1000L);AtomicReference<InputStream> stream=new AtomicReference<>();
        Runnable close=()->{InputStream input=stream.getAndSet(null);if(input!=null)try{input.close();}catch(Exception ignored){}};
        String query="clientId="+encode(req.clientId())+"&deviceCode="+encode(req.target())+"&events="+encode(String.join(",",req.events()));
        query+=ids("pointIds",req.pointIds())+ids("featureIds",req.featureIds());
        HttpRequest request=request(req.platform(),"/api/v1/stream/subscribe?"+query).header("Accept","text/event-stream").build();
        if(!slots.tryAcquire())throw new IllegalArgumentException("最多8个验证连接，请关闭旧连接");
        Thread thread=Thread.ofVirtual().name("sse-verification").unstarted(()->{
            try {
                HttpResponse<InputStream> response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
                stream.set(response.body());
                if(response.statusCode()!=200)throw new IllegalArgumentException("PHM SSE HTTP "+response.statusCode()+"，请核对目标编码、筛选与认证");
                if(!response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"))throw new IllegalArgumentException("平台未返回 SSE，请检查后端地址");
                try(BufferedReader reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8))) {
                    String event="message",line;StringBuilder data=new StringBuilder();
                    while(!Thread.currentThread().isInterrupted()&&(line=reader.readLine())!=null) {
                        if(line.isEmpty()) {
                            if(!data.isEmpty()){emitter.send(SseEmitter.event().name(event).data(data.toString()));data.setLength(0);}
                            event="message";
                        }else if(line.startsWith("event:"))event=line.substring(6).stripLeading();
                        else if(line.startsWith("data:")){if(!data.isEmpty())data.append('\n');data.append(line.substring(5).stripLeading());if(data.length()>8388608)throw new IllegalArgumentException("SSE单帧超过8MB");}
                        else if(line.startsWith(":"))emitter.send(SseEmitter.event().comment("PHM heartbeat"));
                    }
                }
                emitter.complete();
            }catch(Exception e){try{emitter.send(SseEmitter.event().name("RELAY_ERROR").data(mapper.writeValueAsString(Map.of("message",e instanceof IllegalArgumentException?e.getMessage():"PHM SSE 已断开，请检查平台并重连"))));emitter.complete();}catch(Exception ignored){emitter.completeWithError(e);}}
            finally{close.run();slots.release();}
        });
        emitter.onCompletion(()->{close.run();thread.interrupt();});emitter.onTimeout(()->{close.run();thread.interrupt();});emitter.onError(e->{close.run();thread.interrupt();});
        thread.start();return emitter;
    }
    public JsonNode lookup(LookupReq req) throws Exception {
        var response=http.send(request(req.platform(),"/api/v1/point-data/packet?pointId="+req.pointId()+"&ts="+req.ts()).timeout(Duration.ofSeconds(15)).build(),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)throw new IllegalArgumentException("PHM 来源回查 HTTP "+response.statusCode());
        JsonNode root=mapper.readTree(response.body());
        if(root.path("code").asInt()!=200)throw new IllegalArgumentException("PHM 来源包查询失败，请核对 pointId 与微秒 ts");
        return root.get("data");
    }
    private HttpRequest.Builder request(PlatformReq p,String path) {
        URI base=URI.create(p.baseUrl().replaceAll("/+$","")+"/");
        if(!List.of("http","https").contains(base.getScheme())||base.getHost()==null||base.getUserInfo()!=null)throw new IllegalArgumentException("无效平台地址");
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofMinutes(31)).GET();
        if(p.bearerToken()!=null&&!p.bearerToken().isBlank())builder.header("Authorization","Bearer "+p.bearerToken());return builder;
    }
    private String ids(String key,List<Long> ids) {
        if(ids==null)return "";
        if(ids.isEmpty()||ids.size()>1000||ids.stream().anyMatch(x->x==null||x<=0))throw new IllegalArgumentException("订阅ID列表无效");
        return "&"+key+"="+encode(String.join(",",ids.stream().map(String::valueOf).toList()));
    }
    private String encode(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
}
