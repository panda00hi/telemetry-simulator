'use strict';
(() => {
  let catalog = null, batches = [], currentProfile = '', rules = {}, sseController = null, sseEnabled = false, sseVersion = 0, lastFrame = null, lastRaw = null;
  let frameCounts = { RAW_DATA: 0, ALGO_FEATURE: 0, STATUS_DASHBOARD: 0 }, correlations = new Map(), events = [], featureValues = new Map(), featureTrends = new Map();
  let currentView = 'collectorPage';
  const health = ['正常健康', '关注待观察', '预警 Warning', '紧急报警 Alarm'];
  const group = () => catalog?.groups.find(g => g.key === $('algorithmGroup').value);
  const platform = () => ({ ...project.platform, bearerToken: secret().bearerToken });

  function profileKey() { return project.id + '|' + platformSignature(); }

  function syncProject() {
    if (currentProfile !== profileKey()) {
      disconnectSse(); catalog = null; rules = structuredClone(project.algorithmSimulation?.rules || {}); $('linkedAlgorithm').checked = false; currentProfile = profileKey();
      const saved = project.algorithmSimulation || {};
      for (const [id, key] of [['producerCode', 'producerCode'], ['algorithmDelay', 'delayMs'], ['algorithmHealth', 'healthState'], ['algorithmFault', 'faultAlarmFlag']]) {
        if (saved[key] !== undefined) $(id).value = saved[key];
      }
      $('emitFeature').checked = saved.sendFeature !== false; $('emitDiag').checked = saved.sendDiag !== false;
      $('algorithmGroup').innerHTML = '<option value="">正在就绪算法配置…</option>'; $('algorithmRules').innerHTML = '';
      
      // 同步健康胶囊高亮
      const curHealth = saved.healthState !== undefined ? saved.healthState : 0;
      document.querySelectorAll('.health-pill').forEach(p => {
        p.classList.toggle('active', p.dataset.health === String(curHealth));
      });

      clearReception();
      loadAlgorithmBaseline();
    }
    const paths = project.algorithmPaths || {};
    for (const key of ['devicesPath', 'componentsPath', 'featuresPath']) {
      const el = $(key);
      if (el) {
        el.value = paths[key] || ({
          'devicesPath': '/api/v1/devices/list',
          'componentsPath': '/api/v1/components/list',
          'featuresPath': '/api/v1/features/list'
        }[key]);
      }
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
    if (view === 'algorithmPage') refreshBatches();
    updateRuntime();
  }
  document.querySelectorAll('[data-view]').forEach(b => b.onclick = () => switchView(b.dataset.view));
  $('sseClient').value = 'fieldlab-' + crypto.randomUUID().slice(0, 8);

  // 健康胶囊交互
  document.querySelectorAll('.health-pill').forEach(pill => {
    pill.onclick = () => {
      document.querySelectorAll('.health-pill').forEach(p => p.classList.remove('active'));
      pill.classList.add('active');
      $('algorithmHealth').value = pill.dataset.health;
      saveAlgorithmSettings();
      toast(`已设置健康状态: ${health[pill.dataset.health]}`);
    };
  });

  // 评分推杆交互
  $('jxScoreRange').oninput = e => {
    $('jxScoreVal').textContent = Number(e.target.value).toFixed(1);
  };
  $('gyScoreRange').oninput = e => {
    $('gyScoreVal').textContent = Number(e.target.value).toFixed(1);
  };

  /* 载入 43 组生产级算法基准 (37 机械 + 6 工艺) */
  async function loadAlgorithmBaseline() {
    try {
      const res = await fetch('/baseline_algorithms.json');
      if (!res.ok) throw new Error('baseline_algorithms.json HTTP ' + res.status);
      const data = await res.json();

      const devicesMap = new Map();
      const featureNames = [
        '时域均值 (Mean)', '标准差 (Std)', '均方根有效值 (RMS)', '峰峰值 (Peak-Peak)',
        '峭度指标 (Kurtosis)', '偏度指标 (Skewness)', '波形指标 (Shape)', '脉冲指标 (Impulse)',
        '裕度指标 (Margin)', '峰值指标 (Crest)', '主频幅值 (Peak Mag)', '频域总能量 (Energy)',
        '1X 基频振幅', '2X 倍频振幅', '3X 倍频振幅', '谐波总失真 (THD)',
        '重心频率 (Centroid)', '均方频率 (RMSF)', '频率方差 (VarF)', '低频能量占比',
        '中频能量占比', '高频能量占比', '包络峰值 (Env Peak)', '边带能量比 (SER)', '机械综合劣化指数'
      ];

      const groups = data.groups.map((g, gIdx) => {
        if (!devicesMap.has(g.deviceCode)) {
          devicesMap.set(g.deviceCode, { id: g.deviceCode, code: g.deviceCode, name: g.deviceName });
        }
        const features = [];
        const featureLen = g.length || (g.type === 'mechanical' ? 25 : 1);

        for (let s = 1; s <= featureLen; s++) {
          const featName = g.type === 'process' ? '转速偏差率 (Speed Deviation)' : (featureNames[s - 1] || `特征维数 ${s}`);
          const featCode = g.type === 'process' ? 'SPEED_DEV' : `FEAT_VEC_${String(s).padStart(2, '0')}`;
          features.push({
            id: `F_${gIdx}_${s}`,
            code: featCode,
            name: featName,
            seq: s,
            unit: g.type === 'process' ? '%' : '—',
            points: []
          });
        }

        return {
          key: g.key,
          deviceCode: g.deviceCode,
          deviceName: g.deviceName,
          componentCode: g.componentCode,
          componentName: g.componentName,
          algorithmCode: g.algorithmCode,
          features
        };
      });

      catalog = {
        id: 'baseline-algorithms-v1',
        baseUrl: project.platform.baseUrl,
        devices: Array.from(devicesMap.values()),
        groups,
        loadedAt: Date.now()
      };

      $('algorithmGroup').innerHTML = catalog.groups.map(g =>
        `<option value="${escapeHtml(g.key)}">${escapeHtml(g.deviceName)} / ${escapeHtml(g.componentName || '设备级')} / ${escapeHtml(g.algorithmCode)} · ${g.features.length} 维特征</option>`
      ).join('');

      $('catalogStatus').textContent = `成功载入算法基线：${catalog.devices.length} 系统设备、${catalog.groups.length} 个部件算法组 (37 机械 + 6 工艺)。随时可与 18880 同步。`;
      if (catalog.groups.some(g => g.key === project.algorithmSimulation?.groupKey)) {
        $('algorithmGroup').value = project.algorithmSimulation.groupKey;
      }
      renderRules();
      renderTargets();
      renderBatches();
    } catch (e) {
      console.warn('基线算法字典载入跳过:', e);
    }
  }

  const loadAlgoBaselineBtn = $('loadAlgoBaselineBtn');
  if (loadAlgoBaselineBtn) {
    loadAlgoBaselineBtn.onclick = () => {
      loadAlgorithmBaseline();
      toast('已重载 43 组算法基准字典');
    };
  }

  $('loadCatalog').onclick = () => action(async () => {
    if (anyRunning()) throw Error('请先停止采集推流再刷新算法配置');
    const paths = {
      devicesPath: '/api/v1/devices/list',
      componentsPath: '/api/v1/components/list',
      featuresPath: '/api/v1/features/list'
    };
    $('catalogStatus').textContent = '正在读取主系统设备、部件、特征与关联测点…';
    try {
      catalog = await api('/algorithms/load', { platform: platform(), ...paths });
    } catch (e) {
      $('catalogStatus').textContent = '主系统字典读取失败: ' + e.message + ' (当前保留基线字典)';
      throw e;
    }
    project.algorithmPaths = paths;
    persist();
    rules = structuredClone(project.algorithmSimulation?.rules || {});
    $('algorithmGroup').innerHTML = catalog.groups.map(g => `<option value="${escapeHtml(g.key)}">${escapeHtml(g.deviceName)} / ${escapeHtml(g.componentName || '设备级')} / ${escapeHtml(g.algorithmCode)} · ${g.features.length} 个特征</option>`).join('');
    $('catalogStatus').textContent = `成功读取 ${catalog.devices.length} 台设备、${catalog.groups.length} 个算法组、${catalog.groups.reduce((n, g) => n + g.features.length, 0)} 个算法特征。`;
    if (catalog.groups.some(g => g.key === project.algorithmSimulation?.groupKey)) $('algorithmGroup').value = project.algorithmSimulation.groupKey;
    renderRules();
    renderTargets();
    renderBatches();
    toast('算法字典已成功同步！');
  }, $('loadCatalog'));

  function renderRules() {
    const g = group();
    $('algorithmRules').innerHTML = '';
    if (!g) { $('algorithmSource').textContent = '当前未选择算法特征组。'; return; }
    const sources = new Map();
    g.features.forEach(f => f.points.forEach(p => sources.set(p.id, p)));
    $('algorithmSource').textContent = `平台物理绑定：${[...sources.values()].map(p => p.collectorCode + ' / ' + p.code).join('、') || '按算法基线标准向量生成'}`;
    $('algorithmRules').innerHTML = g.features.map(f => {
      const r = rules[f.id] || (rules[f.id] = { featureId: f.id, method: 'manual', pointId: f.points[0]?.id || '', value: 0 });
      return `<tr>
        <td class="mono" style="color:var(--muted); font-size:10px;">${f.seq}</td>
        <td><strong>${escapeHtml(f.name || f.code)}</strong><small>${escapeHtml(f.code)} · ${escapeHtml(f.unit || '—')}</small></td>
        <td>
          <select data-feature-method="${escapeHtml(f.id)}" style="font-size:11px; padding:2px 4px; height:24px;">
            <option value="manual" ${r.method === 'manual' ? 'selected' : ''}>手动设定模拟值</option>
            <option value="rms" ${r.method === 'rms' ? 'selected' : ''}>来源波形有效值 (RMS)</option>
            <option value="peak" ${r.method === 'peak' ? 'selected' : ''}>来源绝对峰值 (Peak)</option>
          </select>
        </td>
        <td>
          <select data-feature-point="${escapeHtml(f.id)}" style="font-size:11px; padding:2px 4px; height:24px;" ${r.method === 'manual' ? 'disabled' : ''}>
            ${f.points.length ? f.points.map(p => `<option value="${escapeHtml(p.id)}" ${p.id === r.pointId ? 'selected' : ''}>${escapeHtml(p.name || p.code)}</option>`).join('') : '<option value="">未绑定物理测点</option>'}
          </select>
        </td>
        <td>
          <input type="number" step="any" data-feature-value="${escapeHtml(f.id)}" value="${r.value}" style="font-size:11px; width:90px; height:24px;" ${r.method === 'manual' ? '' : 'disabled'}>
        </td>
      </tr>`;
    }).join('');
  }

  function saveAlgorithmSettings() {
    project.algorithmSimulation = {
      groupKey: $('algorithmGroup').value,
      producerCode: $('producerCode').value.trim(),
      delayMs: Number($('algorithmDelay').value),
      healthState: Number($('algorithmHealth').value),
      faultAlarmFlag: Number($('algorithmFault').value),
      sendFeature: $('emitFeature').checked,
      sendDiag: $('emitDiag').checked,
      rules
    };
    persist();
  }

  $('algorithmGroup').onchange = () => { $('linkedAlgorithm').checked = false; renderRules(); renderBatches(); saveAlgorithmSettings(); };
  for (const id of ['producerCode', 'algorithmDelay', 'algorithmHealth', 'algorithmFault', 'emitFeature', 'emitDiag']) $(id).onchange = saveAlgorithmSettings;

  $('algorithmRules').onchange = e => {
    const d = e.target.dataset;
    if (d.featureMethod) { rules[d.featureMethod].method = e.target.value; renderRules(); }
    if (d.featurePoint) rules[d.featurePoint].pointId = e.target.value;
    if (d.featureValue) rules[d.featureValue].value = Number(e.target.value);
    saveAlgorithmSettings();
  };

  function plan() {
    const g = group();
    if (!g || !catalog) throw Error('请先选择算法组');
    const result = {
      catalogId: catalog.id,
      groupKey: g.key,
      producerCode: $('producerCode').value.trim(),
      delayMs: Number($('algorithmDelay').value),
      sendFeature: $('emitFeature').checked,
      sendDiag: $('emitDiag').checked,
      healthState: Number($('algorithmHealth').value),
      faultAlarmFlag: Number($('algorithmFault').value),
      rules: g.features.map(f => ({ ...rules[f.id] }))
    };
    if (!result.sendFeature && !result.sendDiag) throw Error('请至少勾选“发送特征”或“发送诊断”');
    return result;
  }

  function linkedPlan(code) {
    if (!$('linkedAlgorithm').checked) return null;
    const g = group();
    if (!g) throw Error('算法联动配置已过期');
    const sources = new Set(g.features.flatMap(f => f.points.map(p => p.collectorCode)));
    if (sources.size > 1) throw Error('联动要求该算法组绑定的测点属于同一台采集器');
    return (!sources.size || sources.has(code)) ? plan() : null;
  }

  async function refreshBatches() {
    try {
      batches = await api('/simulations/batches');
      renderBatches();
    } catch (e) {
      // 容错处理
    }
  }

  function renderBatches() {
    const old = $('sourceBatch').value;
    const required = group()?.features.flatMap(f => f.points) || [];
    const compatible = batches.filter(b => !required.length || required.every(p => p.collectorCode === b.collectorCode && b.fields.includes(p.code)));
    $('sourceBatch').innerHTML = compatible.map(b => `<option value="${b.id}">${escapeHtml(b.collectorCode)} · ts=${b.ts} · ${b.samples}点 · ${escapeHtml(b.state)}</option>`).join('') || '<option value="">尚无已确认的原始包 (先在采集页发送一包)</option>';
    if (compatible.some(b => b.id === old)) $('sourceBatch').value = old;
  }

  $('refreshBatches').onclick = refreshBatches;
  $('sourceBatch').onchange = renderBatches;

  function sendRequest() {
    const batchId = $('sourceBatch').value;
    if (!batchId) throw Error('请选择实际发布的来源原始包');
    return { batchId, plan: plan() };
  }

  $('previewAlgorithm').onclick = () => action(async () => {
    $('algorithmPacket').textContent = JSON.stringify(await api('/algorithms/preview', sendRequest()), null, 2);
  }, $('previewAlgorithm'));

  $('sendAlgorithm').onclick = () => action(async () => {
    await api('/algorithms/send', sendRequest());
    toast('🚀 算法与诊断报文已发送！来源时间轴保持绝对严格对齐');
    await refreshBatches();
  }, $('sendAlgorithm'));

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
    correlations = new Map(); events = []; featureValues = new Map(); featureTrends = new Map();
    lastFrame = null; lastRaw = null;
    for (const id of ['rawFrames', 'featureFrames', 'statusFrames']) $(id).textContent = '0';
    $('lastEventTime').textContent = '—';
    $('receivedPoint').innerHTML = ''; $('receivedFeature').innerHTML = '';
    plot('receivedWave', []); plot('featureWave', []);
  }

  $('clearSse').onclick = clearReception;
  $('stopSse').onclick = disconnectSse;

  $('startSse').onclick = () => {
    try {
      const target = $('sseTarget').value;
      if (!target) throw Error('请先选择订阅目标');
      const events = [...($('watchRaw').checked ? ['RAW_DATA'] : []), ...($('watchFeature').checked ? ['ALGO_FEATURE'] : []), ...($('watchStatus').checked ? ['STATUS_DASHBOARD'] : [])];
      if (!events.length) throw Error('请至少选择一个订阅事件');
      const req = { platform: platform(), target, clientId: $('sseClient').value.trim(), events };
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
    if (version === sseVersion) { sseEnabled = false; $('startSse').disabled = false; $('stopSse').disabled = true; }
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
      $('rawFrames').textContent = frameCounts.RAW_DATA;
      $('featureFrames').textContent = frameCounts.ALGO_FEATURE;
      $('statusFrames').textContent = frameCounts.STATUS_DASHBOARD;
      $('lastEventTime').textContent = new Date().toLocaleTimeString();
    }
    if (event === 'RAW_DATA') {
      lastRaw = payload;
      $('receivedPoint').innerHTML = payload.points.map(p => `<option value="${p.pointId}">${escapeHtml(p.pointName || p.pointCode)}</option>`).join('');
      renderRaw();
    } else if (event === 'ALGO_FEATURE') {
      for (const f of payload.features) {
        const trend = featureTrends.get(String(f.id)) || [];
        trend.push({ ts: payload.ts, value: f.value });
        featureTrends.set(String(f.id), trend.slice(-60));
      }
      $('receivedFeature').innerHTML = payload.features.map(f => `<option value="${f.id}">${escapeHtml(f.name || f.code)}</option>`).join('');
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
    ctx.fillStyle = '#f8fafc';
    ctx.fillRect(0, 0, w, h);
    ctx.strokeStyle = '#e2e8f0';
    ctx.lineWidth = 0.8;
    for (let x = 0; x <= w; x += 30) { ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke(); }
    for (let y = 0; y <= h; y += 22) { ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); }
    if (!values.length) {
      ctx.fillStyle = '#94a3b8';
      ctx.font = '11px ui-monospace, monospace';
      ctx.fillText('STANDBY · 等待主系统 SSE 事件推送…', 15, h / 2 + 4);
      return;
    }
    let min = Math.min(...values), max = Math.max(...values);
    if (max === min) { min -= 1; max += 1; }
    ctx.shadowColor = 'rgba(2, 132, 199, 0.25)';
    ctx.shadowBlur = 3;
    ctx.strokeStyle = '#0284c7';
    ctx.lineWidth = 1.75;
    ctx.beginPath();
    values.forEach((v, i) => {
      const x = 10 + i / Math.max(values.length - 1, 1) * (w - 20);
      const y = h - 16 - (v - min) / (max - min) * (h - 32);
      i ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
    });
    ctx.stroke();
    ctx.shadowBlur = 0;
    ctx.fillStyle = '#475569';
    ctx.font = '10px ui-monospace, monospace';
    ctx.fillText('MAX: ' + max.toPrecision(5), 10, 14);
    ctx.fillText('MIN: ' + min.toPrecision(5), 10, h - 5);
  }

  function updateFooter() {
    if (currentView === 'verificationPage') {
      $('footerStatus').textContent = 'SSE · ' + $('sseState').textContent;
    }
  }

  window.lab = { syncProject, linkedPlan, updateFooter };
  syncProject();
  clearReception();
  setInterval(() => { if (currentView === 'algorithmPage') refreshBatches(); }, 2000);
})();
