# FieldLab — 采集模拟工作台

独立运行的 PLC / DAQ MQTT 模拟工具。通过 HTTP 读取目标项目的采集器与测点，在网页中选择资产、配置模拟信号，并通过普通 MQTT TCP/TLS 发送。PHM 是首个接入协议。

## 启动

需要 Java 21；源码首次构建另需 Maven 3.9+。无需数据库、Node.js 或前端构建环境。

```sh
mvn clean package
java -jar target/telemetry-simulator-1.0.0.jar
```

打开 http://127.0.0.1:19090 。macOS/Linux 可运行 `./start.sh`，Windows 运行 `start.cmd`。启动脚本仅在 JAR 不存在时构建；修改源码后应重新执行 `mvn package`。

更换端口：`java -jar target/telemetry-simulator-1.0.0.jar --server.port=19100`。

发布时可以只携带 JAR 和 Java 21 运行环境。工具默认仅监听回环地址，面向单人在本机浏览器使用。一个服务进程只有一套 MQTT 运行状态，多标签页共享；关闭页面不会停止后台发送，退出前应点击“停止全部”或关闭 Java 进程。

## 使用流程

1. PHM 本地开发点击“PHM 本地预设”，默认平台地址为 `http://127.0.0.1:18880`（对应 PHM application.yml），无需 Token；远程平台在“项目设置”中填写实际地址。MQTT 地址和认证独立填写，预设保留当前 MQTT 设置。
2. 点击“读取 / 刷新”。默认接口直接适配 PHM，无需修改业务平台。
3. 勾选参与发送的采集器，点击采集器查看测点。测点可以独立启用，设置固定值、正弦及噪声、范围噪声、慢波动、周期切换、累计计数。
4. 默认使用平台采集器 code；需要改变 Topic 时填写“发送采集器 code”。目标平台必须已将所选测点绑定到这个 code。工具不会创建或修改平台资产。
5. 设置采样参数，生成预览。图中显示首个已选测点前 1000 点，JSON 摘要每行显示前 6 点；可下载完整 JSON。
6. 连接 MQTT，发送一包、运行单台或启动已选采集器。发送包数为 0 时持续运行。批量操作跳过已经运行的采集器。
7. 观察 Broker 确认、数据量和日志，再到目标平台验证存储、波形、趋势及 SSE。

Token 与 MQTT 密码只保留在当前页面内存，刷新页面后需重新填写；MQTT 客户端连接期间保留建立连接所需认证信息。普通配置与资产缓存保存到浏览器 localStorage，支持 JSON 导入/导出。导入会追加项目而非覆盖已有配置。缓存离线可用，不会自动更新，界面显示读取时间。页面将“缓存 / 示例缓存”“本次已读取”“读取失败”分别标识；缓存不代表平台接口连通。旧版保存的8080或测试19091地址不会被静默覆盖，使用PHM本地预设并保存后重新读取。不同浏览器或端口的配置不共享。

运行时锁定该采集器的参数；切换项目、修改连接或刷新资产前需停止全部采集器。切换项目会断开当前 MQTT。运行统计和日志属于当前连接会话，断开连接后清空，可提前导出日志。刷新资产时按采集器 code + 测点 code 保留模拟参数，类型变化会重置对应采集器参数，新增/移除项会提示。

## 时间与发送约束

- PHM 业务时间统一微秒，采样间隔也是微秒；界面发送周期使用毫秒，明确换算。
- DAQ 连续采集要求单包采样跨度不超过上报周期：`每包点数 × intervalUs <= publishMs × 1000`。生产连续满速率基准为等间隔完全对齐（如 10,000点/1000ms 或 200,000点/1000ms），开发调测阶段允许用户自主配置单包采样点数（如 10kHz 缩至 10点/包，200kHz 缩至 200点/包）以大幅降低测试流量。显式发送末点 `ts`、`tsMode=-1`、`interval`，在线正常调度时包间时间轴连续。
- PLC 显式发送严格递增的 `timestamps`，同时使用首点作为包级 `ts`；不发送 `interval/tsMode`。全厂 410 个 PLC 测点已统一归并至单采集器 `PLC_MAIN`（全厂共 9 路采集流：8 DAQ + 1 `PLC_MAIN`，合计 507 测点）。默认每 50ms 上报 1 次（20Hz），开发调测支持配置低频上报（如每秒 2 次：publishMs=500ms 或 2点/包）。可设置间隔抖动，最大批次跨度必须小于上报周期。首批与重连首批时间轴不超前于生成时刻。
- 停止/重启会建立新的采样窗口；重连或明显落后时跳过积压时段，不追发无限历史数据。跳过时段会形成明确时间缺口。
- MQTT 固定 QoS 1、retain=false。连接掉线时等待客户端自动重连；发布已提交但未收到确认时停止该采集器，避免工具自行重复重试整包。MQTT QoS 1 本身仍允许重复投递，目标平台须按其契约处理。
- DAQ 每包 1～64 个测点、PLC 支持 `PLC_MAIN` 全量 410+ 测点；每通道 1～200000 点，总计不超过 10,000,000（1000 万）个数值，编码后最多 16MB（算法报文上限 1 MiB）；同时最多运行 100 台采集器。这是输入上限，不代表在任意机器上的吞吐保证。
- Broker 确认只表示 MQTT 确认。工具不伪造平台落库成功、算法结果或健康状态。

## 接入其他项目

见 [接入契约](docs/INTEGRATION.md)。可以映射现有 HTTP 响应字段及采集器类型，支持完整测点列表或按采集器查询。接口需返回全部数据，当前不自动翻页。

第一版提供 PHM JSON 编码和可配置 Topic。其他项目若采用不同 JSON 结构、二进制协议或其他时间单位，需要扩展编码器；仅增加资产接口不会自动兼容不同发送协议。当前认证支持 Bearer Token；MQTT 支持用户名/密码及系统信任证书的 TLS，不含自签证书导入和双向证书配置。

## 自测

```sh
mvn test
node --check src/main/resources/static/app.js && node --check src/main/resources/static/experiments.js
```

测试使用随机回环端口启动 HTTP fixture 和 MQTT 测试端，验证真实 CONNECT/PUBLISH/PUBACK 字节交互。测试不是生产 EMQX 集成验证。

无需真实平台即可试用：

```sh
python3 scripts/dev_peer.py
```

将工作台平台地址设为 `http://127.0.0.1:19091`、MQTT 设为 `127.0.0.1:19092`，点击读取并连接。此脚本是本机测试端，只返回固定资产并确认收到报文，不存储、不转发、不计算报警。若端口被占用，应先更换脚本中的测试端口。也可直接使用“体验示例配置”仅体验编辑和预览。

## 代码结构

```text
src/main/java/com/boomy/simulator/
  controller/     HTTP 参数校验与统一返回
  manager/        平台读取、报文生成、MQTT 运行编排
  model/          Record 请求/响应模型
src/main/resources/static/   原生 HTML/CSS/JavaScript 工作台
src/test/                    协议、时间、网络与接口测试
scripts/dev_peer.py          仅本机的开发测试端
```

当前不包含跨采集器同步算法来源、二进制协议、平台自动建表或资产写入。开发交接与实际验证记录位于 `reviews/`。


## 算法仿真与 SSE 验证

工作台有“01 采集推流 / 02 算法仿真 / 03 SSE 实时接收核验”三个页签，算法通道全面使用 **1128 新版报文协议**（详见 [接入契约](docs/INTEGRATION.md)）：

1. **算法字典（86 组 · 9 工艺子系统 · 765 特征 · 128 条 PLC 输入绑定）**：离线基线已包含 9 个子系统（`CNFS`/`OAFS`/`RSFS`/`ACFS`/`WSFS`/`FILT`/`FTGT`/`CAS`/`NPCS`）及特征物理类别（板卡 `vib`/`current`/`voltage`/`ae`/`pressure`/`noise`/`temp`，PLC 统一 `process`；六台戽斗 `gy_feature` 为勺轮流量偏差/驱动转速/转速偏差率，F323 编码已对齐 `F323_VIB_RMS`），也可点击“同步主系统字典 (18880)”实时拉取（缺省 `seq` 时按基线精确回填组内位置）。
2. **三通道算法推送与持续循环**（`producerCode` 禁止为 `"PLATFORM"`，单包上限 1 MiB，线协议不含 `*_code_lst`）：
   - `jx`（状态表征）：按物理类别输出 `vib_feature`/`current_feature`/`voltage_feature`/`noise_feature`/`ae_feature`/`pressure_feature`/`temp_feature`、`jx_score`、`dq_score`、`health_state`、`fault_alarm_flag`、`data_len` 及可选相关性矩阵（`correlate_v2v`、`top10_v2v`、`correlate_v2v_name_lst`）；
   - `gy`（关键控制参数）：输出 `gy_feature`、`gy_score` 及子系统级 `feature_importance`（PLC 测点贡献度），严禁携带 `health_state` / `fault_alarm_flag`；
   - `control`（智能调控）：输出 `process_ctrl.FTGT_process`（4 个焙烧炉调控设定点当前值、建议上下限、状态码及优化收敛曲线 `ctrl_para_template_sample_weight`）。
3. **双模式 Tab 2 与多文件 JSON 基准回放任务池**：Tab 2 顶部常驻**统一运行态总线横幅**（并行展示“合成三轨引擎”与“JSON 基准回放池”的实时运行状态，并提供单引擎快停与“一键停止全部算法发送”按钮），以及**智能 Topic 冲突预警**（自动检测合成引擎与 JSON 任务之间、或多个 JSON 任务之间的 MQTT Topic 重叠并提供一键隔离或停机）。通过分段标签页在**合成算法模拟（86组全量 / 故障注入）**与**JSON 基准回放与微调（多文件任务池）**间无中断切换：
   - 支持一次选择或拖拽多个本地 `.json` 文件（如 `wd-process/inputs/1128/` 下的 `jx`/`gy`/`control` 真实样例）、新建空白粘贴任务或一键**“载入 1128 样例包”**（直接从内置预览引擎生成 `jx`/`gy`/`control` 三类回放任务），自动调用 `POST /api/v1/packets/inspect` 识别类型、解析 Topic、默认分配 `producerCode=JSON_REPLAY`（与合成引擎隔离）与按类型智能间隔（`jx`/`control`/`raw_*` 1000ms，`gy` 500ms），并保留局部报文非阻塞提示；
   - 支持按任务独立或批量**单次发送**、**启动/停止基准微调持续发送**（`POST /api/v1/packets/loop/start`、`POST /api/v1/packets/loop/stop`、`POST /api/v1/packets/loops/stop-all`、`GET /api/v1/packets/loops/status?includePayload=false`、`GET /api/v1/packets/loop/status?taskId=`），支持任务复制、基准 JSON 实时语法状态提示 + `Cmd/Ctrl+Enter` 快捷应用校验、格式化/下载/未保存提醒，以及轻量轮询下按需拉取并保留滚动位置刷新最新微调报文；全局顶部“全部停止”与运行警示横幅同步覆盖 JSON 回放池。
4. **Tab 1 原始包联动与工作台效率**：支持测点关键字/数据类型/启用状态快速过滤、`PLC_MAIN` 410 点就地切换不重建列表、测点波形调谐 200ms 实时联动右侧示波器、底部监控台折叠态错误计数徽标与日志过滤、以及一键跳转 Tab 3 SSE 核验；工作台自动持久化当前页签/视图状态（不含敏感凭据），支持 `Alt+1/2/3` 切页、`/` 聚焦搜索、`Esc` 清空搜索；原始包联动算法同样统一输出 1128 子系统对象结构，保留来源原始包的微秒 `ts` 作为 `timestamp`。
5. **Tab 3 SSE 实时核验**：支持 `/api/v1/stream/points`（PLC `POINT_VALUES`）、`/api/v1/stream/hf/points`（高频板卡 `RAW_DATA`，同频限流：`≤10kHz` 最多 6 个、`>10kHz` 如 200kHz 仅限 1 个）、`/api/v1/stream/features`（`FEATURE_VALUES`）与 `/api/v1/stream/overview`（`OVERVIEW_SNAPSHOT`）四条通道，单图表模式自动铺满视口，支持 Bearer Token、自动重连、动态追加新到达测点/特征 ID 与原始帧日志暂停/继续。

SSE经本地服务中转，支持同一平台Bearer认证，使用POST+fetch流接收具名事件；Token不写URL。前端可关闭自动重连；默认断线3秒后重连并保留筛选，重连不回放历史实时数据。切换项目或平台配置会关闭旧订阅、清空接收视图。清空视图仅影响本地观察，不修改平台数据。

内存边界：来源原始包最多32包且总编码字节不超过32MB，先到上限先淘汰；同时最多4个算法延迟/发布任务，超出显示错误而非无限排队；同时最多8个SSE中转连接，单帧至多8MiB。接收端保存最近100条事件摘要、40个时间关联摘要及最近完整事件，波形显示前1000点。断开MQTT或服务重启会清空来源缓存和发送回执；导出的配置不含这些实际包。

当前算法组的全部平台来源测点必须包含在同一个实际采集器包内；跨采集器、缺失来源绑定或测点未选中会阻止联动。停止采集器会取消其待发算法；“停止全部”也取消手工补发的待执行任务。有限原始包发完后，状态可能短暂显示“等待算法完成”。已提交至Broker的部分无法撤回。较旧或相同ts的diag可能被PHM忽略，不应通过修改来源ts规避。

SSE连通仅表示连接建立，Broker确认仅表示MQTT确认；接收页的实收、算法页的发布回执、来源回查是三份独立证据。已有待处理故障/报警可能仍在清单内，不等同当前healthState异常。
