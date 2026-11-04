'use strict';
const $ = id => document.getElementById(id);
const escapeHtml = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const STORAGE = 'fieldlab.projects.v1';
const defaultMapping = {
  collectorsRoot: '/data',
  pointsRoot: '/data',
  collectorId: '/id',
  collectorCode: '/code',
  collectorName: '/name',
  collectorType: '/type',
  daqType: 'daq',
  plcType: 'plc',
  pointId: '/id',
  pointCollectorId: '/collectorId',
  pointCode: '/code',
  pointName: '/name',
  pointDataType: '/dataType',
  pointUnit: '/unit'
};
const topicDefault = 'process/v1/collector/{collectorCode}/telemetry/up';

function newProject(name = '工艺系统 (WD-Process) 生产环境') {
  return {
    id: crypto.randomUUID(),
    name,
    platform: {
      baseUrl: 'http://127.0.0.1:18880',
      collectorsPath: '/api/v1/collectors/list',
      pointsPath: '/api/v1/points/list',
      mapping: { ...defaultMapping }
    },
    broker: { host: '127.0.0.1', port: 1883, username: 'mock', tls: false },
    topicTemplate: topicDefault,
    assets: null,
    configs: {},
    selected: []
  };
}

let projects, activeId;
try {
  const saved = JSON.parse(localStorage.getItem(STORAGE));
  projects = saved?.projects;
  activeId = saved?.activeId;
  if (!Array.isArray(projects) || !projects.length) throw Error();
} catch {
  projects = [newProject()];
  activeId = projects[0].id;
}

// 自动对齐 wd-process 真实 REST 列表接口规范 (带 /list)
for (const p of projects) {
  if (p.platform) {
    if (!p.platform.collectorsPath || !p.platform.collectorsPath.endsWith('/list')) {
      p.platform.collectorsPath = '/api/v1/collectors/list';
    }
    if (!p.platform.pointsPath || !p.platform.pointsPath.endsWith('/list')) {
      p.platform.pointsPath = '/api/v1/points/list';
    }
  }
  if (p.broker) {
    if (!p.broker.username || p.broker.username === 'wd-process') p.broker.username = 'mock';
  }
}

let project = projects.find(p => p.id === activeId) || projects[0];
let currentCode = null, currentPoint = null, filter = 'all', latestPacket = null, busy = false;
let runtime = { connected: false, broker: '', runs: [], logs: [] };
const credentials = new Map();
const assetReadState = new Map();

function platformSignature() { return JSON.stringify(project.platform); }

function renderAssetState() {
  const state = assetReadState.get(project.id);
  const statusEl = $('assetStatus');
  const dot = $('assetDot');
  const count = collectors().length;

  if (state === 'loading') {
    statusEl.textContent = '同步中…';
    dot.className = 'status-dot warning';
  } else if (state === 'verified') {
    statusEl.textContent = `已同步 (${count}流)`;
    dot.className = 'status-dot active';
  } else if (state === 'failed') {
    statusEl.textContent = '18880离线 (基线就绪)';
    dot.className = 'status-dot warning';
  } else if (project.assetSource === 'baseline') {
    statusEl.textContent = `基线就绪 (${count}流)`;
    dot.className = 'status-dot active';
  } else {
    statusEl.textContent = project.assets ? `就绪 (${count}流)` : '未连接';
    dot.className = 'status-dot ' + (project.assets ? 'active' : '');
  }

  $('cacheTime').textContent = project.assets
    ? '资产同步时间: ' + new Date(project.assets.loadedAt).toLocaleTimeString() + (state === 'verified' ? ' · 实时在线' : ' · 真实生产基线')
    : '从主系统 18880 读取或载入基线开始配置';
}

const kinds = { constant: '固定常数', sine: '正弦周期', noise: '高斯噪声', drift: '随机漂移', toggle: '开关跳变', counter: '递增计数' };
const fields = { offset: ['基准偏置', 0], amplitude: ['信号幅值', 0], frequency: ['频率 (Hz)', 0], phase: ['初始相位 (°)', null], noise: ['叠加噪声', 0], min: ['跳变低值', null], max: ['跳变高值', null], step: ['计数步长', 0], period: ['周期时间 (s)', 0.001] };
const visibleFields = { constant: ['offset'], sine: ['offset', 'amplitude', 'frequency', 'phase', 'noise'], noise: ['offset', 'amplitude'], drift: ['offset', 'amplitude', 'period', 'noise'], toggle: ['min', 'max', 'period'], counter: ['offset', 'step'] };

let toastTimer;
function toast(message, bad = false) {
  $('toast').textContent = message;
  $('toast').className = 'toast' + (bad ? ' bad' : '');
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => $('toast').hidden = true, 3500);
}

function notice(message, bad = false) {
  const el = $('notice');
  if (!el) return;
  el.textContent = message;
  el.className = 'local-notice' + (bad ? ' bad' : '');
  el.hidden = !message;
}

function persist() {
  try {
    localStorage.setItem(STORAGE, JSON.stringify({ version: 1, activeId: project.id, projects }));
    $('saved').textContent = '已保存';
  } catch {
    toast('浏览器存储受限，请及时导出配置', true);
  }
}

function download(name, value) {
  const url = URL.createObjectURL(new Blob([typeof value === 'string' ? value : JSON.stringify(value, null, 2)], { type: 'application/json' }));
  const a = document.createElement('a');
  a.href = url; a.download = name; a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function api(path, body) {
  const response = await fetch('/api/v1' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(120000)
  });
  const result = await response.json();
  if (!response.ok || result.code !== 200) throw Error(result.message || '请求失败');
  return result.data;
}

async function action(fn, button) {
  if (busy) return;
  busy = true;
  if (button) button.disabled = true;
  try {
    await fn();
  } catch (e) {
    toast(e.message, true);
    notice(e.message, true);
  } finally {
    busy = false;
    if (button) button.disabled = false;
    updateRuntime();
  }
}

function secret() {
  if (!credentials.has(project.id)) credentials.set(project.id, { bearerToken: '', password: 'mock' });
  const cred = credentials.get(project.id);
  if (!cred.password || cred.password === 'wd') cred.password = 'mock';
  return cred;
}

function collectors() { return project.assets?.collectors || []; }
function points(code) {
  const c = collectors().find(c => c.code === code);
  return (project.assets?.points || []).filter(p => p.collectorId === c?.id || p.collectorCode === code);
}
function currentCollector() { return collectors().find(c => c.code === currentCode); }
function senderCode(code) { return project.configs[code]?.senderCode || code; }
function running(code) { return runtime.runs.some(r => r.code === senderCode(code) && ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state)); }
function anyRunning() { return runtime.runs.some(r => ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state)) || runtime.pendingAlgorithms > 0; }

function defaultSignal(point, type, index) {
  const code = point.code.toUpperCase();
  const discrete = /RUN|STATUS|FLAG|BOOL/.test(code) || /bool/i.test(point.dataType);
  const counter = /TOTAL|COUNT/.test(code);
  return {
    code: point.code,
    enabled: true,
    kind: discrete ? 'toggle' : counter ? 'counter' : type === 'daq' ? 'sine' : 'drift',
    offset: discrete ? 0 : counter ? 1000 : /TEMP/.test(code) ? 55 : /SPEED|SPD/.test(code) ? 1480 : /CUR|I_/.test(code) ? 8.2 : /VOL|V_/.test(code) ? 220 : /PRESSURE|P_/.test(code) ? 650 : 0.35,
    amplitude: type === 'daq' ? (/CUR/.test(code) ? 2.5 : /VOL/.test(code) ? 10 : 0.25) : 3,
    frequency: 50,
    phase: type === 'daq' ? -120 * (index % 3) : 0,
    noise: 0.02,
    min: 0,
    max: 1,
    step: 1,
    period: 10
  };
}

function config(code) {
  const c = collectors().find(c => c.code === code);
  if (!c) return null;
  if (!project.configs[code]) {
    project.configs[code] = {
      type: c.type,
      senderCode: c.code,
      samples: c.type === 'daq' ? (c.code.includes('200K') ? 20000 : 1000) : 16,
      intervalUs: c.type === 'daq' ? (c.code.includes('200K') ? 5 : 100) : 50000,
      publishMs: c.type === 'daq' ? 100 : 1000,
      jitter: 0,
      count: 0,
      signals: points(code).map((p, i) => defaultSignal(p, c.type, i))
    };
  }
  return project.configs[code];
}

function filtered() {
  const q = $('search').value.trim().toLowerCase();
  return collectors().filter(c => (filter === 'all' || c.type === filter) && (!q || (c.code + ' ' + (c.name || '')).toLowerCase().includes(q)));
}

function renderProject() {
  $('projectSelect').innerHTML = projects.map(p => `<option value="${escapeHtml(p.id)}">${escapeHtml(p.name)}</option>`).join('');
  $('projectSelect').value = project.id;
  $('platformAddress').textContent = project.platform.baseUrl.replace(/^https?:\/\//, '');
  $('brokerAddress').textContent = (project.broker.tls ? 'TLS · ' : '') + project.broker.host + ':' + project.broker.port + ' (mock)';
  renderAssetState();
  renderList();
  renderEditor();
  updateRuntime();
  window.lab?.syncProject();
}

function renderList() {
  const list = filtered();
  $('collectorCount').textContent = collectors().length;
  $('totalCollectorsStat').textContent = collectors().length;
  $('collectorList').innerHTML = list.length ? list.map(c => {
    const n = points(c.code).length;
    const isRun = running(c.code);
    const disabled = c.type === 'unsupported' || n === 0;
    const isCur = c.code === currentCode;
    const isChecked = project.selected.includes(c.code);
    return `<div class="bus-card ${isCur ? 'active-editor' : ''}" data-code="${escapeHtml(c.code)}" tabindex="0" role="button">
      <input type="checkbox" data-check="${escapeHtml(c.code)}" ${isChecked ? 'checked' : ''} ${disabled ? 'disabled' : ''}>
      <div class="bus-card-info">
        <span class="bus-card-name">${escapeHtml(c.name || c.code)}</span>
        <div class="bus-card-sub">
          <span>${escapeHtml(c.code)}</span>
          <div style="display:flex; align-items:center; gap:4px;">
            <span class="badge-tag ${escapeHtml(c.type)}">${escapeHtml(c.type.toUpperCase())}</span>
            <span>${n > 0 ? n + ' 点' : '<em style="color:var(--text-disabled);">0点</em>'}</span>
            ${isRun ? '<span class="badge-running">● 推流</span>' : ''}
          </div>
        </div>
      </div>
    </div>`;
  }).join('') : `<div style="text-align:center; padding:40px 10px; color:var(--text-muted);">
      ${collectors().length ? '无匹配采集器' : '尚无采集器数据<br>点击上方“基线”即可立即载入'}
    </div>`;

  const enabled = list.filter(c => c.type !== 'unsupported' && points(c.code).length > 0);
  $('selectVisible').checked = enabled.length > 0 && enabled.every(c => project.selected.includes(c.code));
  $('selectVisible').indeterminate = enabled.some(c => project.selected.includes(c.code)) && !$('selectVisible').checked;
  updateRuntime();
}

function invalidatePreview() {
  latestPacket = null;
  $('downloadPacket').disabled = true;
  $('packetPreview').textContent = '配置已更新，请点击“生成波形与报文预览”。';
  $('chartMeta').textContent = '等待生成';
  drawWave([]);
}

function renderEditor() {
  const c = currentCollector();
  $('emptyEditor').hidden = !!c;
  $('editorBody').hidden = !c;
  $('emptyEditor').style.display = c ? 'none' : 'flex';
  $('editorBody').style.display = c ? 'flex' : 'none';
  $('singleControls').hidden = !c;
  $('editorType').hidden = !c;
  $('editorTitle').textContent = c?.name || c?.code || '请在左侧选择采集来源';
  $('editorSubtitle').textContent = c ? c.code : '勾选用于批量推流调度，点击进入调音台';
  if (!c) { $('topicPreview').textContent = '—'; return; }

  $('editorType').textContent = c.type.toUpperCase();
  $('editorType').className = 'badge-tag ' + c.type;
  const cfg = config(c.code);
  for (const key of ['samples', 'intervalUs', 'publishMs', 'count']) $(key).value = cfg[key];
  $('senderCode').value = cfg.senderCode || c.code;
  $('jitter').value = cfg.jitter * 100;
  $('jitterLabel').hidden = c.type !== 'plc';
  $('topicPreview').textContent = project.topicTemplate.replaceAll('{collectorCode}', senderCode(c.code));
  renderPoints();
  timingHint();
  lockEditor();
  window.lab?.updateFooter();
}

function timingHint() {
  const c = currentCollector();
  if (!c) return;
  const cfg = config(c.code);
  const el = $('timingHint');
  if (c.type === 'daq') {
    const spanUs = cfg.samples * cfg.intervalUs;
    const pubUs = cfg.publishMs * 1000;
    const match = spanUs === pubUs;
    el.className = 'timing-verification-bar' + (match ? '' : ' warning');
    el.innerHTML = match
      ? `<span>✓ 连续 DAQ 满足：${cfg.samples} 点 × ${cfg.intervalUs} μs = ${pubUs.toLocaleString()} μs (${cfg.publishMs} ms) · tsMode=-1</span>`
      : `<span>⚠ 周期不匹配：${cfg.samples} 点 × ${cfg.intervalUs} μs = ${spanUs.toLocaleString()} μs ≠ ${pubUs.toLocaleString()} μs (上报周期)</span>`;
  } else {
    const spanUs = Math.ceil((cfg.samples - 1) * cfg.intervalUs * (1 + (cfg.jitter || 0)));
    el.className = 'timing-verification-bar';
    el.innerHTML = `<span>PLC 离散上报：单包 ${cfg.samples} 点，跨度 ${spanUs.toLocaleString()} μs < ${cfg.publishMs} ms，显式 timestamps 数组</span>`;
  }
}

$('senderCode').onchange = e => {
  if (running(currentCode)) return;
  const code = e.target.value.trim();
  if (!/^[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(code)) {
    toast('编码须为字母/数字/下划线组合', true);
    renderEditor();
    return;
  }
  config(currentCode).senderCode = code;
  persist();
  invalidatePreview();
  renderEditor();
};

function renderPoints() {
  const cfg = config(currentCode);
  if (!cfg) return;
  const ps = points(currentCode);
  $('pointCount').textContent = `(已启 ${cfg.signals.filter(s => s.enabled).length} / 共 ${ps.length} 点)`;
  if (!cfg.signals.some(s => s.code === currentPoint)) currentPoint = cfg.signals[0]?.code || null;
  $('pointsTable').innerHTML = ps.length ? ps.map(p => {
    const s = cfg.signals.find(s => s.code === p.code);
    const isAct = p.code === currentPoint;
    return `<tr class="${isAct ? 'active-channel' : ''}" data-point="${escapeHtml(p.code)}">
      <td><input type="checkbox" data-point-check="${escapeHtml(p.code)}" ${s?.enabled ? 'checked' : ''}></td>
      <td>
        <div class="channel-code">${escapeHtml(p.code)}</div>
        <div class="channel-name">${escapeHtml(p.name || p.code)}</div>
      </td>
      <td><span class="badge-tag">${escapeHtml(p.unit || '—')}</span></td>
      <td>
        <select data-kind="${escapeHtml(p.code)}" style="font-size:10px; height:22px; background:var(--surface); border:1px solid var(--border); color:var(--text-main); border-radius:3px; padding:0 4px;">
          ${Object.entries(kinds).map(([v, n]) => `<option value="${v}" ${s?.kind === v ? 'selected' : ''}>${n}</option>`).join('')}
        </select>
      </td>
    </tr>`;
  }).join('') : '<tr><td colspan="4" style="color:var(--text-muted); text-align:center; padding:15px;">该采集器无测点</td></tr>';
  renderSignal();
  lockEditor();
  window.lab?.updateFooter();
}

function renderSignal() {
  const cfg = config(currentCode), s = cfg?.signals.find(s => s.code === currentPoint);
  $('signalEditor').hidden = !s;
  if (!s) return;
  $('signalCode').textContent = s.code;
  $('signalFields').innerHTML = visibleFields[s.kind].map(k => `
    <div class="field-unit">
      <label>${fields[k][0]}</label>
      <input type="number" step="any" data-signal-field="${k}" ${fields[k][1] !== null ? `min="${fields[k][1]}"` : ''} value="${s[k]}">
    </div>
  `).join('');
  lockEditor();
  window.lab?.updateFooter();
}

function lockEditor() {
  const locked = running(currentCode);
  $('lockNote').textContent = locked ? '· 当前推流中 (只读锁定)' : '';
  document.querySelectorAll('#editorBody input, #editorBody select, #allPoints, #noPoints, #copySignal, .pill-btn').forEach(el => el.disabled = locked);
  $('startOne').hidden = locked;
  $('stopOne').hidden = !locked;
  $('sendOnce').disabled = locked;
  $('startOne').disabled = false;
  $('previewBtn').disabled = busy;
}

function buildRun(code, countOverride) {
  const c = collectors().find(c => c.code === code), cfg = config(code);
  if (!c || c.type === 'unsupported') throw Error(code + ' 采集器类型不受支持');
  const { signals, senderCode: override, ...rest } = cfg;
  const activeSignals = signals.filter(s => s.enabled).map(({ enabled, ...s }) => s);
  if (!activeSignals.length) throw Error(code + ' 没有启用的测点');

  let samples = Number(rest.samples) || 1000;
  let intervalUs = Number(rest.intervalUs) || 100;
  let publishMs = Number(rest.publishMs) || 100;
  let jitter = Number(rest.jitter) || 0;

  if (c.type === 'daq') {
    // 连续 DAQ 必须满足：点数 × 采样间隔 = 上报周期（统一微秒）
    publishMs = Math.round((samples * intervalUs) / 1000);
  } else if (c.type === 'plc') {
    // PLC 最大批次跨度必须小于上报周期
    const spanUs = Math.ceil((samples - 1) * intervalUs * (1 + jitter));
    if (spanUs >= publishMs * 1000) {
      publishMs = Math.ceil((spanUs + 50000) / 1000);
    }
  }

  return {
    ...rest,
    samples,
    intervalUs,
    publishMs,
    jitter,
    type: c.type,
    code: override || c.code,
    count: countOverride ?? cfg.count,
    topicTemplate: project.topicTemplate,
    signals: activeSignals,
    algorithm: window.lab?.linkedPlan(c.code) || null
  };
}

function stateBadge(r) {
  const names = { finishing: '完成中', running: '推流中', reconnecting: '重连中', stopping: '停止中', stopped: '已停止', error: '异常' };
  return `<span class="badge ${r.state === 'running' ? 'success' : r.state === 'error' ? 'error' : r.state === 'reconnecting' ? 'warning' : 'neutral'}">${names[r.state] || r.state}</span>`;
}

function bytes(n) {
  return n < 1024 ? n + ' B' : n < 1048576 ? (n / 1024).toFixed(1) + ' KB' : (n / 1048576).toFixed(1) + ' MB';
}

function updateRuntime() {
  $('brokerAddress').textContent = (project.broker.tls ? 'TLS · ' : '') + project.broker.host + ':' + project.broker.port + ' (mock)';
  const runningCount = runtime.runs.filter(r => ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state)).length;
  const active = runningCount > 0 || runtime.pendingAlgorithms > 0;

  const validSelected = project.selected.filter(code => points(code).length > 0);

  $('selectedStat').textContent = project.selected.length;
  $('runningStat').textContent = runningCount;
  $('packetsStat').textContent = runtime.runs.reduce((n, r) => n + r.published, 0).toLocaleString();
  $('bytesStat').innerHTML = `${bytes(runtime.runs.reduce((n, r) => n + r.bytes, 0))} <span style="color:var(--text-faint); font-size:10px;">/ 失败 ${runtime.runs.reduce((n, r) => n + r.failures, 0)}</span>`;

  $('brokerStatus').textContent = runtime.connected ? '已连接 (mock)' : runningCount ? '重连中' : '未连接 (mock)';
  const brokerDot = $('brokerDot');
  if (brokerDot) brokerDot.className = 'status-dot ' + (runtime.connected ? 'active' : runningCount ? 'warning' : '');

  $('connectBroker').hidden = runtime.connected;
  $('connectBroker').disabled = busy || active;
  $('disconnectBroker').hidden = !runtime.connected && !runningCount;

  $('startCount').textContent = validSelected.length;
  $('startSelected').disabled = busy || !validSelected.some(c => !running(c));
  $('stopAll').disabled = !active;

  $('footerStatus').textContent = runningCount ? `${runningCount} 路采集器高速推流中` : runtime.connected ? 'MQTT Broker 已就绪 (mock/mock)' : '等待连接 MQTT Broker';

  document.querySelectorAll('[data-run-code]').forEach(el => {
    const r = runtime.runs.find(r => r.code === senderCode(el.dataset.runCode));
    el.innerHTML = r ? stateBadge(r) : '';
  });

  $('runsTable').innerHTML = runtime.runs.length ? runtime.runs.map(r => `
    <tr>
      <td><strong>${escapeHtml(r.code)}</strong>${r.error ? `<small style="color:var(--negative)">${escapeHtml(r.error)}</small>` : ''}</td>
      <td>${stateBadge(r)}</td>
      <td class="mono" style="color:var(--text);">${r.published}</td>
      <td class="mono" style="color:${r.failures ? 'var(--negative)' : 'var(--text-muted)'};">${r.failures}</td>
      <td style="font-size:10px; color:var(--text-muted);">${r.lastSentAt ? new Date(r.lastSentAt).toLocaleTimeString() : '—'}</td>
    </tr>
  `).join('') : '<tr><td colspan="5" style="color:var(--text-muted); text-align:center; padding:12px;">尚无运行推流记录</td></tr>';

  $('logs').innerHTML = runtime.logs.length ? runtime.logs.map(l => `
    <div class="log-line ${escapeHtml(l.level)}"><time>${new Date(l.at).toLocaleTimeString()}</time>${l.code ? '[' + escapeHtml(l.code) + '] ' : ''}${escapeHtml(l.message)}</div>
  `).join('') : '连接 MQTT 后，运行调度与推流事件将在此流式打印...';

  lockEditor();
  window.lab?.updateFooter();
}

async function refreshStatus() {
  try {
    runtime = await api('/simulations/status');
    updateRuntime();
  } catch {
    $('footerStatus').textContent = '模拟后台服务不可达';
    $('brokerStatus').textContent = '未知';
    runtime.connected = false;
    $('startSelected').disabled = true;
    $('startOne').disabled = true;
    $('sendOnce').disabled = true;
  }
}

/* 高精度数字示波器绘图 (精密仪器白底 #f8fafc + 细分刻度网格 + 高对比工程蓝波形 #0284c7) */
function drawWave(values, pointCode) {
  const canvas = $('waveform');
  if (!canvas) return;
  const ctx = canvas.getContext('2d');
  const w = canvas.width, h = canvas.height;

  // 示波器精密冷白底色
  ctx.fillStyle = '#f8fafc';
  ctx.fillRect(0, 0, w, h);

  // 精密网格线 (每 30px 一格)
  ctx.strokeStyle = '#e2e8f0';
  ctx.lineWidth = 0.8;
  for (let x = 0; x <= w; x += 30) { ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke(); }
  for (let y = 0; y <= h; y += 22) { ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); }

  // 中心十字刻度准星 (带微细虚线)
  ctx.strokeStyle = '#cbd5e1';
  ctx.lineWidth = 1;
  ctx.setLineDash([2, 4]);
  ctx.beginPath(); ctx.moveTo(0, h / 2); ctx.lineTo(w, h / 2); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(w / 2, 0); ctx.lineTo(w / 2, h); ctx.stroke();
  ctx.setLineDash([]);

  if (!values.length) {
    ctx.fillStyle = '#94a3b8';
    ctx.font = '11px ui-monospace, monospace';
    ctx.textAlign = 'center';
    ctx.fillText('STANDBY · 等待生成或点选测点接收波形', w / 2, h / 2 + 4);
    ctx.textAlign = 'left';
    $('scopePointName').textContent = 'CH-1: 待命';
    $('scopeMetrics').textContent = 'Vpp: -- / RMS: --';
    return;
  }

  const view = values.slice(0, Math.min(values.length, 1000));
  let min = Math.min(...view), max = Math.max(...view);
  if (max === min) { min -= 1; max += 1; }
  const vpp = max - min;
  const rms = Math.sqrt(view.reduce((acc, v) => acc + v * v, 0) / view.length);

  // 高精度工程蓝描边与微环境光
  ctx.shadowColor = 'rgba(2, 132, 199, 0.25)';
  ctx.shadowBlur = 3;
  ctx.strokeStyle = '#0284c7';
  ctx.lineWidth = 1.75;
  ctx.beginPath();
  view.forEach((v, i) => {
    const x = 8 + i / (Math.max(view.length - 1, 1)) * (w - 16);
    const y = h - 16 - (v - min) / (max - min) * (h - 32);
    if (i === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
  });
  ctx.stroke();

  // 清除发光影响后续绘制
  ctx.shadowBlur = 0;

  // 示波器 OSD 实时测量数据指标
  $('scopePointName').textContent = pointCode ? `CH-1: ${pointCode}` : 'CH-1';
  $('scopeMetrics').textContent = `Vpp: ${vpp.toFixed(2)} | RMS: ${rms.toFixed(2)} | MAX: ${max.toFixed(2)}`;
}

function packetSummary(packet) {
  const body = { ...packet.payload };
  body.values = body.values.map(row => row.length > 6 ? [...row.slice(0, 6), `… 共 ${row.length} 点`] : row);
  if (body.timestamps?.length > 6) body.timestamps = [...body.timestamps.slice(0, 6), `… 共 ${body.timestamps.length} 点`];
  return JSON.stringify(body, null, 2);
}

/* 异常注入逻辑 */
function injectAnomaly(type) {
  const cfg = config(currentCode);
  if (!cfg) { toast('请先选择一个采集来源', true); return; }
  let s = cfg.signals.find(s => s.code === currentPoint);
  if (!s && cfg.signals.length) {
    s = cfg.signals[0];
    currentPoint = s.code;
  }
  if (!s) { toast('当前采集器无有效测点', true); return; }

  switch (type) {
    case 'shock':
      s.kind = 'sine';
      s.amplitude = (s.amplitude || 1) * 4;
      s.offset = (s.offset || 0) + 1.5;
      toast(`💥 测点 ${currentPoint} 已注入 [振动超标冲击]: 幅值增至 ${s.amplitude.toFixed(2)}`);
      break;
    case 'unbalance':
      s.kind = 'constant';
      s.offset = 0.05;
      toast(`⚡ 测点 ${currentPoint} 已注入 [三相缺相断线]: 设定值近零`);
      break;
    case 'leak':
      s.kind = 'drift';
      s.offset = Math.max(0, (s.offset || 10) * 0.45);
      toast(`💨 测点 ${currentPoint} 已注入 [压力泄漏]: 偏置直降 55%`);
      break;
    case 'zero':
      s.kind = 'constant';
      s.offset = 0;
      toast(`⚪ 测点 ${currentPoint} 已注入 [断线归零]`);
      break;
    case 'restore':
      const ps = points(currentCode);
      const idx = ps.findIndex(p => p.code === currentPoint);
      if (idx >= 0) {
        Object.assign(s, defaultSignal(ps[idx], cfg.type, idx));
        toast(`↺ 测点 ${currentPoint} 已恢复标准基准`);
      }
      break;
  }
  persist();
  renderSignal();
  invalidatePreview();
  setTimeout(() => { if ($('previewBtn')) $('previewBtn').click(); }, 80);
}

$('injectShock').onclick = () => injectAnomaly('shock');
$('injectUnbalance').onclick = () => injectAnomaly('unbalance');
$('injectLeak').onclick = () => injectAnomaly('leak');
$('injectZero').onclick = () => injectAnomaly('zero');
$('injectRestore').onclick = () => injectAnomaly('restore');

/* 预置场景载入逻辑 */
$('applyPresetBtn').onclick = () => {
  const scenario = $('scenarioPreset').value;
  if (!collectors().length) {
    toast('请先载入基线或读取资产', true);
    return;
  }
  switch (scenario) {
    case 'normal':
      project.selected = collectors().filter(c => points(c.code).length > 0).map(c => c.code);
      collectors().forEach(c => {
        const cfg = config(c.code);
        cfg.samples = c.type === 'daq' ? (c.code.includes('200K') ? 20000 : 1000) : 16;
        cfg.intervalUs = c.type === 'daq' ? (c.code.includes('200K') ? 5 : 100) : 50000;
        cfg.publishMs = c.type === 'daq' ? 100 : 1000;
        cfg.jitter = 0;
        cfg.signals.forEach((s, i) => {
          const p = points(c.code)[i];
          if (p) Object.assign(s, defaultSignal(p, c.type, i));
        });
      });
      toast('🟢 场景 1: 全厂采集器平稳运转基线已载入');
      break;
    case 'h202_warn':
      const h202Collector = collectors().find(c => c.code.includes('CAB05_R01')) || collectors()[0];
      project.selected = [h202Collector.code];
      currentCode = h202Collector.code;
      const cfgH202 = config(currentCode);
      cfgH202.signals.forEach(s => {
        if (s.code.includes('ACC')) { s.amplitude = 4.2; s.offset = 1.0; }
        if (s.code.includes('CUR_U')) { s.amplitude = 14.5; }
      });
      toast('🟡 场景 2: H202 供料戽斗振动异常抬升 (+300%)');
      break;
    case 'v126_leak':
      const casCollector = collectors().find(c => c.code.includes('CAB01') || c.code.includes('CAS') || c.code.includes('PLC_FLOOR_02')) || collectors()[0];
      project.selected = [casCollector.code];
      currentCode = casCollector.code;
      const cfgCas = config(currentCode);
      cfgCas.signals.forEach(s => {
        if (s.code.includes('PRESSURE') || s.code.includes('P_') || s.code.includes('V126')) { s.offset = 240; }
        if (s.code.includes('AE')) { s.amplitude = 1.8; s.offset = 0.5; }
      });
      toast('🔴 场景 3: 压空缓冲罐 V126 压力泄漏告警');
      break;
    case 'plc_loss':
      const plcColls = collectors().filter(c => c.type === 'plc' && points(c.code).length > 0);
      project.selected = plcColls.map(c => c.code);
      plcColls.forEach(c => {
        const cfg = config(c.code);
        cfg.samples = 16;
        cfg.intervalUs = 50000;
        cfg.jitter = 0.4;
        cfg.publishMs = 2000;
      });
      toast('⚪ 场景 4: PLC 楼层数据 40% 抖动延迟');
      break;
    default:
      toast('请先选择一个预置演练场景');
      return;
  }
  persist();
  renderProject();
  setTimeout(() => { if ($('previewBtn')) $('previewBtn').click(); }, 120);
};

/* 项目设置对话框 */
function openSettings() {
  if (anyRunning()) { toast('请先停止全部推流', true); return; }
  $('settingName').value = project.name;
  $('settingBase').value = project.platform.baseUrl;
  $('settingToken').value = secret().bearerToken;
  $('settingCollectorsPath').value = project.platform.collectorsPath;
  $('settingPointsPath').value = project.platform.pointsPath;
  $('settingMapping').value = JSON.stringify(project.platform.mapping, null, 2);
  $('settingHost').value = project.broker.host;
  $('settingPort').value = project.broker.port;
  $('settingUser').value = project.broker.username;
  $('settingPassword').value = secret().password;
  $('settingTopic').value = project.topicTemplate;
  $('settingError').textContent = '';
  $('settings').showModal();
}

$('projectSettings').onclick = openSettings;
$('emptySetup').onclick = openSettings;
$('closeSettings').onclick = () => $('settings').close();

$('settingsForm').onsubmit = async event => {
  event.preventDefault();
  try {
    const mapping = JSON.parse($('settingMapping').value);
    const base = new URL($('settingBase').value);
    const topic = $('settingTopic').value.trim();
    if (!topic.includes('{collectorCode}')) throw Error('Topic 须包含 {collectorCode}');

    if (runtime.connected) await api('/brokers/disconnect', {});
    project.name = $('settingName').value.trim();
    project.platform = {
      baseUrl: $('settingBase').value.trim(),
      collectorsPath: $('settingCollectorsPath').value.trim(),
      pointsPath: $('settingPointsPath').value.trim(),
      mapping
    };
    project.broker = {
      host: $('settingHost').value.trim(),
      port: Number($('settingPort').value),
      username: $('settingUser').value,
      tls: false
    };
    credentials.set(project.id, { bearerToken: $('settingToken').value, password: $('settingPassword').value });
    project.topicTemplate = topic;
    persist();
    invalidatePreview();
    $('settings').close();
    runtime = await api('/simulations/status');
    renderProject();
    toast('设置已保存');
  } catch (e) {
    $('settingError').textContent = e.message;
  }
};

/* 读取资产 (从主系统 18880 同步真实资产) */
$('loadAssets').onclick = () => action(async () => {
  notice('正在连接主系统 18880 读取真实采集器与测点…');
  assetReadState.set(project.id, 'loading');
  renderAssetState();
  let loaded;
  try {
    loaded = await api('/platforms/load', { ...project.platform, bearerToken: secret().bearerToken });
    project.assetSource = platformSignature();
    assetReadState.set(project.id, 'verified');
    const oldConfigs = project.configs;
    project.assets = loaded;
    project.configs = {};
    for (const c of loaded.collectors) {
      const old = oldConfigs[c.code];
      const ps = points(c.code);
      const compatible = old && old.type === c.type;
      project.configs[c.code] = compatible
        ? { ...old, signals: ps.map((p, i) => old.signals.find(s => s.code === p.code) || defaultSignal(p, c.type, i)) }
        : config(c.code);
    }
    project.selected = loaded.collectors.filter(c => points(c.code).length > 0).map(c => c.code);
    currentCode = loaded.collectors[0]?.code || null;
    persist();
    invalidatePreview();
    renderProject();
    notice('');
    toast(`🎉 成功同步主系统 ${loaded.collectors.length} 台采集器、${loaded.points.length} 个真实测点！`);
  } catch (error) {
    assetReadState.set(project.id, 'failed');
    renderAssetState();
    notice(`主系统 18880 暂未连接 (${error.message})，已为您保留出厂 13 流 508 测点生产基线供正常调测。`);
    toast('主系统未连接，继续使用离线生产基线', true);
  }
}, $('loadAssets'));

/* 载入出厂全量 13 采集流与 508 测点生产基线 */
async function loadProductionBaseline() {
  action(async () => {
    notice('正在载入全量 13 采集来源与 508 测点生产基线…');
    const resp = await fetch('/baseline_assets.json');
    if (!resp.ok) throw new Error('基线文件未找到');
    const data = await resp.json();
    project.assetSource = 'baseline';
    project.assets = {
      loadedAt: Date.now(),
      collectors: data.collectors,
      points: data.points
    };
    project.configs = {};
    for (const c of data.collectors) {
      project.configs[c.code] = config(c.code);
    }
    // 默认只选中拥有物理测点的有效采集器 (排除 0 测点的 PLC_FLOOR_03)
    project.selected = data.collectors.filter(c => points(c.code).length > 0).map(c => c.code);
    currentCode = data.collectors[0].code;
    currentPoint = null;
    assetReadState.set(project.id, 'verified');
    persist();
    invalidatePreview();
    renderProject();
    notice('');
    toast('✅ 13 采集来源 (8 DAQ + 5 PLC) 与 508 物理测点生产基线载入就绪！');
    setTimeout(() => {
      if (currentCode && $('previewBtn') && !latestPacket) {
        $('previewBtn').click();
      }
    }, 120);
  });
}

$('demoBtn').onclick = loadProductionBaseline;
const loadBaselineBtn = $('loadBaselineBtn');
if (loadBaselineBtn) loadBaselineBtn.onclick = loadProductionBaseline;

/* 全选 / 取消有效采集器 */
$('allCollectorsBtn').onclick = () => {
  project.selected = collectors().filter(c => points(c.code).length > 0).map(c => c.code);
  persist();
  renderList();
};
$('noCollectorsBtn').onclick = () => {
  project.selected = [];
  persist();
  renderList();
};

/* MQTT 连接 / 断开 */
$('connectBroker').onclick = () => action(async () => {
  await api('/brokers/connect', { ...project.broker, password: secret().password });
  await refreshStatus();
  toast('⚡ MQTT Broker 连接成功 (mock/mock)');
}, $('connectBroker'));

$('disconnectBroker').onclick = () => action(async () => {
  await api('/brokers/disconnect', {});
  await refreshStatus();
  toast('已断开 MQTT 连接并停止全部推流');
}, $('disconnectBroker'));

/* 采集器切换 */
$('collectorList').onclick = event => {
  const checkbox = event.target.closest('[data-check]');
  if (checkbox) {
    const code = checkbox.dataset.check;
    project.selected = project.selected.filter(c => c !== code);
    if (checkbox.checked) project.selected.push(code);
    persist();
    renderList();
    return;
  }
  const row = event.target.closest('[data-code]');
  if (row) {
    currentCode = row.dataset.code;
    currentPoint = null;
    invalidatePreview();
    renderList();
    renderEditor();
    setTimeout(() => { if ($('previewBtn')) $('previewBtn').click(); }, 80);
  }
};

$('search').oninput = renderList;
document.querySelectorAll('[data-filter]').forEach(button => button.onclick = () => {
  filter = button.dataset.filter;
  document.querySelectorAll('[data-filter]').forEach(b => b.classList.toggle('active', b === button));
  renderList();
});

$('selectVisible').onchange = e => {
  const codes = filtered().filter(c => c.type !== 'unsupported' && points(c.code).length > 0).map(c => c.code);
  project.selected = project.selected.filter(c => !codes.includes(c));
  if (e.target.checked) project.selected.push(...codes);
  persist();
  renderList();
};

for (const key of ['samples', 'intervalUs', 'publishMs', 'count', 'jitter']) {
  $(key).onchange = e => {
    if (running(currentCode)) return;
    const value = Number(e.target.value);
    if (!Number.isFinite(value) || e.target.value === '') { renderEditor(); return; }
    const cfg = config(currentCode);
    cfg[key] = key === 'jitter' ? value / 100 : value;

    // 连续 DAQ 自动保持微秒等式：点数 × 采样间隔 = 上报周期 (μs)
    if (cfg.type === 'daq') {
      if (key === 'samples' || key === 'intervalUs') {
        cfg.publishMs = Math.max(10, Math.round(cfg.samples * cfg.intervalUs / 1000));
        $('publishMs').value = cfg.publishMs;
      } else if (key === 'publishMs') {
        cfg.samples = Math.max(1, Math.round(cfg.publishMs * 1000 / cfg.intervalUs));
        $('samples').value = cfg.samples;
      }
    } else if (cfg.type === 'plc') {
      const spanUs = Math.ceil((cfg.samples - 1) * cfg.intervalUs * (1 + cfg.jitter));
      if (spanUs >= cfg.publishMs * 1000) {
        cfg.publishMs = Math.ceil((spanUs + 50000) / 1000);
        $('publishMs').value = cfg.publishMs;
      }
    }

    persist();
    timingHint();
    invalidatePreview();
  };
}

/* 测点选择与修改 (点击测点即联动示波器) */
$('pointsTable').onclick = e => {
  const row = e.target.closest('[data-point]');
  if (!row || e.target.matches('input,select')) return;
  currentPoint = row.dataset.point;
  renderPoints();
  if (latestPacket?.payload?.fields && latestPacket.payload.values) {
    const fIdx = latestPacket.payload.fields.indexOf(currentPoint);
    if (fIdx >= 0) {
      drawWave(latestPacket.payload.values[fIdx], currentPoint);
      $('chartMeta').textContent = `${latestPacket.payload.values[fIdx].length} 采样点 (${currentPoint})`;
    } else {
      setTimeout(() => { if ($('previewBtn')) $('previewBtn').click(); }, 50);
    }
  }
};

$('pointsTable').onchange = e => {
  if (running(currentCode)) return;
  const cfg = config(currentCode);
  if (e.target.dataset.pointCheck) {
    const s = cfg.signals.find(s => s.code === e.target.dataset.pointCheck);
    if (s) s.enabled = e.target.checked;
  }
  if (e.target.dataset.kind) {
    currentPoint = e.target.dataset.kind;
    const s = cfg.signals.find(s => s.code === currentPoint);
    if (s) s.kind = e.target.value;
  }
  persist();
  invalidatePreview();
  renderPoints();
};

$('signalFields').onchange = e => {
  if (!e.target.dataset.signalField || running(currentCode)) return;
  const value = Number(e.target.value);
  if (!Number.isFinite(value) || e.target.value === '') { renderSignal(); return; }
  config(currentCode).signals.find(s => s.code === currentPoint)[e.target.dataset.signalField] = value;
  persist();
  invalidatePreview();
};

$('allPoints').onclick = () => { config(currentCode).signals.forEach(s => s.enabled = true); persist(); renderPoints(); invalidatePreview(); };
$('noPoints').onclick = () => { config(currentCode).signals.forEach(s => s.enabled = false); persist(); renderPoints(); invalidatePreview(); };
$('copySignal').onclick = () => {
  const cfg = config(currentCode), source = cfg.signals.find(s => s.code === currentPoint);
  if (!source) return;
  cfg.signals = cfg.signals.map(s => s.enabled ? { ...source, code: s.code, enabled: true } : s);
  persist();
  renderPoints();
  invalidatePreview();
  toast('已将当前信号规则应用至全部启用测点');
};

/* 预览与发包 */
$('previewBtn').onclick = () => action(async () => {
  latestPacket = await api('/simulations/preview', buildRun(currentCode));
  $('packetPreview').textContent = packetSummary(latestPacket);
  $('topicPreview').textContent = latestPacket.topic;
  
  let channelIdx = 0;
  if (currentPoint && latestPacket.payload.fields) {
    const idx = latestPacket.payload.fields.indexOf(currentPoint);
    if (idx >= 0) channelIdx = idx;
  }
  const channelName = latestPacket.payload.fields[channelIdx] || currentPoint;
  const values = latestPacket.payload.values[channelIdx] || [];
  drawWave(values, channelName);
  $('chartMeta').textContent = `${values.length} 采样点 (${channelName})`;
  $('downloadPacket').disabled = false;
}, $('previewBtn'));

$('downloadPacket').onclick = () => {
  if (latestPacket) download('packet-' + currentCode + '.json', latestPacket);
};

const copyBtn = $('copyJsonBtn');
if (copyBtn) {
  copyBtn.onclick = () => {
    const text = $('packetPreview').textContent;
    if (!text || text.includes('选择采集来源并点击')) {
      toast('暂无已生成的报文内容', true);
      return;
    }
    navigator.clipboard.writeText(text).then(() => {
      toast('已复制 JSON 报文到剪贴板');
    }).catch(() => {
      toast('复制失败，请手动选择复制', true);
    });
  };
}

/* 核心启动逻辑：自动连接 MQTT，过滤掉无测点的采集器，确保 0 失败率 */
async function startCodes(codes, once) {
  if (!runtime.connected) {
    notice('正在自动连接 MQTT Broker (127.0.0.1:1883 mock/mock)...');
    try {
      await api('/brokers/connect', { ...project.broker, password: secret().brokerPassword });
      await refreshStatus();
    } catch (e) {
      throw Error('MQTT 连接失败: ' + e.message + '，请确保 Broker 已启动并在设置中核对');
    }
  }
  const valid = codes.filter(code => {
    const ps = points(code);
    const enabledSignals = config(code)?.signals.filter(s => s.enabled) || [];
    return ps.length > 0 && enabledSignals.length > 0 && !running(code);
  });
  if (!valid.length) throw Error('没有可启动的有效采集器（所选采集器均已在推流或无启用测点）');
  await api('/simulations/start', { collectors: valid.map(code => buildRun(code, once ? 1 : undefined)) });
  await refreshStatus();
  toast(once ? '已点发单包数据' : '已成功启动 ' + valid.length + ' 台采集器持续推流！');
}

$('sendOnce').onclick = () => action(() => startCodes([currentCode], true), $('sendOnce'));
$('startOne').onclick = () => action(() => startCodes([currentCode], false), $('startOne'));
$('startSelected').onclick = () => action(() => startCodes(project.selected, false), $('startSelected'));
$('stopOne').onclick = () => action(async () => {
  await api('/simulations/stop', { codes: [senderCode(currentCode)] });
  await refreshStatus();
  toast('已停止 ' + currentCode);
}, $('stopOne'));

$('stopAll').onclick = () => action(async () => {
  await api('/simulations/stop', { codes: [] });
  await refreshStatus();
  toast('已全部停止推流');
}, $('stopAll'));

if ($('exportLogs')) $('exportLogs').onclick = () => download('fieldlab-events.json', runtime.logs);
$('exportBtn').onclick = () => download('fieldlab-projects.json', { version: 1, activeId: project.id, projects });
$('importBtn').onclick = () => $('importFile').click();

// 实时微秒时钟指示器 (μs)
setInterval(() => {
  const liveEl = $('liveMicros');
  if (liveEl) {
    const nowUs = Date.now() * 1000;
    liveEl.textContent = nowUs.toLocaleString() + ' μs';
  }
}, 200);

// 初始化：如果尚无资产，则自动静默载入基线
if (!project.assets || !project.assets.collectors?.length) {
  loadProductionBaseline();
} else {
  renderProject();
  setTimeout(() => {
    if (currentCode && $('previewBtn') && !latestPacket) $('previewBtn').click();
  }, 120);
  refreshStatus();
}

setInterval(refreshStatus, 2000);
