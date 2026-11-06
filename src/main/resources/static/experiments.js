'use strict';
(() => {
  let catalog = null, currentProfile = '', sseController = null, sseEnabled = false, sseVersion = 0, lastRaw = null;
  let frameCounts = { RAW_DATA: 0, ALGO_FEATURE: 0, STATUS_DASHBOARD: 0, FEATURE_VALUE: 0, PERFORMANCE_VALUE: 0, POINT_VALUE: 0 };
  let featureTrends = new Map();
  let currentView = 'collectorPage';
  let matrixFilter = 'all'; // 'all', 'mechanical', 'process'
  let currentScenario = 'normal';

  const healthNames = ['0 · 正常', '1 · 关注', '2 · 预警', '3 · 报警'];
  const platform = () => ({ ...project.platform, bearerToken: secret().bearerToken });
  function profileKey() { return project.id + '|' + platformSignature(); }

  function syncProject() {
    if (currentProfile !== profileKey()) {
      disconnectSse();
      catalog = null;
      currentProfile = profileKey();
      clearReception();
      loadAlgorithmBaseline();
    }
    renderTargets();
  }

  function renderTargets() {
    const el = $('sseTarget');
    if (!el) return;
    const old = el.value;
    el.innerHTML = [
      ...(catalog?.devices || []).map(d => `<option value="${escapeHtml(d.code)}">系统设备 · ${escapeHtml(d.name || d.code)} (${escapeHtml(d.code)})</option>`),
      ...collectors().map(c => `<option value="${escapeHtml(c.code)}">采集来源 · ${escapeHtml(c.name || c.code)} (${escapeHtml(c.code)})</option>`)
    ].join('') || '<option value="">请先读取资产或算法配置</option>';
    if ([...el.options].some(o => o.value === old)) el.value = old;
  }

  function switchView(view) {
    currentView = view;
    for (const id of ['collectorPage', 'algorithmPage', 'verificationPage']) $(id).hidden = id !== view;
    document.querySelectorAll('[data-view]').forEach(b => b.classList.toggle('active', b.dataset.view === view));
    if (view === 'algorithmPage') {
      if (!catalog) loadAlgorithmBaseline();
      else renderMatrix();
    }
    updateRuntime();
  }
  document.querySelectorAll('[data-view]').forEach(b => b.onclick = () => switchView(b.dataset.view));
  $('sseClient').value = 'fieldlab-' + crypto.randomUUID().slice(0, 8);

  /* 载入生产级 85 组算法字典基准 (39 机械 + 46 工艺，共 764 特征) */
  async function loadAlgorithmBaseline() {
    try {
      const res = await fetch('/baseline_algorithms.json');
      if (!res.ok) throw new Error('baseline_algorithms.json HTTP ' + res.status);
      const data = await res.json();

      const devicesMap = new Map();
      const groups = data.groups.map(g => {
        if (!devicesMap.has(g.deviceCode)) {
          devicesMap.set(g.deviceCode, { id: g.deviceCode, code: g.deviceCode, name: g.deviceName });
        }
        return {
          key: g.key,
          deviceCode: g.deviceCode,
          deviceName: g.deviceName,
          componentCode: g.componentCode,
          componentName: g.componentName,
          algorithmCode: g.algorithmCode,
          sourceType: g.sourceType || (g.type === 'process' ? 'plc' : 'daq'),
          type: g.type,
          features: g.features || []
        };
      });

      catalog = {
        id: 'baseline-algorithms-v2',
        baseUrl: project.platform.baseUrl,
        devices: Array.from(devicesMap.values()),
        groups,
        loadedAt: Date.now()
      };

      initAlgorithmView();
    } catch (e) {
      console.warn('基线算法字典载入跳过:', e);
    }
  }

  function initAlgorithmView() {
    if (!catalog) return;
    $('algoActiveBadge').textContent = `${catalog.groups.length} 组算法字典已就绪 (${catalog.devices.length}大系统)`;

    // 填充按设备推送下拉选框
    const devFilter = $('algoDeviceFilter');
    if (devFilter) {
      devFilter.innerHTML = [
        '<option value="all">全厂所有系统设备 (' + catalog.devices.length + '大系统)</option>',
        ...catalog.devices.map(d => `<option value="${escapeHtml(d.code)}">${escapeHtml(d.name || d.code)} (${escapeHtml(d.code)})</option>`)
      ].join('');
    }

    renderTargets();
    renderMatrix();
  }

  $('loadAlgoBaselineBtn').onclick = () => {
    loadAlgorithmBaseline();
    toast('已重新载入全厂 85 组算法基准字典');
  };

  $('loadCatalog').onclick = () => action(async () => {
    notice('正在从主系统 18880 同步最新算法配置字典…');
    try {
      catalog = await api('/algorithms/load', {
        platform: platform(),
        devicesPath: '/api/v1/devices/list',
        componentsPath: '/api/v1/components/list',
        featuresPath: '/api/v1/features/list'
      });
      initAlgorithmView();
      notice('');
      toast(`🎉 成功同步主系统 ${catalog.devices.length} 系统、${catalog.groups.length} 组算法配置！`);
    } catch (e) {
      notice('');
      toast('主系统字典同步失败: ' + e.message + '，继续保留基准字典', true);
    }
  }, $('loadCatalog'));

  /* 渲染 85 组算法矩阵全景表 */
  function renderMatrix() {
    const tbody = $('algoMatrixTbody');
    if (!tbody || !catalog) return;

    const query = ($('algoSearch')?.value || '').trim().toLowerCase();
    const jxScore = Number($('jxScoreRange').value);
    const gyScore = Number($('gyScoreRange').value);
    const globalHealth = Number($('algorithmHealth').value);

    let list = catalog.groups;

    if (matrixFilter === 'mechanical') {
      list = list.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS'));
    } else if (matrixFilter === 'process') {
      list = list.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS'));
    } else if (matrixFilter && matrixFilter !== 'all') {
      list = list.filter(g => g.deviceCode === matrixFilter);
    }

    if (query) {
      list = list.filter(g =>
        g.deviceCode.toLowerCase().includes(query) ||
        (g.deviceName && g.deviceName.toLowerCase().includes(query)) ||
        (g.componentCode && g.componentCode.toLowerCase().includes(query)) ||
        (g.componentName && g.componentName.toLowerCase().includes(query)) ||
        g.algorithmCode.toLowerCase().includes(query)
      );
    }

    $('algoListCount').textContent = list.length;

    tbody.innerHTML = list.length ? list.map((g, idx) => {
      const isPlc = g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS');
      let score = isPlc ? gyScore : jxScore;
      let health = isPlc ? null : globalHealth;

      // 工况异常高亮 (真实 wd-process 湿法冶炼系统工况)
      let anomalyNote = '';
      if ((currentScenario === 'pump_cavitation' || currentScenario === 'bearing_warn') && (g.deviceCode.includes('FEED') || g.key.includes('P221'))) {
        score = 42.0; health = 2; anomalyNote = '<span style="color:var(--warning); font-size:9px;">[气蚀预警]</span>';
      } else if ((currentScenario === 'vacuum_anomaly' || currentScenario === 'preheater_plug') && (g.deviceCode.includes('FILT') || g.key.includes('V116'))) {
        score = 52.0; anomalyNote = '<span style="color:var(--negative); font-size:9px;">[真空异常]</span>';
      } else if ((currentScenario === 'exhaust_alarm' || currentScenario === 'cooler_alarm') && (g.deviceCode.includes('FTGT') || g.key.includes('W406'))) {
        score = 28.0; health = 3; anomalyNote = '<span style="color:var(--negative); font-size:9px;">[风机报警]</span>';
      }

      return `<tr>
        <td class="mono" style="color:var(--text-faint); font-size:10px;">${idx + 1}</td>
        <td><strong>${escapeHtml(g.deviceName || g.deviceCode)}</strong><br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.deviceCode)}</small></td>
        <td><strong>${escapeHtml(g.componentName || '设备级')}</strong> ${anomalyNote}<br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.componentCode || '—')}</small></td>
        <td><span class="badge-tag ${isPlc ? 'plc' : 'daq'}">${isPlc ? '工艺 GY' : '机械 JX'}</span></td>
        <td class="mono" style="font-size:10px; color:var(--text-muted);">${escapeHtml(g.algorithmCode)}</td>
        <td class="mono" style="font-size:11px;">${g.features.length} 维</td>
        <td class="mono" style="font-weight:700; color:${isPlc ? 'var(--success)' : 'var(--accent)'}; font-size:12px;">${score.toFixed(1)}</td>
        <td>${isPlc
          ? '<span style="color:var(--text-muted); font-size:10px;">工艺效能</span>'
          : `<span class="badge ${health === 0 ? 'success' : health === 1 ? 'warning' : 'error'}">${healthNames[health] || health}</span>`
        }</td>
        <td style="text-align:right;">
          <button class="ghost-btn" style="height:22px; font-size:10px; padding:0 6px;" data-push-single="${escapeHtml(g.key)}">单组推送</button>
        </td>
      </tr>`;
    }).join('') : '<tr><td colspan="9" style="text-align:center; padding:20px; color:var(--text-muted);">未搜索到匹配算法部件</td></tr>';

    // 绑定单组推送事件
    tbody.querySelectorAll('[data-push-single]').forEach(btn => {
      btn.onclick = (e) => {
        e.stopPropagation();
        pushAlgorithms({ mode: 'single', groupKey: btn.dataset.pushSingle });
      };
    });
  }

  // 搜索框联动
  $('algoSearch').oninput = renderMatrix;

  // 过滤分类切换
  document.querySelectorAll('[data-algo-filter]').forEach(btn => {
    btn.onclick = () => {
      document.querySelectorAll('[data-algo-filter]').forEach(b => b.classList.remove('active'));
      btn.classList.add('active');
      matrixFilter = btn.dataset.algoFilter;
      renderMatrix();
    };
  });

  // 场景预设切换 (对齐真实 wd-process 湿法冶炼系统工况)
  document.querySelectorAll('.pill-scenario').forEach(pill => {
    pill.onclick = () => {
      document.querySelectorAll('.pill-scenario').forEach(p => p.classList.remove('active'));
      pill.classList.add('active');
      currentScenario = pill.dataset.scenario;

      if (currentScenario === 'normal') {
        $('jxScoreRange').value = 94.5; $('jxScoreVal').textContent = '94.5 分';
        $('gyScoreRange').value = 91.0; $('gyScoreVal').textContent = '91.0 分';
        setHealthState(0);
        toast('已应用: 全系统平稳健康基线');
      } else if (currentScenario === 'pump_cavitation' || currentScenario === 'bearing_warn') {
        $('jxScoreRange').value = 42.0; $('jxScoreVal').textContent = '42.0 分';
        setHealthState(2);
        toast('已注入: 供料草酸计量泵气蚀预警 (FEED P221)');
      } else if (currentScenario === 'vacuum_anomaly' || currentScenario === 'preheater_plug') {
        $('gyScoreRange').value = 52.0; $('gyScoreVal').textContent = '52.0 分';
        setHealthState(0);
        toast('已注入: 过滤系统真空缓冲罐压差异常 (FILT V116)');
      } else if (currentScenario === 'exhaust_alarm' || currentScenario === 'cooler_alarm') {
        $('jxScoreRange').value = 28.0; $('jxScoreVal').textContent = '28.0 分';
        setHealthState(3);
        toast('已注入: 炉尾气处理引风机过载报警 (FTGT W406)');
      }
      renderMatrix();
    };
  });

  function setHealthState(h) {
    $('algorithmHealth').value = h;
    $('algorithmFault').value = h >= 2 ? 1 : 0;
    document.querySelectorAll('.health-pill').forEach(p => {
      p.classList.toggle('active', p.dataset.health === String(h));
    });
  }

  // 健康度胶囊点击
  document.querySelectorAll('.health-pill').forEach(pill => {
    pill.onclick = () => {
      setHealthState(Number(pill.dataset.health));
      renderMatrix();
      toast(`已设置机械算法全局健康度: ${healthNames[pill.dataset.health]}`);
    };
  });

  // 评分推杆微调
  $('jxScoreRange').oninput = e => {
    $('jxScoreVal').textContent = Number(e.target.value).toFixed(1) + ' 分';
    renderMatrix();
  };
  $('gyScoreRange').oninput = e => {
    $('gyScoreVal').textContent = Number(e.target.value).toFixed(1) + ' 分';
    renderMatrix();
  };

  async function ensureBrokerConnected() {
    if (runtime && runtime.connected) return;
    notice('正在连接本地 MQTT Broker (127.0.0.1:1883)...');
    try {
      const pwd = secret().brokerPassword || secret().password || 'wd';
      await api('/brokers/connect', { ...project.broker, password: pwd });
      await refreshStatus();
      notice('');
    } catch (e) {
      notice('');
      throw new Error('MQTT Broker 未连接: ' + e.message + '，请确保本地 1883 服务已启动');
    }
  }

  function buildPushRequest(mode = 'all', extra = {}) {
    if (!catalog) throw Error('请先载入算法配置基线');
    return {
      catalogId: catalog.id,
      producerCode: $('algoProducer')?.value.trim() || 'ALG_SIM_01',
      mode,
      deviceCode: extra.deviceCode || null,
      groupKey: extra.groupKey || null,
      healthState: Number($('algorithmHealth')?.value || 0),
      faultAlarmFlag: Number($('algorithmFault')?.value || 0),
      jxScore: Number($('jxScoreRange')?.value || 94.5),
      gyScore: Number($('gyScoreRange')?.value || 91.0),
      scenario: currentScenario,
      addNoise: !!$('algoAddNoise')?.checked,
      ts: Date.now() * 1000
    };
  }

  let lastReceipt = null;
  let activeInspectorTab = 'receipt';

  function renderInspector() {
    const meta = $('algoReceiptMeta');
    const content = $('algoInspectorContent');
    if (!content) return;

    if (!lastReceipt) {
      content.innerHTML = '<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:180px;">点击“⚡ 立即全量推送全部算法”或“🔍 预览全量工业报文”，在此实时查看符合主系统 18880 最新契约的统一 JSON 报文与确认回执。</pre>';
      if (meta) meta.textContent = '等待推送';
      return;
    }

    if (activeInspectorTab === 'receipt') {
      if (meta) meta.textContent = `已向 Broker 确认推送 ${lastReceipt.totalGroups} 组部件算法 · ${new Date(lastReceipt.ts / 1000).toLocaleTimeString()}`;
      content.innerHTML = `
        <div style="display:grid; grid-template-columns:repeat(4, 1fr); gap:8px; margin-bottom:8px;">
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--text-muted);">已确认算法组</div>
            <div style="font-size:16px; font-weight:800; color:var(--text-main); font-family:var(--font-mono);">${lastReceipt.totalGroups} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--accent);">机械算法 (1s 周期)</div>
            <div style="font-size:16px; font-weight:800; color:var(--accent); font-family:var(--font-mono);">${lastReceipt.mechanicalGroups} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--success);">工艺算法 (50ms 周期)</div>
            <div style="font-size:16px; font-weight:800; color:var(--success); font-family:var(--font-mono);">${lastReceipt.processGroups} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--text-muted);">微秒业务时间戳</div>
            <div style="font-size:12px; font-weight:700; color:var(--text-main); font-family:var(--font-mono); padding-top:4px;">${lastReceipt.ts}</div>
          </div>
        </div>
        <div style="font-size:11px; color:var(--text-muted); line-height:1.6; background:var(--surface); padding:8px 10px; border-radius:var(--radius-sm); border:1px solid var(--border);">
          <div><strong>上行工业主题:</strong> <span class="mono" style="color:var(--text-main);">${(lastReceipt.topics || []).join(' · ')}</span></div>
          <div><strong>覆盖设备系统:</strong> 供料系统 (FEED) · 过滤系统 (FILT) · 炉尾气处理系统 (FTGT) · 压空系统 (CAS) · 负压控制系统 (NPCS)</div>
          <div><strong>状态响应断言:</strong> <span class="badge success">${lastReceipt.status}</span> · 单包负载量均 &lt; 100 部件</div>
        </div>
      `;
    } else if (activeInspectorTab === 'jx') {
      const packet = lastReceipt.packets?.find(p => p.topic.includes('/jx/'));
      content.innerHTML = `<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:220px;">${packet ? escapeHtml(JSON.stringify(packet, null, 2)) : '无机械算法报文'}</pre>`;
    } else if (activeInspectorTab === 'gy') {
      const packet = lastReceipt.packets?.find(p => p.topic.includes('/gy/'));
      content.innerHTML = `<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:220px;">${packet ? escapeHtml(JSON.stringify(packet, null, 2)) : '无工艺算法报文'}</pre>`;
    }
  }

  document.querySelectorAll('[data-inspector-tab]').forEach(btn => {
    btn.onclick = () => {
      document.querySelectorAll('[data-inspector-tab]').forEach(b => b.classList.remove('active'));
      btn.classList.add('active');
      activeInspectorTab = btn.dataset.inspectorTab;
      renderInspector();
    };
  });

  /* 核心推送方法 */
  async function pushAlgorithms(params) {
    try {
      if (!catalog) await loadAlgorithmBaseline();
      await ensureBrokerConnected();
      const req = buildPushRequest(params.mode, params);
      const receipt = await api('/algorithms/push-all', req);
      lastReceipt = receipt;
      renderInspector();
      toast(`⚡ 成功向平台发布 ${receipt.totalGroups} 组算法结果！`);
    } catch (e) {
      notice(e.message, true);
      toast(e.message, true);
    }
  }

  $('pushAllBtn').onclick = () => pushAlgorithms({ mode: 'all' });
  $('pushJxBtn').onclick = () => pushAlgorithms({ mode: 'jx' });
  $('pushGyBtn').onclick = () => pushAlgorithms({ mode: 'gy' });
  $('pushDeviceBtn').onclick = () => {
    const dev = $('algoDeviceFilter').value;
    pushAlgorithms(dev === 'all' ? { mode: 'all' } : { mode: 'device', deviceCode: dev });
  };

  $('previewAllBtn').onclick = () => action(async () => {
    if (!catalog) await loadAlgorithmBaseline();
    const req = buildPushRequest('all');
    const packets = await api('/algorithms/preview-all', req);
    lastReceipt = {
      ts: req.ts,
      totalGroups: catalog.groups.length,
      mechanicalGroups: catalog.groups.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS')).length,
      processGroups: catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).length,
      devicesCount: catalog.devices.length,
      topics: packets.map(p => p.topic),
      packets,
      status: 'preview-only'
    };
    renderInspector();
    toast(`全量算法报文预览生成成功 (${packets.length} 工业报文)`);
  }, $('previewAllBtn'));

  $('copyAlgoJsonBtn').onclick = () => {
    let text = '';
    if (activeInspectorTab === 'jx') {
      const p = lastReceipt?.packets?.find(p => p.topic.includes('/jx/'));
      text = p ? JSON.stringify(p, null, 2) : '';
    } else if (activeInspectorTab === 'gy') {
      const p = lastReceipt?.packets?.find(p => p.topic.includes('/gy/'));
      text = p ? JSON.stringify(p, null, 2) : '';
    } else {
      text = JSON.stringify(lastReceipt, null, 2);
    }
    if (text) {
      navigator.clipboard.writeText(text);
      toast('已复制报文内容至剪贴板');
    } else {
      toast('暂无可复制报文内容', true);
    }
  };

  /* 全量算法持续自动推流调度 (机械 1000ms 板卡源 + 工艺 50ms PLC源) */
  $('startAlgoLoopBtn').onclick = () => action(async () => {
    if (!catalog) await loadAlgorithmBaseline();
    await ensureBrokerConnected();
    const req = {
      catalogId: catalog?.id || 'baseline-algorithms-v2',
      producerCode: $('algoProducer')?.value.trim() || 'ALG_SIM_01',
      intervalMs: 1000,
      jxIntervalMs: 1000,
      gyIntervalMs: 50,
      healthState: Number($('algorithmHealth')?.value || 0),
      faultAlarmFlag: Number($('algorithmFault')?.value || 0),
      jxScore: Number($('jxScoreRange')?.value || 94.5),
      gyScore: Number($('gyScoreRange')?.value || 91.0),
      scenario: currentScenario,
      addNoise: !!$('algoAddNoise')?.checked
    };
    const status = await api('/algorithms/loop/start', req);
    syncLoopUI(status);
    toast('▶ 全量算法双轨持续推流已启动 (机械 1000ms 板卡源 + 工艺 50ms PLC源)');
    await refreshStatus();
  }, $('startAlgoLoopBtn'));

  $('stopAlgoLoopBtn').onclick = () => action(async () => {
    const status = await api('/algorithms/loop/stop', {});
    syncLoopUI(status);
    toast('⏹ 全量算法持续推流已停止');
    await refreshStatus();
  }, $('stopAlgoLoopBtn'));

  function syncLoopUI(loopStatus) {
    const running = loopStatus && loopStatus.running;
    $('startAlgoLoopBtn').hidden = running;
    $('stopAlgoLoopBtn').hidden = !running;
    $('algoLoopBadge').hidden = !running;
    if (running) {
      $('algoLoopBadge').textContent = '● 双轨推流中 (机械 1s · 工艺 50ms)';
      $('algoReceiptMeta').textContent = `双轨持续推流中 (机械 ${loopStatus.jxIntervalMs || 1000}ms + 工艺 ${loopStatus.gyIntervalMs || 50}ms · 已发 ${loopStatus.packetsSent} 报文)`;
    }
  }

  // 供外部 runtime 轮询调用
  function syncRuntimeLoop() {
    if (runtime && runtime.algoLoop) {
      syncLoopUI(runtime.algoLoop);
    }
    const brokerPill = $('algoBrokerBadge');
    const brokerText = $('algoBrokerText');
    if (brokerPill && brokerText) {
      const isConn = !!runtime?.connected;
      brokerPill.className = 'badge-tag ' + (isConn ? 'success' : 'danger');
      brokerText.textContent = isConn ? 'MQTT 已连接 (1883)' : 'MQTT 未连接 (点击连接)';
    }
  }

  const algoBrokerBtn = $('algoBrokerBadge');
  if (algoBrokerBtn) {
    algoBrokerBtn.onclick = () => action(async () => {
      if (runtime?.connected) {
        await api('/brokers/disconnect', {});
        toast('已断开 MQTT 连接');
      } else {
        notice('正在连接 MQTT Broker (127.0.0.1:1883)...');
        await api('/brokers/connect', { ...project.broker, password: secret().brokerPassword || secret().password || 'wd' });
        notice('');
        toast('⚡ MQTT Broker (127.0.0.1:1883) 连接成功');
      }
      await refreshStatus();
    });
  }

  // ==========================================
  // TAB 3: SSE 实时核验
  // ==========================================
  function sseStatus(text, style) {
    $('sseState').textContent = text;
    $('sseState').className = 'badge ' + style;
  }

  function disconnectSse() {
    sseEnabled = false;
    sseVersion++;
    sseController?.abort();
    sseController = null;
    $('startSse').disabled = false;
    $('stopSse').disabled = true;
    sseStatus('未订阅', 'neutral');
  }

  function clearReception() {
    frameCounts = { RAW_DATA: 0, ALGO_FEATURE: 0, STATUS_DASHBOARD: 0 };
    featureTrends = new Map();
    lastRaw = null;
    for (const id of ['rawFrames', 'featureFrames', 'statusFrames']) $(id).textContent = '0';
    $('lastEventTime').textContent = '—';
    $('receivedPoint').innerHTML = '';
    $('receivedFeature').innerHTML = '';
    plot('receivedWave', []);
    plot('featureWave', []);
  }

  $('clearSse').onclick = clearReception;
  $('stopSse').onclick = disconnectSse;

  $('startSse').onclick = () => {
    try {
      const target = $('sseTarget').value;
      if (!target) throw Error('请先选择订阅目标');
      const events = [
        ...($('watchRaw').checked ? ['RAW_DATA', 'POINT_VALUE'] : []),
        ...($('watchFeature').checked ? ['FEATURE_VALUE'] : []),
        ...($('watchStatus').checked ? ['PERFORMANCE_VALUE'] : [])
      ];
      if (!events.length) throw Error('请至少选择一个订阅事件');
      const isCollector = target.startsWith('CAB') || target.startsWith('PLC');
      const req = {
        platform: platform(),
        target,
        clientId: $('sseClient').value.trim() || 'sim-' + crypto.randomUUID().slice(0, 8),
        subscriptionId: 'sim-sub-' + target.toLowerCase(),
        channelType: isCollector ? 'collector' : 'device',
        events
      };
      disconnectSse();
      sseEnabled = true;
      const version = ++sseVersion;
      $('startSse').disabled = true;
      $('stopSse').disabled = false;
      readSse(req, version);
    } catch (e) {
      toast(e.message, true);
    }
  };

  async function readSse(req, version) {
    while (sseEnabled && version === sseVersion) {
      sseController = new AbortController();
      sseStatus('正在连接…', 'warning');
      try {
        const response = await fetch('/api/v1/verification/subscribe', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(req),
          signal: sseController.signal
        });
        if (!response.ok || !response.headers.get('Content-Type')?.includes('text/event-stream')) {
          throw Error('SSE 握手失败，请确认主系统 18880 已启动');
        }
        const reader = response.body.getReader(), decoder = new TextDecoder();
        let pending = '';
        while (sseEnabled && version === sseVersion) {
          const { done, value } = await reader.read();
          if (done) break;
          pending += decoder.decode(value, { stream: true }).replace(/\r/g, '');
          let end;
          while ((end = pending.indexOf('\n\n')) !== -1) {
            const frame = pending.slice(0, end);
            pending = pending.slice(end + 2);
            parseFrame(frame);
          }
        }
      } catch (e) {
        if (version !== sseVersion || !sseEnabled) return;
        sseStatus('已断开', 'error');
      }
      if (!$('sseAuto').checked || !sseEnabled || version !== sseVersion) break;
      sseStatus('3s后重试', 'warning');
      await new Promise(r => setTimeout(r, 3000));
    }
    if (version === sseVersion) {
      sseEnabled = false;
      $('startSse').disabled = false;
      $('stopSse').disabled = true;
    }
  }

  function parseFrame(frame) {
    let name = 'message', data = [];
    for (const line of frame.split('\n')) {
      if (line.startsWith('event:')) name = line.slice(6).trim();
      else if (line.startsWith('data:')) data.push(line.slice(5).trimStart());
    }
    if (!data.length) return;
    const value = JSON.parse(data.join('\n'));
    if (name === 'CONNECTED') { sseStatus('● 已连接主系统', 'success'); }
    const event = value.event || name, payload = value.data;
    if (frameCounts[event] !== undefined) {
      frameCounts[event]++;
      $('rawFrames').textContent = (frameCounts.RAW_DATA || 0) + (frameCounts.POINT_VALUE || 0);
      $('featureFrames').textContent = (frameCounts.FEATURE_VALUE || 0) + (frameCounts.ALGO_FEATURE || 0);
      $('statusFrames').textContent = (frameCounts.PERFORMANCE_VALUE || 0) + (frameCounts.STATUS_DASHBOARD || 0);
      $('lastEventTime').textContent = new Date().toLocaleTimeString();
    }
    if (event === 'RAW_DATA' || event === 'POINT_VALUE') {
      lastRaw = payload;
      if (payload.points) {
        $('receivedPoint').innerHTML = payload.points.map(p => `<option value="${p.pointId}">${escapeHtml(p.pointName || p.pointCode)}</option>`).join('');
        renderRaw();
      }
    } else if (event === 'FEATURE_VALUE' || event === 'ALGO_FEATURE') {
      const features = payload.features || [];
      for (const f of features) {
        const trend = featureTrends.get(String(f.id)) || [];
        trend.push({ ts: payload.ts, value: f.value });
        featureTrends.set(String(f.id), trend.slice(-60));
      }
      $('receivedFeature').innerHTML = features.map(f => `<option value="${f.id}">${escapeHtml(f.name || f.code)}</option>`).join('');
      renderFeature();
    }
  }

  function renderRaw() {
    if (!lastRaw) return;
    const point = lastRaw.points.find(p => String(p.pointId) === $('receivedPoint').value) || lastRaw.points[0];
    if (!point) return;
    plot('receivedWave', point.values.slice(0, 500));
  }

  function renderFeature() {
    const trend = featureTrends.get($('receivedFeature').value) || [];
    plot('featureWave', trend.map(p => p.value));
  }

  $('receivedPoint').onchange = renderRaw;
  $('receivedFeature').onchange = renderFeature;

  function plot(id, values) {
    const c = $(id);
    if (!c) return;
    const ctx = c.getContext('2d'), w = c.width, h = c.height;
    const isDark = document.documentElement.getAttribute('data-theme') !== 'light';
    const bg = isDark ? '#070b12' : '#f8fafc';
    const grid = isDark ? '#162234' : '#e2e8f0';
    const textMuted = isDark ? '#64748b' : '#94a3b8';
    const trace = isDark ? '#38bdf8' : '#0284c7';
    const glow = isDark ? 'rgba(56, 189, 248, 0.45)' : 'rgba(2, 132, 199, 0.25)';

    ctx.fillStyle = bg;
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = grid;
    ctx.lineWidth = 0.8;
    for (let x = 0; x <= w; x += 30) { ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke(); }
    for (let y = 0; y <= h; y += 22) { ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); }
    if (!values.length) {
      ctx.fillStyle = textMuted;
      ctx.font = '11px ui-monospace, monospace';
      ctx.fillText('STANDBY · 等待主系统 SSE 事件推送…', 15, h / 2 + 4);
      return;
    }
    let min = Math.min(...values), max = Math.max(...values);
    if (max === min) { min -= 1; max += 1; }
    ctx.shadowColor = glow;
    ctx.shadowBlur = isDark ? 6 : 3;
    ctx.strokeStyle = trace;
    ctx.lineWidth = 1.75;
    ctx.beginPath();
    values.forEach((v, i) => {
      const x = 10 + i / Math.max(values.length - 1, 1) * (w - 20);
      const y = h - 16 - (v - min) / (max - min) * (h - 32);
      i ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
    });
    ctx.stroke();
    ctx.shadowBlur = 0;
    ctx.fillStyle = isDark ? '#94a3b8' : '#475569';
    ctx.font = '10px ui-monospace, monospace';
    ctx.fillText('MAX: ' + max.toPrecision(5), 10, 14);
    ctx.fillText('MIN: ' + min.toPrecision(5), 10, h - 5);
  }

  function updateFooter() {
    if (currentView === 'verificationPage') {
      $('footerStatus').textContent = 'SSE · ' + $('sseState').textContent;
    }
  }

  window.lab = { syncProject, updateFooter, syncRuntimeLoop, linkedPlan: () => null };
  syncProject();
  clearReception();
  setInterval(() => {
    if (currentView === 'algorithmPage') syncRuntimeLoop();
  }, 1500);
})();
