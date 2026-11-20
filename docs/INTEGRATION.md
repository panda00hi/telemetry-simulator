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

首版 `PHM_RAW`：Topic 模板默认 `phm/v1/collector/{collectorCode}/telemetry/up` 或 `process/v1/collector/{collectorCode}/telemetry/up`。唯一替换项为 collectorCode，可在采集器设置覆盖；禁止 MQTT 通配符。code 为 1～64 位字母、数字、下划线，不能以数字开头。fields 使用平台测点 code，values 按测点行排列且各行等长。

DAQ：`{ts, tsMode:-1, interval, fields, values}`。PLC：`{ts:timestamps[0], timestamps, fields, values}`。时间戳与采样间隔为微秒。

### 工业数采采样点数与频度规范
严格对齐工业现场数采与采集卡硬件规格，同时支持开发调测自由配置点数与周期：
1. **板卡高频采集（DAQ）**：
   - 生产基线默认每秒上报 1 次（`publishMs = 1000`）；
   - **10kHz 测点**：标准基线单次采样 10,000 点（`samples = 10000`），采样间隔 100 微秒（`intervalUs = 100`）；开发测试阶段允许自主配置（如缩减至每包 10 点，单包覆盖 1ms 时域）；
   - **200kHz 测点**：标准基线单次采样 200,000 点（`samples = 200000`），采样间隔 5 微秒（`intervalUs = 5`）；开发测试阶段允许自主配置（如缩减至每包 200 点，单包覆盖 1ms 时域）；
   - 时序约束：单包时间跨度（`samples * intervalUs`）不得超过上报周期（`publishMs * 1000`），确保时序不重叠。
   - 通道数：高频板卡严格遵循 1～64 个测点限制，数据矩阵按通道优先（channel-major）排列。
2. **PLC 楼层低频采集**：
   - 生产基线默认每 50ms 上报 1 次（`publishMs = 50`，20Hz 单点即采即传）；
   - 开发测试阶段支持配置低频上报（如每秒 2 次：`publishMs = 500` 或 `publishMs = 1000, samples = 2` 等）；
   - 时序约束：最大批次跨度必须小于上报周期。
   - 通道数：支持多测点扩展（放宽至 256 通道）。

### 测点数值类型处理
- 普通浮点（float / double）：支持各种波形（sine, drift, noise等）并可叠加连续噪声；
- 整数测点（integer / int）：自动执行无小数取整（`Math.rint`），避免平台校验报错；
- 布尔测点（boolean / bool）：规范化为数值 `0.0` 或 `1.0`。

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

RunReq 为 code、type、samples、intervalUs、publishMs、jitter（0～0.9）、count（0持续）、topicTemplate、signals。Signal 为 code、kind、offset、amplitude、frequency、phase、noise、min、max、step、period、dataType。数值参数必须完整提供且有限；period>0。批量最多100台，每包至多100万数值。采样与发送约束见 README。

## PHM / wd-process 算法统一上行与 SSE 扩展

平台已收敛统一算法结果协议（收敛为 `MECHANICAL_ANALYSIS_V1` 与 `PROCESS_ANALYSIS_V1`，取消原 feature/up 与 diag/up 拆分上报）：

1. **上行 Topic 规范**：
   - 机械算法：`process/v1/algorithm/{producerCode}/jx/result/up`
   - 工艺算法：`process/v1/algorithm/{producerCode}/gy/result/up`

2. **上行 Payload 报文结构（根 JSON 数组）**：
```json
[
  {
    "deviceCode": "CLINKER_LINE_1",
    "components": [
      {
        "componentCode": "CALCINER",
        "algorithmCode": "MECHANICAL_ANALYSIS_V1",
        "ts": 1791600000000000,
        "features": [12.5, 4.0, 38.2],
        "score": 95.0,
        "healthState": 0,
        "faultAlarmFlag": 0
      }
    ]
  }
]
```
   - **工艺算法约束**：严禁携带 `healthState` 或 `faultAlarmFlag` 字段（平台强校验报错）；
   - **机械算法约束**：`healthState`（0～3）与 `faultAlarmFlag`（0/1）必须成对提供；
   - **健康评分**：支持可选 `score`（0～100 浮点数）；
   - **时间戳与特征**：`ts` 位于 component 内部（严格微秒，与来源原始包完全一致）；`features` 必须按平台特征 `seq` 严格对齐输出。

3. **算法特征双轨推流机制与周期规范**：
   - 特征是由原始采集数据计算而来，因而其推送周期与原始数据源精确匹配：
     - **机械算法（`MECHANICAL_ANALYSIS_V1`）**：基于板卡高频测点，默认周期 **1000ms（1秒）** 一次（`jxIntervalMs = 1000`）；
     - **工艺算法（`PROCESS_ANALYSIS_V1`）**：基于 PLC 低频测点，默认周期 **50ms** 一次（`gyIntervalMs = 50`，即 20 次/秒）；
   - 双轨推流在后端采用双虚拟线程（`algo-loop-jx` 与 `algo-loop-gy`）独立调度运行，互不阻塞，并在微秒时间轴上平滑向前演进。

4. **主系统 SSE 实时流校验规范 (wd-process 18880)**：
   主系统提供三大专用实时流接口，并通过严格的白名单校验（`QueryParameterValidation.allowOnly`）：
   - **测点原始流 (`GET /api/v1/stream/points`)**：
     - 白名单参数：`clientId`、`componentId`（可选）、`ids`（可选测点ID列表）
     - 事件输出：`CONNECTED`、`RAW_DATA`（DAQ高频原始波形，多测点共用时间轴）、`POINT_VALUES`（PLC实时测点值）
   - **算法特征流 (`GET /api/v1/stream/features`)**：
     - 白名单参数：`clientId`、`componentId`（可选）、`ids`（可选特征ID列表）、`sourceType`（`daq` 或 `plc`）
     - 事件输出：`CONNECTED`、`FEATURE_VALUES`（各部件算法计算特征值、时序趋势与状态等级）
   - **全厂总览快照 (`GET /api/v1/stream/overview`)**：
     - 白名单参数：`clientId`
     - 事件输出：`CONNECTED`、`OVERVIEW_SNAPSHOT`（全厂5大系统140部件健康评分、资产统计、采集速率、工况自控与异常监控变量）

| Method | 路径 | 请求 / 响应 |
|---|---|---|
| POST | /api/v1/algorithms/load | platform(PlatformReq)、devicesPath、componentsPath、featuresPath → Catalog |
| GET | /api/v1/simulations/batches | 最近实际已确认原始包的摘要、算法发布回执 |
| POST | /api/v1/algorithms/preview | batchId、plan → 统一算法 Packet 数组；不发布 |
| POST | /api/v1/algorithms/send | batchId、plan → 原始来源包摘要；异步提交一次算法任务 |
| POST | /api/v1/algorithms/push-all | producerCode、mode(all/jx/gy/device/single/selected)、deviceCode、groupKey、groupKeys、scenario、healthState、faultAlarmFlag、score、addNoise → PushAllReceipt (发送报文与数量统计) |
| POST | /api/v1/algorithms/preview-all | 同 push-all 参数 → 预览生成的 Packet 数组，不发布 |
| POST | /api/v1/algorithms/loop/start | 同 push-all 参数 + jxIntervalMs(100~60000) + gyIntervalMs(10~60000) → 启动全量算法双轨持续推送任务 |
| POST | /api/v1/algorithms/loop/stop | 无参数 → 停止全量算法周期推送 |
| GET | /api/v1/algorithms/loop/status | 无参数 → LoopStatus(running, jxIntervalMs, gyIntervalMs, packetsSent, groupsSent, lastTs, error) |
| POST | /api/v1/verification/subscribe | platform、channel(points/features/overview)、componentId?、sourceType?、ids?、clientId → text/event-stream |
| POST | /api/v1/verification/packet | platform、pointId、ts → PHM单测点原始包 |

RunReq 新增可空 algorithm(Plan)，原客户端可省略。Plan 字段为 catalogId、groupKey、producerCode、delayMs(0～60000)、sendFeature、sendDiag、healthState、faultAlarmFlag、rules、score。Rule 为 featureId、method、pointId（计算时必填）、value（手动模拟值，有限数）。服务持有最多 8 份平台目录快照，catalogId 不可持久使用；服务重启后须重新加载。
BatchInfo 状态为 raw-confirmed/pending/confirmed/cancelled/error；featurePublished/diagPublished 表示对应算法收到 Broker 确认。

SSE中转保留源具名事件及data，不转换微秒业务时间。客户端订阅参数使用PHM现有规范；中转本地错误事件名为RELAY_ERROR，data为message对象。设备状态快照仍无唯一来源ts，验证页不以时间接近推断诊断来源。原始与特征的关联摘要按精确微秒ts匹配；同ts来自多个来源时仅表示当前观察到的同身份值，来源回查需结合pointId。
