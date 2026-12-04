# FieldLab 首版交接

日期：2026-10-17。此文件记录开发交接，不作为接口规范。

## 目标与范围

独立网页采集模拟工具，从平台读取采集器/测点，选择 PLC/DAQ 并向指定 MQTT Broker 发送原始采集数据。首个接入项目为 PHM，其他项目通过 HTTP 字段映射接入资产，Topic 可配置；不同报文编码须显式扩展。

## 代码基线

- 独立目录 `/Users/pandahi/IdeaProjects/boomy/telemetry-simulator`，独立 Git 仓库，分支 `codex/initial-workbench`。
- 新仓库尚无提交，没有远程仓库；当前源码为本次新建工作区。
- 参考 PHM 基线 `3dbdafc0778ba930a1324f0c87bf6627f5afa43a` 的 MQTT 规范、DefRawProtocolAdapter 与现有资产接口。PHM 工作区未修改。
- 本次最终 JAR SHA-256：`3b7a900c749253e77d09e9c2bbeca174b13d7eb8cdfbd33f5940200f14c08d40`。

## 实际实现与原因

- Java 21 + Spring Boot 单体，静态 HTML/CSS/JS，单 JAR 运行。由本地后端连接 TCP MQTT，避免要求现场 Broker 开启 WebSocket。
- 多项目配置、Bearer 认证、JSON Pointer 字段映射、完整列表/按采集器加载测点、配置缓存及 JSON 导入导出。
- 采集器搜索、类型筛选、勾选、发送 code 覆盖、测点勾选、六类信号、复制规则、采样参数、波形与 JSON 预览及完整包下载。
- 独立虚拟线程调度，单次/持续/有限包数发送，单台/批量停止，整体校验后启动、运行锁定配置、连接会话统计、200条有界日志。
- DAQ 连续时间轴；PLC 明确微秒时间轴、采样抖动、最大批次跨度校验；暂停后跳过积压。MQTT QoS1 retain=false。
- 系统信任证书 TLS、连接断开自动重连；发布未确认时停止该任务，避免应用自行重复发送不确定结果。
- Token/密码保留当前页面内存，不保存至 localStorage 或导出配置。默认回环绑定与同源写校验。

## 接口、数据、配置兼容影响

- 不改变 PHM API、数据库、MQTT 协议和配置，不写入平台资产。
- 支持 PHM 原始 JSON 格式；DAQ 显式 tsMode/interval，PLC 使用首点包身份 ts 与完整 timestamps，业务时间单位微秒。
- 一般监控时间/日志/loadedAt 为毫秒。Topic code 覆盖不会改变所选测点归属，使用者需要在目标平台确保一致。
- 浏览器 localStorage 配置版本为1；不同浏览器/端口各自保存。刷新浏览器不停止本地发送；服务退出停止发送，运行不跨服务重启恢复。
- 本地服务为单人单运行环境，多浏览器标签共享服务状态；不作为多人远程服务部署。

## 规范与使用文档

- README.md：运行、操作、约束、测试、现有边界。
- docs/INTEGRATION.md：平台接口字段映射、时间/发送契约、本地HTTP接口。
- AGENTS.md：独立项目后续开发约束。
- start.sh / start.cmd：启动脚本；首次源码构建需 Maven，现有 JAR 仅需 Java21。
- scripts/dev_peer.py：仅本机的 HTTP 资产 fixture 与 MQTT ACK 测试端，不是生产 Broker。

## 实际验证

在最终项目目录执行：

```sh
PHM_BASE_URL=http://127.0.0.1:18880 mvn -o -q package
node --check src/main/resources/static/app.js
java -jar target/telemetry-simulator-1.0.0.jar
```

- Maven 构建与打包成功；15项测试，0失败、0错误、0跳过。
- 测试覆盖 DAQ 包间时间连续、PLC 显式递增时间轴、非法参数与重复测点、HTTP字段映射及按采集器查询、真实 TCP MQTT CONNECT/PUBLISH/PUBACK、有限包数、批量启动原子校验、停止后不再发送、连接切换保护、断线重连、HTTP输入校验、跨源写入拒绝和统一返回。
- 网页手动验证：加载示例、DAQ预览、项目连接设置、从本机HTTP测试端加载2台采集器3个测点、PLC三点带抖动预览、两台批量发送各2包，Broker确认4包，失败0，自动停止，运行期间参数及环境切换锁定。
- 截图 `browser-verification.png` 为这次网页联调的真实确认结果；其 Broker 为测试端19092，不是现场平台。
- 最终 JAR 从最终目录启动成功；`/`、`/app.js`、`/style.css`、`/api/v1/simulations/status` 实际 HTTP200，初始 connected=false、runs=[]。
- 受限环境初次网络测试因无法绑定端口失败，允许本机网络测试后重新执行全部通过。首次选择的测试MQTT端口已被占用，改用19092，未操作已有占用进程。
- 本次修复已重启用户正在使用的模拟工具，保持19090端口可用；无模拟任务运行，未连接MQTT或发送数据。

## 未验证与审查重点

- 已读取用户实际 PHM 的采集器与测点接口；现场 EMQX、QuestDB或SSE整链路未验证。不能把测试端ACK解释为平台入库成功。
- TLS实际证书连接、Windows启动脚本、长时间高负载未实测；macOS Java21已实测。
- 当前无 feature/diag 算法模拟、HTTP自动翻页、非PHM报文编码、mTLS/自签证书配置、平台入库自动核验。
- 配置导入导出与日志导出已有实现，未进行浏览器文件往返自动化验证；接口与字段映射须按目标项目实测。
- 重点审查：现场实际资产绑定、DAQ每包数据量/周期、PLC采样抖动、QoS1重复投递与接收端去重、断线后的明确时间缺口。

## PHM asset connection correction (2026-10-17)

- Root cause: initial default HTTP port was 8080 instead of PHM application.yml's 18880; browser active project still referenced development fixture port 19091 and cached assets.
- Corrected default to http://127.0.0.1:18880 and added a PHM local preset. Existing custom profiles are preserved; the active browser profile was explicitly changed to PHM local development through the UI.
- Cache, offline demo, fresh successful read and failed read are distinct UI states. Asset source is saved with the cache. Broker address now shows the actual connected endpoint when connected.
- Network errors identify the requested endpoint and suggest checking service/IP/port; HTTP401/403/404 and non-JSON responses have specific hints. Tokens and query strings are not echoed.
- Current PHM source and real service both confirm GET /api/v1/collectors/list and GET /api/v1/points/list with Result.data arrays. No PHM code/config/database changes were needed.
- Final build: 15 tests passed, zero failures/errors/skips with PHM_BASE_URL set; without that variable the live PHM test is skipped. Added regression tests for refused connections, HTML, HTTP401/404, plus an opt-in real PHM asset read.
- Real PHM results: 3 collectors, 46 points. Browser verified the same counts at 18880; current profile is PHM local development. See phm-assets-connected.png. No simulation data was sent in this correction.
- Source repository remains uncommitted. README and docs/INTEGRATION.md now document PHM's actual default port and the preset/cache distinction.

## 当前交接：SSE 可视化与平台算法联动（2026-10-17）

本节是当前实现和验证边界，取代早期“无算法模拟、未验证真实SSE”的范围说明。

### 目标与实际变更

- 独立工具新增算法联动、SSE接收验证页签，PHM代码与配置未修改，也未重启用户的PHM实例。
- 从PHM devices/list、components/list、features/list及采集器/测点接口读取特征配置，实测3台设备、7个算法组、23个特征。id/code/name/seq/unit和关联测点以平台为准。
- 模拟规则支持手动值、关联单测点RMS/绝对峰值。健康与故障标识显式配置。规则随项目导出保存，联动开关不自动恢复，服务重启后须重读平台特征目录。
- 原始包收到Broker确认后保存有界来源缓存；算法独立延迟发送，feature/diag原样继承该包微秒ts，不用预览包或当前时间替代。支持逐包联动及选择已发包补发。
- 来源缓存最多32包/32MB，算法并发至多4个。一个来源包接收一个算法组的一次发送任务，不盲目重复未知结果。停止取消待发算法；有限包数完成时允许等待算法结束。
- SSE经本地后端中转，支持Bearer、具名事件、设备/采集器、事件/ID筛选、重连和断开。展示实际波形、特征卡片/趋势、健康与运维数量、精确ts关联及来源回查。普通快照时间保持毫秒。

### 兼容、文档与基线

- RunReq新增可空algorithm；旧原始客户端可省略。Status新增pendingAlgorithms，RunStatus增加finishing。新增algorithms/load、preview、send、simulations/batches、verification/subscribe、verification/packet接口。
- PHM原有HTTP/SSE/MQTT契约不变。当前要求算法组全部来源在同一采集器原始包内；跨采集器、无来源、缺测点、seq不连续均拒绝。
- README与docs/INTEGRATION.md已同步操作流程、字段映射、API、时间语义和容量边界。
- 独立仓库仍无提交和远程；参考PHM基线保持前文记录。构建在/private/tmp/fieldlab-sse-algo完成，再复制源码和JAR到正式独立目录并比较SHA完全一致。
- 最终JAR SHA256：c741728b2e6b56aa90f95432b47e6cc9edc68138223dc9b5ba35c7896c7436cd。

### 本次实际验证

正式目录可复现：

```sh
PHM_BASE_URL=http://127.0.0.1:18880 mvn -o -q package
node --check src/main/resources/static/app.js
node --check src/main/resources/static/experiments.js
java -jar target/telemetry-simulator-1.0.0.jar
```

- 22项测试，0失败/错误/跳过。包含原15项及4项算法、3项SSE/回查新增测试，覆盖平台seq重排、完整来源校验、原始/特征/诊断同ts、手动预览不发布、重复发送拒绝、延迟取消、Bearer与具名SSE转发、回查参数不换算。真实PHM资产测试也通过。
- 临时19100先验证1包完整联动；正式19090再验证3包有限联动。均使用现有DAQ_RACK_01与CD_MOTOR_1配置，healthState=0、faultAlarmFlag=0，没有创建资产或故障诊断记录。测试产生原始/特征数据，并更新该算法最新健康诊断时间。
- 正式页实收3个RAW_DATA、3个ALGO_FEATURE、4个STATUS_DASHBOARD（含建连首帧）。最后ts=1792229228754000，来源回查10000点，特征历史同ts的RMS=12.727922061357855。既有待处理记录仍保留，不归因为本次测试。
- fieldlab-final-e2e-result.json、fieldlab-final-wave.png、fieldlab-final-correlation.png是正式验证证据；fieldlab-e2e-result.json及不含final的截图为此前临时端口验证。
- 正式19090服务保留运行，发送任务全结束，SSE页面保留订阅和结果。临时19100服务与页面关闭。原有浏览器模拟参数保留，未自动恢复持续发送。

### 剩余与审查重点

- 跨采集器同步、多算法组共用同一来源包、非PHM报文编码未实现。RMS/峰值仅是单测点统计模拟，不是实际算法实现。
- 真实链路只验证健康diag，高等级故障生成/恢复未在用户库实测；取消、重复等异常分支在隔离测试验证。
- 长时间负载、实际TLS/mTLS、自签证书、Windows未实测。SSE不支持历史回放，断线缺口需历史接口补查。
- 重点核对目标平台资产/特征绑定、数据规模、较旧diag处理和部分发布回执；不通过改来源ts规避旧诊断校验。

SSE disconnect cleanup: normal async stream closure no longer attempts to serialize a JSON Result into text/event-stream. Invalid subscription requests return explicit application/json HTTP400; regression test added. Final suite: 22 tests passed.

Final cleanup verification: final JAR restarted successfully; status HTTP200 with no jobs/pending algorithms. Invalid SSE target returned HTTP400 application/json. UI reconnected to PHM and retained 3 raw + 3 feature frames; status count became 5 due to the reconnect initial snapshot. MQTT is disconnected after the final service restart. Raw source cache/catalog IDs were reset, so reload platform feature configuration before the next linked run.

## 2026-12-05 wd-process 1117/1128 字典纠偏、`/hf/points` 高频 SSE 与接入校验同步

- **范围**：针对 `wd-process` 分支 `codex/algorithm-1128`（截至 commit `9f92c24`）的配置字典、高频 SSE 路由收敛及协议适配校验变更，同步升级 `telemetry-simulator`（未改动 `wd-process` 任何文件）。
- **实际修改**：
  1. **离线 86 组 / 765 特征字典同步 (`baseline_algorithms.json`)**：版本升级至 `1128-v4`；`FTGT/F323` `seq=1` 修正为 `F323_VIB_RMS`（`id=20283`）；六台戽斗 `H202..H212` `gy_feature` 移除 `H2xx_CUR`，调整为 `[H2xx_FLW_DEV, H2xx_SPD, H2xx_SPD_DEV_RATE]`（`seq=0..2`，新增 `20277..20282` 与 4 测点显式绑定，全量 PLC 绑定恢复为 128 条）；104 项 PLC 特征 `type` 统一为 `process`。
  2. **在线字典同步与模拟值规则 (`AlgorithmManager`)**：平台 `/api/v1/features/list` 不返回 `seq` 时按 `(device, component, sourceType, featureCode)` 查找基线 `seq` 并按 DAQ 物理分组/`gy` 分桶递增，避免新 ID（`20263..20283`）排在老 ID 之后打乱位置；`generateFeatureValue` 为 `DEV_RATE`/`_DEV` 提供合理小值域，防止 `H2xx_SPD_DEV_RATE` 误匹配转速 `960.0`。
  3. **高频 SSE 收口 (`/api/v1/stream/hf/points`)**：`VerificationManager` 与前端 Tab 3（`index.html`、`experiments.js`）统一切换至 `/api/v1/stream/hf/points`，严格仅接受 `points` / `hf/points` / `features` / `overview` 四条通道并校验 ID 不重复，前端按点频率预检同频约束与 `>10kHz`（200kHz）限 1 点 / `≤10kHz` 限 6 点。资源缓存版本号升级至 `v=3.6.0`。
  4. **1128 JSON 导入与校验加固 (`PacketImportManager`)**：`jx` 补齐相关性矩阵对角线 `1.0`、对称性与 `top10_v2v` 一致性（容差 `1e-4`）校验，并容错未触发相关性时 `correlate_v2v_name_lst` 缺失/`null`；`gy` 校验 `CALCINER` 等无评分目标部件仅允许 `gy_score: null`/省略并补充长度告警、`feature_importance` 缺少 `timestamp` 时要求子系统内存在部件时间戳；`control` 显式允许 `ctrl_para_template_sample_weight: null`。
- **实际验证**：运行 `node --check src/main/resources/static/app.js`、`node --check src/main/resources/static/experiments.js`、`mvn test` 与 `mvn package -DskipTests` 全部通过；核对 `wd-process` Git 工作区保持完全干净无修改。
- **已知边界**：实机 EMQX 与 `wd-process` 18880 进程未在本轮单独拉起联调，SSE 同频与 1128 报文回归均通过本地 Mock HTTP/Broker 测试验证。
