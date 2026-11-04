# 项目接入契约

## 资产读取

工具从后端执行 HTTP GET，无需浏览器跨域配置。平台地址和 MQTT 地址独立维护，采集器自身 host/port 不作为 Broker 地址。列表接口只允许请求所配置平台的同一 origin，不跟随重定向。Bearer Token 通过 Authorization 头传递。

PHM 本地默认地址为 `http://127.0.0.1:18880`，对应 PHM 的 `server.port`。默认使用以下接口，响应为 `{ "code": 200, "data": [...] }`：

- `GET /api/v1/collectors/list`
- `GET /api/v1/points/list`

也可将测点路径配置为 `/api/v1/points/list?collectorId={collectorId}`，工具按采集器依次请求，用其 ID 赋予返回测点归属。完整列表模式则要求测点提供关联采集器 ID。

单次列表最多 20000 条，连接超时 5 秒、单请求超时 15 秒。需要提供完整列表接口；不自动识别分页协议。未识别的采集器类型展示为 unsupported，禁止启动。

| 标准字段 | 必填 | 含义 / 默认映射 |
|---|---|---|
| collectorId | 是 | 稳定标识，可为数字或字符串；`/id` |
| collectorCode | 是 | 采集器唯一编码；`/code` |
| collectorName | 否 | 展示名称；`/name` |
| collectorType | 是 | 原始类型；`/type` |
| pointId | 是 | 测点稳定标识；`/id` |
| pointCollectorId | 完整列表模式必填 | 所属采集器 ID；`/collectorId` |
| pointCode | 是 | 唯一测点编码；`/code` |
| pointName | 否 | 展示名称；`/name` |
| pointDataType | 否 | 原始数值类型；`/dataType` |
| pointUnit | 否 | 单位；`/unit` |

字段路径采用 JSON Pointer：嵌套字段可写 `/asset/code`，`/` 字符用 `~1` 转义。`collectorsRoot/pointsRoot` 默认 `/data`，根本身为数组时填空字符串。`daqType/plcType` 默认分别为 `daq/plc`，可改为目标平台值，如 `DAQ/PLC`。所有映射值为字符串。

接口返回标量字段。采集器 ID/code 与测点 code 必须唯一。测点必须关联加载结果中的采集器。工具不根据编码前缀猜测采集器类型，亦不自动创建平台资产。平台业务 code 如为数值，必须等于 200；其他 envelope 可通过 root/字段映射接入，但非 200 数值 code 需要平台适配为成功结构。

示例映射：

```json
{
  "collectorsRoot": "/result/items",
  "pointsRoot": "/result/items",
  "collectorId": "/key",
  "collectorCode": "/serial",
  "collectorName": "/label",
  "collectorType": "/kind",
  "daqType": "DAQ",
  "plcType": "PLC",
  "pointId": "/key",
  "pointCollectorId": "/ownerKey",
  "pointCode": "/tag",
  "pointName": "/label",
  "pointDataType": "/valueType",
  "pointUnit": "/unit"
}
```

## 发送协议

首版 `PHM_RAW`：Topic 模板默认 `phm/v1/collector/{collectorCode}/telemetry/up`。唯一替换项为 collectorCode，可在采集器设置覆盖；禁止 MQTT 通配符。code 为 1～64 位字母、数字、下划线，不能以数字开头。fields 使用平台测点 code，values 按测点行排列且各行等长。

DAQ：`{ts, tsMode:-1, interval, fields, values}`。PLC：`{ts:timestamps[0], timestamps, fields, values}`。时间戳与采样间隔为微秒。布尔模拟使用数值 0/1；周期切换的低高值可以配置为其他数字。工具目前所有测点数值按 double 输出；要求整数 JSON token、特殊离散字典或二进制类型的项目，需要增加类型编码规则，不根据 dataType 自动强制转换。

信号生成参数：constant 使用 offset；sine 使用 offset/amplitude/frequency/phase/noise；noise 在 offset±amplitude 中均匀取值；drift 在 offset 附近按 period 缓慢正弦波动并可加噪声；toggle 每 period 秒在 min/max 间切换；counter 每采样增加 step。信号的逻辑时间跨包累计。PLC 抖动影响真实采样时间轴，逻辑信号周期按名义采样间隔演进。

新增发送协议时，可从 `PacketGenerator.generate` 的输出编码部分提取独立编码器，以统一的通道值、完整微秒时间轴和采集器配置作为输入；随后在项目模型和界面加入明确协议选择。不可将 PHM 的字段名、单位默认值静默套用于其他协议。

## 工具本地 HTTP API

仅 GET/POST，统一返回 `{code,message,data,timestamp}`，普通 timestamp 为毫秒。写接口限同源浏览器操作；本机 CLI 可不传 Origin，但须使用 localhost/127.0.0.1 Host。服务是本地单用户运行模型，无远程用户管理。

| Method | 路径 | 请求 / 响应 |
|---|---|---|
| POST | `/api/v1/platforms/load` | baseUrl、bearerToken、collectorsPath、pointsPath、mapping → Assets |
| POST | `/api/v1/brokers/connect` | host、port、username、password、tls |
| POST | `/api/v1/brokers/disconnect` | 无参数，停止全部并断开 |
| POST | `/api/v1/simulations/preview` | RunReq → topic、payload；不发送 |
| POST | `/api/v1/simulations/start` | `{collectors:[RunReq]}`；全体校验后启动 |
| POST | `/api/v1/simulations/stop` | `{codes:[...]}`；空数组停止全部 |
| GET | `/api/v1/simulations/status` | connected、broker、runs、最近200条logs |

RunReq 为 code、type、samples、intervalUs、publishMs、jitter（0～0.9）、count（0持续）、topicTemplate、signals。Signal 为 code、kind、offset、amplitude、frequency、phase、noise、min、max、step、period。数值参数必须完整提供且有限；period>0。批量最多100台，每包至多100万数值。采样与发送约束见 README。


## PHM 算法配置与 SSE 扩展

算法目录读取为可选独立步骤，不改变原有资产加载接口。默认读取devices/list、components/list、features/list。标准化输出Catalog(id,baseUrl,devices,groups,loadedAt)，Group包含deviceCode、componentCode、algorithmCode及完整Feature列表。Feature包含平台id/code/name/seq/unit以及来源测点id/code/name/collectorCode。

算法接口路径可在算法页设置；字段映射沿用项目mapping，可扩展：devicesRoot/componentsRoot/featuresRoot（均/data）；deviceId/Code/Name（/id,/code,/name）；componentId/DeviceId/Code/Name；featureId/DeviceId/ComponentId/Algorithm/Seq/Code/Name/Unit/Points；featurePointId（/id）。FeaturePoints默认/points，关联数组元素应提供测点ID。sourcePoint编码和采集器归属从实际测点接口解析。seq必须从0连续，不允许截断或重排配置身份。componentId为空表示设备级算法组。

算法上行严格使用PHM通信规范的feature/up和diag/up格式；不增加collectorCode或inputPackets。原始包ts、feature.ts、diag.ts完全相同且为微秒。原始采集与算法延迟由独立线程处理。Rule.method允许manual/rms/peak；rms/peak只选择该特征关联的单个来源测点，全部关联测点仍须存在于来源包。healthState是明确配置的0～3，faultAlarmFlag非负，feature主题的健康字段不会被当作设备状态来源。

| Method | 路径 | 请求 / 响应 |
|---|---|---|
| POST | /api/v1/algorithms/load | platform(PlatformReq)、devicesPath、componentsPath、featuresPath → Catalog |
| GET | /api/v1/simulations/batches | 最近实际已确认原始包的摘要、算法发布回执 |
| POST | /api/v1/algorithms/preview | batchId、plan → feature/diag Packet数组；不发布 |
| POST | /api/v1/algorithms/send | batchId、plan → 原始来源包摘要；异步提交一次算法任务 |
| POST | /api/v1/verification/subscribe | platform、target、clientId、pointIds?、featureIds?、events → text/event-stream |
| POST | /api/v1/verification/packet | platform、pointId、ts → PHM单测点原始包 |

RunReq新增可空algorithm(Plan)，原客户端可省略。Plan字段为catalogId、groupKey、producerCode、delayMs(0～60000)、sendFeature、sendDiag、healthState、faultAlarmFlag、rules。Rule为featureId、method、pointId（计算时必填）、value（手动模拟值，有限数）。服务持有最多8份平台目录快照，catalogId不可持久使用；服务重启后须重新加载。计划与原始包校验失败时不得部分启动原始采集。Status新增pendingAlgorithms，RunStatus新增finishing状态。

BatchInfo状态为raw-confirmed/pending/confirmed/cancelled/error；featurePublished/diagPublished分别表示对应Topic收到Broker确认，非平台入库断言。缓存限制与并发边界见README。

SSE中转保留源具名事件及data，不转换微秒业务时间。客户端订阅参数使用PHM现有规范；中转本地错误事件名为RELAY_ERROR，data为message对象。设备状态快照仍无唯一来源ts，验证页不以时间接近推断诊断来源。原始与特征的关联摘要按精确微秒ts匹配；同ts来自多个来源时仅表示当前观察到的同身份值，来源回查需结合pointId。
