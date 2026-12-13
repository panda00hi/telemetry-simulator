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
   - 模拟器生产基线默认每秒上报 1 次（`publishMs = 1000`），同时支持按现场 2 秒打包规格（`publishMs = 2000`、10kHz `20,000` 点 / 200kHz `400,000` 点）手动调参；
   - **10kHz 测点**：默认单次采样 10,000 点（`samples = 10000`），采样间隔 100 微秒（`intervalUs = 100`）；开发测试阶段允许自主配置（如缩减至每包 10 点，或扩展至 2 秒 20,000 点）；
   - **200kHz 测点**：默认单次采样 200,000 点（`samples = 200000`），采样间隔 5 微秒（`intervalUs = 5`）；开发测试阶段允许自主配置（如缩减至每包 200 点，或扩展至现场 2 秒 400,000 点）；
   - 时序约束：单包时间跨度（`samples * intervalUs`）不得超过上报周期（`publishMs * 1000`），确保时序不重叠。单包原始报文上限放宽至 64 MiB（JSON 回放单通道上限 400,000 点）。
   - 通道数：高频板卡严格遵循 1～64 个测点限制，数据矩阵按通道优先（channel-major）排列。
2. **PLC 子系统低频采集（8 路子系统采集器）**：
   - 全厂共 16 路采集流（8 路 DAQ 板卡 + 8 路子系统 PLC：`PLC_CNFS`、`PLC_OAFS`、`PLC_ACFS`、`PLC_WSFS`、`PLC_RSFS`、`PLC_FILT`、`PLC_FTGT`、`PLC_CAS`，合计 507 测点，其中 PLC 410 点）；
   - 生产基线默认每 50ms 上报 1 次（`publishMs = 50`，20Hz 单点即采即传）；
   - 开发测试阶段支持配置低频上报（如每秒 2 次：`publishMs = 500` 或 `publishMs = 1000, samples = 2` 等）；
   - 时序约束：模拟器发送器固定使用 `timestamps` + `ts = timestamps[0]`，最大批次跨度必须小于上报周期；JSON 加载回放同时兼容现场真实包格式（单样本仅 `ts`、多样本 `timestamps` 或显式 `interval`+`tsMode` 0/-1，以及 `values` 中的 JSON 布尔值 `true`/`false`）；
   - 通道数：支持单子系统全量 PLC 测点同包上报（PLC 通道上限已放宽至 1000，DAQ 仍严格保持 1～64 通道）。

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
| GET | `/api/v1/simulations/status` | connected、broker、runs、algoLoop、packetLoopRunningCount、最近200条logs |

RunReq 为 code、type、samples、intervalUs、publishMs、jitter（0～0.9）、count（0持续）、topicTemplate、signals。Signal 为 code、kind、offset、amplitude、frequency、phase、noise、min、max、step、period、dataType。数值参数必须完整提供且有限；period>0。批量最多100台，每包至多 1000 万（10,000,000）数值。采样与发送约束见 README。

## PHM / wd-process 1128 算法结果协议与 SSE 扩展

平台自 1128 版本起全面切换为**子系统根键对象报文格式**，涵盖状态表征（`jx`）、关键控制参数（`gy`）与智能调控（`control`）三类独立主题：

1. **上行 Topic 与大小约束**：
   - 状态表征（机械/电气）：`process/v1/algorithm/{producerCode}/jx/result/up`
   - 关键控制参数（工艺）：`process/v1/algorithm/{producerCode}/gy/result/up`
   - 智能调控（焙烧炉）：`process/v1/algorithm/{producerCode}/control/result/up`
   - 约束：`producerCode` 严禁使用 `"PLATFORM"`；算法单包编码载荷上限 **1 MiB**（`1,048,576` bytes），MQTT 固定 QoS 1、`retain = false`。

2. **状态表征（`jx`）与关键控制参数（`gy`）Payload 结构（JSON 对象）**：
   - 根键为工艺子系统编码（共 9 个：`RSFS`, `OAFS`, `ACFS`, `WSFS`, `CNFS`, `FILT`, `FTGT`, `CAS`, `NPCS`），子键为部件编码（如 `H202`、`V101`）；`gy` 在子系统对象内另含同级 `feature_importance` 对象。
   - 全厂共 **86 组算法、767 项特征**（39 组机械 `jx` / 661 特征 + 47 组工艺 `gy` / 106 特征，130 条 PLC 显式输入绑定；过滤系统 `V116`/`V113` 含 `seq=0` 压力特征 `V116_PRES`/`V113_PRES` 与 `seq=1` 液位特征 `V116_LVL`/`V113_LVL`）。**1128 线协议不再输出 `*_code_lst` 字段**，平台按 MySQL `feature.seq`（`0..N-1` 连续顺序）严格配对特征数组长度，单项允许 `null`。六台戽斗 `gy_feature` 顺序为 `H2xx_FLW_DEV`（勺轮流量偏差）、`H2xx_SPD`（驱动转速）、`H2xx_SPD_DEV_RATE`（转速偏差率）；`F323` 第 2 项振动特征编码为 `F323_VIB_RMS`；106 项 PLC 特征 `type` 统一为 `process`。
   - **状态表征（`jx`）部件字段**：
     - 必填 `timestamp`（严格微秒）、`health_state`（0～3）与 `fault_alarm_flag`（0/1，二者必须成对出现）、可选 `data_len`（如 `10000`/`200000`）；
     - 特征按物理类型分组上报（无 `*_code_lst`）：`vib_feature`、`current_feature`、`voltage_feature`、`noise_feature`、`ae_feature`、`pressure_feature`、`temp_feature`；
     - 评分：`jx_score`（仅配置了机械评分指标的部件上报）、`dq_score`（电气评分，0～100 或 `null`）；
     - 相关性：`correlate_v2v_name_lst`、`correlate_v2v`（对称方阵，对角为 `1.0`，范围 `[-1, 1]`，最大 64 轴，容差 `1e-4`）、`top10_v2v`（`[i, j, r]` 最多 10 项，须与矩阵 `[i][j]` 在 `1e-4` 内一致）；未触发计算时 `correlate_v2v` 与 `top10_v2v` 均为空（或缺失/`null`），此时 `correlate_v2v_name_lst` 可省略、`null` 或为空数组 `[]`。
   - **关键控制参数（`gy`）部件与子系统字段**：
     - 部件字段：`timestamp`（微秒）、`gy_feature`（无 `gy_feature_code_lst`）、可选 `gy_score`（如 `CALCINER` 无评分目标时允许省略或 `null`，发送非空数值将拒绝）；**严禁携带 `health_state` 或 `fault_alarm_flag`**；
     - 子系统同级 `feature_importance`：可选 `timestamp`（缺省时主系统取同包子系统部件最大业务微秒时间）、`feature_name_lst`（任意已配置的合法 PLC 测点编码，允许跨子系统）和 `feature_importance_lst`（权重）；无重要度输出时两数组均为空 `[]`。

```json
{
  "CNFS": {
    "H202": {
      "timestamp": 1795757470245420,
      "vib_feature": [0.6488, 0.0408],
      "jx_score": 94.2,
      "dq_score": 0.0,
      "health_state": 0,
      "data_len": 10000,
      "correlate_v2v": [[1.0, 0.4783], [0.4783, 1.0]],
      "top10_v2v": [[0, 1, 0.4783]],
      "correlate_v2v_name_lst": ["H202_VIB_SEV", "H202_VIB_RMS"],
      "fault_alarm_flag": 0
    }
  }
}
```

3. **智能调控（`control`）Payload 结构**：
```json
{
  "process_ctrl": {
    "FTGT_process": {
      "timestamp": 1795745921829503,
      "ctrl_para_name": ["PLC_FTGT_AIR_FLOW_SET_1", "PLC_FTGT_SCR_SPD_SET_1", "PLC_FTGT_OPEN_PCT_1", "PLC_FTGT_OPEN_PCT_3"],
      "ctrl_para_present": [0.9, 0.9, 30.0, 30.0],
      "ctrl_para_state": 0,
      "ctrl_para_lower": [0.81, 0.88, 29.0, 29.0],
      "ctrl_para_upper": [0.99, 0.92, 31.0, 31.0],
      "ctrl_para_template_sample_weight": [-0.000015, 0.000184]
    }
  }
}
```

4. **三轨推流机制与周期规范**：
   - **机械/状态表征 (`jx`)**：基于板卡高频测点，默认周期 **1000ms** (`jxIntervalMs = 1000`)；
   - **工艺/关键变量 (`gy`)**：基于 PLC 低频测点，默认周期 **50ms** (`gyIntervalMs = 50`)；
   - **智能调控 (`control`)**：默认周期 **1000ms** (`controlIntervalMs = 1000`)，可通过 `includeControl` 开关控制；
   - 三轨在后端采用独立虚拟线程（`algo-loop-jx`、`algo-loop-gy`、`algo-loop-control`）调度运行，微秒时间轴平滑演进。

5. **主系统 SSE 实时流校验规范 (wd-process 18880)**：
   - **PLC 实时点值流 (`GET /api/v1/stream/points`)**：参数 `clientId`、`componentId`、`ids`，事件：`CONNECTED`、`POINT_VALUES`；
   - **高频波形流 (`GET /api/v1/stream/hf/points`)**：参数 `clientId`、`ids`（必填，1～6 个不重复同频 DAQ 测点 ID；`≤10kHz` 最多 6 个，`>10kHz` 如 200kHz 超高频仅限 1 个），事件：`CONNECTED`、`RAW_DATA`；
   - **算法特征流 (`GET /api/v1/stream/features`)**：参数 `clientId`、`componentId`、`ids`、`sourceType`（`daq`/`plc`），事件：`CONNECTED`、`FEATURE_VALUES`；
   - **全厂总览快照 (`GET /api/v1/stream/overview`)**：参数 `clientId`，事件：`CONNECTED`、`OVERVIEW_SNAPSHOT`。

| Method | 路径 | 请求 / 响应 |
|---|---|---|
| POST | `/api/v1/algorithms/load` | platform(PlatformReq)、devicesPath、componentsPath、featuresPath → Catalog（含 `subsystemCode`/`type`/`subsystemPlcPoints`） |
| GET | `/api/v1/simulations/batches` | 最近实际已确认原始包的摘要、算法发布回执 |
| POST | `/api/v1/algorithms/preview` | batchId、plan → 1128 格式算法 Packet 数组；不发布 |
| POST | `/api/v1/algorithms/send` | batchId、plan → 原始来源包摘要；异步提交一次算法任务 |
| POST | `/api/v1/algorithms/push-all` | producerCode、mode(`all`/`jx`/`gy`/`control`/`device`/`subsystem`/`single`/`selected`)、deviceCode、subsystemCode、groupKey、groupKeys、scenario、healthState、faultAlarmFlag、jxScore、dqScore、gyScore、addNoise、includeCorrelation、includeImportance、control、faults → PushAllReceipt |
| POST | `/api/v1/algorithms/preview-all` | 同 push-all 参数 → 预览生成的 1128 Packet 数组，不发布 |
| POST | `/api/v1/algorithms/loop/start` | 同 push-all 参数 + `jxIntervalMs` + `gyIntervalMs` + `controlIntervalMs` + `includeControl` → 启动持续推送 |
| POST | `/api/v1/algorithms/loop/stop` | 仅 POST，无参数 → 停止算法周期推送 |
| GET | `/api/v1/algorithms/loop/status` | 无参数 → LoopStatus |
| POST | `/api/v1/verification/subscribe` | platform、channel(`points`/`hf/points`/`features`/`overview`)、componentId?、sourceType?、ids?、clientId → text/event-stream |
| POST | `/api/v1/verification/packet` | platform、pointId、ts → PHM 单测点原始包 |
| POST | `/api/v1/packets/inspect` | kind(`auto`/`jx`/`gy`/`control`/`raw_daq`/`raw_plc`/`custom`)、topic?、producerCode?、collectorCode?、topicTemplate?、rewriteTimestamp、fileName?、catalogId?、payload → 解析预览（不发送） |
| POST | `/api/v1/packets/publish` | 同 `/api/v1/packets/inspect` → 经当前 MQTT 连接按 QoS 1 / `retain=false` 发送并返回回执 |
| POST | `/api/v1/packets/loop/start` | 同 `/api/v1/packets/inspect` + `taskId` + `intervalMs`(50～60000, 默认1000) + `jitterPct`(0～50, 默认2.0) + `maxCount`(可空/0持续) → 启动或替换指定 `taskId` 的持续微调发送任务并返回 `CustomPacketLoopStatus` |
| POST | `/api/v1/packets/loop/stop` | `{ taskId }` → 停止指定 `taskId` 的持续微调发送任务并返回 `CustomPacketLoopStatus` |
| POST | `/api/v1/packets/loops/stop-all` | 无参数 → 一次性停止所有正在运行的 JSON 基准持续微调任务并返回 `CustomPacketLoopsStatus` |
| POST | `/api/v1/packets/loop/remove` | `{ taskId }` → 移除指定非运行中的 JSON 基准任务并返回 `CustomPacketLoopsStatus` |
| POST | `/api/v1/packets/loops/clear-idle` | 无参数 → 批量清理全部已停止的 JSON 基准任务并返回 `CustomPacketLoopsStatus` |
| GET | `/api/v1/packets/loops/status` | 可选查询参数 `?includePayload=false\|true`（默认 `false`，轻量 1s 轮询省略 `lastPayload`）→ 返回全部多文件任务池运行状态 `CustomPacketLoopsStatus`（`{ runningCount, tasks }`） |
| GET | `/api/v1/packets/loop/status` | 必填查询参数 `?taskId=<id>` → 返回指定任务的完整 `CustomPacketLoopStatus`（含 `lastPayload`），供检视器“最新微调报文”按需拉取 |

### 多文件 JSON 基准回放与微调契约 (`/api/v1/packets/inspect`, `/api/v1/packets/publish`, `/api/v1/packets/loop*`)

用于在 Tab 2「JSON 基准回放与微调（多文件任务池）」模式中批量导入本地 `.json` 文件（例如 `wd-process/inputs/1128/` 下的真实板卡/工艺/调控示例）或粘贴 JSON 报文，与「合成算法模拟」通过顶部统一运行态总线及智能 Topic 冲突检测安全共存：

- **单次请求体**（`inspect` / `publish`）：`{ kind, topic, producerCode, collectorCode, topicTemplate, rewriteTimestamp, fileName, catalogId?, payload }`，其中 `payload` 为解析后的 JSON 对象；`kind="auto"` 时自动识别 `jx` / `gy` / `control` / `raw_daq` / `raw_plc` / `custom`；传入已加载的 `catalogId` 可启用在线字典校验。前端多文件任务池默认使用 `producerCode = "JSON_REPLAY"` 以避免与合成引擎默认生产者冲突。
- **单次响应 `data`**：`{ detectedKind, topic, bytes, maxBytes, timestampUs, rewrittenTimestamp, subsystems, componentCount, featureGroupCount, warnings, payload, status? }`。
- **多任务持续微调启动请求体**（`loop/start`）：在单次请求体基础上附加 `taskId`（前端生成的稳定任务标识）、`intervalMs`（int，默认 `1000`，范围 `50..60000`；前端按识别类型默认 `gy=500ms`、其余 `1000ms`）、`jitterPct`（number，默认 `2.0`，范围 `0..50`）、`maxCount`（int 或 `null`，`0` 或留空表示持续发送直至手动停止）。
- **单任务状态（`CustomPacketLoopStatus`）**：`{ taskId, running, detectedKind, topic, fileName, intervalMs, jitterPct, maxCount, sentCount, failedCount, lastSentAt, lastTimestampUs, lastBytes, lastError, lastPayload }`。
- **任务池聚合状态与轻量轮询（`CustomPacketLoopsStatus`）**：`GET /api/v1/packets/loops/status?includePayload=false`（默认）仅返回任务计数与元数据，避免每秒传输大体积报文；当用户查看某任务的“最新微调发送报文”页签时，再按需调用 `GET /api/v1/packets/loop/status?taskId=<id>` 拉取含 `lastPayload` 的完整详情并在 `lastTimestampUs` 变化时保留滚动位置刷新。页面刷新初始化时自动拉取状态恢复已在后端运行的任务。
- **冲突检测与原包结构保留原则**：
  - 前端自动比对正在运行/已选 JSON 任务之间以及与运行中合成三轨引擎（`process/v1/algorithm/{producerCode}/{jx|gy|control}/result/up`）的目标 Topic；若发生重叠，顶部弹出琥珀色冲突预警，支持一键停止合成引擎或将未运行冲突任务切换至 `JSON_REPLAY`；
  - 勾选 `rewriteTimestamp` 时，仅将报文内微秒级 `timestamp` / `ts` / `timestamps` 刷新为当前时刻，**不补齐、不删改原包结构与字段**；
  - 持续微调发送以导入的原始 JSON 为固定基准（避免随机游走漂移），在 `±jitterPct%` 范围内对连续数值特征（如 `*_feature`、`values`、`ctrl_para_present` 等）及有界评分（如 `jx_score`、`dq_score`、`gy_score`，钳位在 `0..100`）施加细微扰动，并保持结构字段、整数/状态枚举（如 `health_state`、`fault_alarm_flag`、`ctrl_para_state`、`data_len`、`tsMode`、`interval`）以及相关性矩阵对角线/对称约束语义不被破坏；
  - 对于部分子集报文（例如仅含 `CNFS` 子系统的 1128 板卡样例，或 `H206..H212` 未包含 `voltage_feature` 的局部报文），`warnings` 仅返回非阻塞提示，不影响正常预览与发送；
  - 算法类报文（`jx`/`gy`/`control`）校验 `producerCode != "PLATFORM"` 且载荷不超过 1 MiB；原始遥测报文（`raw_daq`/`raw_plc`）载荷上限 16 MiB。

RunReq 新增可空 `algorithm(Plan)`，原客户端可省略。Plan 字段为 `catalogId`、`groupKey`、`producerCode`、`delayMs`(0～60000)、`sendFeature`、`sendDiag`、`healthState`、`faultAlarmFlag`、`rules`、`score`、`dqScore`、`includeCorrelation`、`includeImportance`、`dataLen`。服务持有最多 8 份平台目录快照，catalogId 不可持久使用；服务重启后须重新加载。
BatchInfo 状态为 raw-confirmed/pending/confirmed/cancelled/error；featurePublished/diagPublished 表示对应算法收到 Broker 确认。

SSE中转保留源具名事件及data，不转换微秒业务时间。客户端订阅参数使用PHM现有规范；中转本地错误事件名为RELAY_ERROR，data为message对象。设备状态快照仍无唯一来源ts，验证页不以时间接近推断诊断来源。原始与特征的关联摘要按精确微秒ts匹配；同ts来自多个来源时仅表示当前观察到的同身份值，来源回查需结合pointId。
