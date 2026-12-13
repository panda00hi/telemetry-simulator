'use strict';
const $ = id => document.getElementById(id);
const escapeHtml = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const STORAGE = 'fieldlab.projects.v1';
const UI_STATE_STORAGE = 'fieldlab.ui.v1';

function loadUiState() {
  try {
    const raw = JSON.parse(localStorage.getItem(UI_STATE_STORAGE));
    return raw && typeof raw === 'object' ? raw : {};
  } catch {
    return {};
  }
}

function saveUiState(patch) {
  try {
    const next = { ...loadUiState(), ...patch };
    localStorage.setItem(UI_STATE_STORAGE, JSON.stringify(next));
  } catch {
    // ignore storage quota errors
  }
}

window.fieldlabUiState = { load: loadUiState, save: saveUiState };

function copyTextToClipboard(text, successMsg = '已复制到剪贴板') {
  if (!text) {
    toast('暂无可复制内容', true);
    return;
  }
  const fallbackCopy = () => {
    try {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed';
      ta.style.top = '-9999px';
      ta.style.left = '-9999px';
      document.body.appendChild(ta);
      ta.select();
      const ok = document.execCommand('copy');
      document.body.removeChild(ta);
      if (ok) toast(successMsg);
      else toast('复制失败，请手动选择复制', true);
    } catch {
      toast('复制失败，请手动选择复制', true);
    }
  };
  if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
    navigator.clipboard.writeText(text).then(() => toast(successMsg)).catch(fallbackCopy);
  } else {
    fallbackCopy();
  }
}
window.copyTextToClipboard = copyTextToClipboard;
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

// 自动对齐 wd-process 真实 REST 列表接口规范 (带 /list) 并深度净化旧缓存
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
  // 迁移旧版 PLC (PLC_FLOOR_02..06 / 单路 PLC_MAIN) 缓存至最新 8 子系统 PLC 采集器
  const legacyPlcCodes = new Set(['PLC_MAIN', 'PLC_FLOOR_02', 'PLC_FLOOR_03', 'PLC_FLOOR_04', 'PLC_FLOOR_05', 'PLC_FLOOR_06']);
  const subsystemPlcCodes = ['PLC_CNFS', 'PLC_OAFS', 'PLC_ACFS', 'PLC_WSFS', 'PLC_RSFS', 'PLC_FILT', 'PLC_FTGT', 'PLC_CAS'];
  const hasLegacyPlcCollector = p.assets?.collectors?.some(c => legacyPlcCodes.has(c.code));
  if (hasLegacyPlcCollector) {
    // 重置旧资产缓存，启动时自动载入最新 16 流 (8 DAQ + 8 子系统 PLC) 基线
    p.assets = null;
  }
  if (Array.isArray(p.selected)) {
    const migratedSelected = [];
    let addedSubsystemPlcs = false;
    for (const code of p.selected) {
      if (legacyPlcCodes.has(code)) {
        if (!addedSubsystemPlcs) {
          for (const plcCode of subsystemPlcCodes) {
            if (!migratedSelected.includes(plcCode)) migratedSelected.push(plcCode);
          }
          addedSubsystemPlcs = true;
        }
      } else if (!migratedSelected.includes(code)) {
        migratedSelected.push(code);
      }
    }
    p.selected = migratedSelected;
  }
  if (p.configs) {
    for (const legacyCode of legacyPlcCodes) {
      if (p.configs[legacyCode]) {
        delete p.configs[legacyCode];
      }
    }
  }

  // 仅在采集器配置缺失采样参数时补充默认规范，严格保留用户的自定义编辑（如开发调测降采样点数或低频PLC周期）
  if (p.configs) {
    for (const [code, cfg] of Object.entries(p.configs)) {
      if (cfg.type === 'daq') {
        const is200K = code.includes('200K');
        if (cfg.publishMs == null) cfg.publishMs = 1000;
        if (cfg.samples == null) cfg.samples = is200K ? 200000 : 10000;
        if (cfg.intervalUs == null) cfg.intervalUs = is200K ? 5 : 100;
      } else if (cfg.type === 'plc') {
        if (cfg.publishMs == null) cfg.publishMs = 50;
        if (cfg.samples == null) cfg.samples = 1;
        if (cfg.intervalUs == null) cfg.intervalUs = 50000;
        if (cfg.jitter == null) cfg.jitter = 0;
      }
    }
  }
}

let project = projects.find(p => p.id === activeId) || projects[0];
window.project = project;
window.secret = secret;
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

let noticeTimer;
function notice(message, bad = false) {
  const el = $('notice');
  if (!el) return;
  clearTimeout(noticeTimer);
  const textEl = $('noticeText');
  if (textEl) textEl.textContent = message || '';
  else el.textContent = message || '';
  el.className = 'local-notice' + (bad ? ' bad' : '');
  el.hidden = !message;
  if (message) {
    const isLoading = !bad && (message.endsWith('…') || message.endsWith('...'));
    if (!isLoading) {
      noticeTimer = setTimeout(() => {
        el.hidden = true;
      }, 8000);
    }
  }
}

if ($('noticeCloseBtn')) {
  $('noticeCloseBtn').onclick = () => notice('');
}

function persist() {
  window.project = project;
  window.secret = secret;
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
  if (!credentials.has(project.id)) {
    credentials.set(project.id, { bearerToken: '', password: 'mock', brokerPassword: 'mock', userEntered: false });
  }
  const cred = credentials.get(project.id);
  if (!cred.userEntered && (!cred.password || cred.password === 'wd')) {
    cred.password = 'mock';
  }
  cred.brokerPassword = cred.password;
  return cred;
}

function isLoopbackHost(host) {
  const h = String(host || '').trim().toLowerCase();
  return h === '127.0.0.1' || h === 'localhost' || h === '[::1]' || h === '::1';
}

function ensureBrokerPasswordReady() {
  const cred = secret();
  const user = String(project.broker?.username || '').trim();
  const needsReenter = user && (user !== 'mock' || !isLoopbackHost(project.broker?.host));
  if (needsReenter && !cred.userEntered) {
    openSettings();
    if ($('settingPassword')) $('settingPassword').value = '';
    if ($('settingError')) {
      $('settingError').textContent = '页面刷新后密码不会保存在本地，请重新填写当前 Broker 的密码并保存后再连接';
    }
    throw Error('请先在设置中重新填写 MQTT 密码并保存（刷新页面后密码需重新输入）');
  }
}
function expectedBrokerUri() {
  const h = String(project.broker?.host || '').trim();
  const formattedHost = h.includes(':') && !h.startsWith('[') ? `[${h}]` : h;
  return `${project.broker?.tls ? 'ssl' : 'tcp'}://${formattedHost}:${project.broker?.port}`;
}

function formatBrokerLabel(uri) {
  if (!uri) return `${project.broker?.host || ''}:${project.broker?.port || ''}`;
  return String(uri).replace(/^(tcp|ssl):\/\//i, '');
}

window.fieldlabEnsureBrokerPassword = ensureBrokerPasswordReady;
window.fieldlabExpectedBrokerUri = expectedBrokerUri;
window.fieldlabFormatBroker = formatBrokerLabel;

function collectors() { return project.assets?.collectors || []; }
function points(code) {
  const c = collectors().find(c => c.code === code);
  return (project.assets?.points || []).filter(p => p.collectorId === c?.id || p.collectorCode === code);
}
function currentCollector() { return collectors().find(c => c.code === currentCode); }
function senderCode(code) { return project.configs[code]?.senderCode || code; }
function resolveCollectorByRunCode(runCode) {
  return collectors().find(c => c.code === runCode || senderCode(c.code) === runCode) || null;
}
function running(code) { return runtime.runs.some(r => r.code === senderCode(code) && ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state)); }
function activeImportLoopCount() {
  return Math.max(
    window.fieldlabImportLoops?.getStatus?.().runningCount || 0,
    Number(runtime.packetLoopRunningCount) || 0
  );
}
function anyRunning() {
  return runtime.runs.some(r => ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state))
    || runtime.pendingAlgorithms > 0
    || !!(runtime.algoLoop && runtime.algoLoop.running)
    || activeImportLoopCount() > 0;
}

function defaultSignal(point, type, index) {
  const code = point.code.toUpperCase();
  const isBool = /bool/i.test(point.dataType) || /RUN|STATUS|FLAG|BOOL/.test(code);
  const isInt = /int/i.test(point.dataType);
  const counter = /TOTAL|COUNT/.test(code);
  let kind, offset, amplitude, noise, min = 0, max = 1, step = 1, period = 10;

  if (isBool) {
    kind = 'toggle';
    offset = 0;
    min = 0;
    max = 1;
    amplitude = 1;
    noise = 0;
  } else if (isInt) {
    const isSwitch = /风机|切换|编号|位|状态/.test(point.name || '') || /R0068|R0069|R0070|R0071|R0072|R0073|R0208|R0346/.test(code);
    if (isSwitch) {
      kind = 'toggle';
      offset = 0;
      min = 0;
      max = 1;
      amplitude = 1;
      noise = 0;
      period = 10;
    } else {
      kind = 'drift';
      offset = /TEMP/.test(code) ? 55 : /SPEED|SPD/.test(code) ? 1480 : /CUR|I_/.test(code) ? 8 : /VOL|V_/.test(code) ? 220 : /PRESSURE|P_/.test(code) ? 650 : 10;
      amplitude = 5;
      noise = 0;
      period = 20;
    }
  } else if (counter) {
    kind = 'counter';
    offset = 1000;
    amplitude = 0;
    noise = 0;
  } else {
    kind = type === 'daq' ? 'sine' : 'drift';
    offset = /TEMP/.test(code) ? 55 : /SPEED|SPD/.test(code) ? 1480 : /CUR|I_/.test(code) ? 8.2 : /VOL|V_/.test(code) ? 220 : /PRESSURE|P_/.test(code) ? 650 : 0.35;
    amplitude = type === 'daq' ? (/CUR/.test(code) ? 2.5 : /VOL/.test(code) ? 10 : 0.25) : 3;
    noise = 0.02;
  }

  return {
    code: point.code,
    dataType: point.dataType || (isBool ? 'boolean' : isInt ? 'integer' : 'float'),
    enabled: true,
    kind,
    offset,
    amplitude,
    frequency: 50,
    phase: type === 'daq' ? -120 * (index % 3) : 0,
    noise,
    min,
    max,
    step,
    period
  };
}

function config(code) {
  const c = collectors().find(c => c.code === code);
  if (!c) return null;
  const ps = points(code);
  if (!project.configs[code]) {
    const is200K = c.code.includes('200K');
    project.configs[code] = {
      type: c.type,
      senderCode: c.code,
      samples: c.type === 'daq' ? (is200K ? 200000 : 10000) : 1,
      intervalUs: c.type === 'daq' ? (is200K ? 5 : 100) : 50000,
      publishMs: c.type === 'daq' ? 1000 : 50,
      jitter: 0,
      count: 0,
      signals: ps.map((p, i) => defaultSignal(p, c.type, i))
    };
  } else {
    // 自愈与补齐：如果旧配置缺失 dataType，或者 integer/boolean 测点保留了带小数的旧信号配置，自动升级
    project.configs[code].signals.forEach((s, i) => {
      const p = ps.find(pt => pt.code === s.code) || ps[i];
      if (p) {
        if (!s.dataType) s.dataType = p.dataType;
        if ((p.dataType === 'integer' || p.dataType === 'boolean') && s.noise > 0) {
          const fresh = defaultSignal(p, c.type, i);
          s.kind = fresh.kind;
          s.noise = 0;
          s.min = fresh.min;
          s.max = fresh.max;
          s.dataType = fresh.dataType;
        }
      }
    });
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
  $('brokerAddress').textContent = (project.broker.tls ? 'TLS · ' : '') + project.broker.host + ':' + project.broker.port;
  renderAssetState();
  renderList();
  renderEditor();
  updateRuntime();
  window.lab?.syncProject();
}

function renderList() {
  const allCollectors = collectors();
  const daqCount = allCollectors.filter(c => c.type === 'daq').length;
  const plcCount = allCollectors.filter(c => c.type === 'plc').length;
  const fAll = document.querySelector('[data-filter="all"]');
  const fDaq = document.querySelector('[data-filter="daq"]');
  const fPlc = document.querySelector('[data-filter="plc"]');
  if (fAll) fAll.textContent = `全部 (${allCollectors.length})`;
  if (fDaq) fDaq.textContent = `DAQ 板卡 (${daqCount})`;
  if (fPlc) fPlc.textContent = `PLC (${plcCount})`;

  const list = filtered();
  $('collectorCount').textContent = allCollectors.length;
  $('totalCollectorsStat').textContent = allCollectors.length;
  $('collectorList').innerHTML = list.length ? list.map(c => {
    const n = points(c.code).length;
    const isRun = running(c.code);
    const disabled = c.type === 'unsupported' || n === 0;
    const isCur = c.code === currentCode;
    const isChecked = project.selected.includes(c.code);
    return `<div class="bus-card ${isCur ? 'active-editor' : ''} ${isRun ? 'is-running' : ''}" data-code="${escapeHtml(c.code)}" tabindex="0" role="button">
      <input type="checkbox" data-check="${escapeHtml(c.code)}" ${isChecked ? 'checked' : ''} ${disabled ? 'disabled' : ''}>
      <div class="bus-card-info">
        <span class="bus-card-name">${escapeHtml(c.name || c.code)}</span>
        <div class="bus-card-sub">
          <span>${escapeHtml(c.code)}</span>
          <div style="display:flex; align-items:center; gap:4px;">
            <span class="badge-tag ${escapeHtml(c.type)}">${escapeHtml(c.type.toUpperCase())}</span>
            <span>${n > 0 ? n + ' 点' : '<em style="color:var(--text-disabled);">0点</em>'}</span>
            <span data-run-status="${escapeHtml(c.code)}">${isRun ? '<span class="badge-running">● 推流</span>' : ''}</span>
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
  $('editorBody').style.flexDirection = 'column';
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
  updateChannelStressHint();
  lockEditor();
  window.lab?.updateFooter();
  window.lab?.syncRuntimeLoop?.();
}

function updateChannelStressHint() {
  const c = currentCollector();
  const el = $('channelStressHint');
  if (!c || !el) return;
  const cfg = config(c.code);
  const activeSignals = cfg.signals.filter(s => s.enabled).length;
  const samples = Number(cfg.samples) || 1;
  const totalSamples = samples * activeSignals;
  const publishMs = Math.max(10, Number(cfg.publishMs) || 100);

  let estPacketBytes = 0;
  if (c.type === 'daq') {
    estPacketBytes = Math.round(280 + activeSignals * 28 + totalSamples * 4.2);
  } else {
    estPacketBytes = Math.round(350 + activeSignals * 28 + samples * 18 + totalSamples * 4.5);
  }
  const estRateBps = estPacketBytes * (1000 / publishMs);
  const estMbps = (estRateBps * 8) / 1000000;

  el.innerHTML = `
    <div class="pod-inner">
      <div class="pod-label">
        <svg class="icon sm" style="color:var(--accent);"><use href="#icon-gauge"></use></svg>
        <span>单路网络载荷预估</span>
      </div>
      <div class="pod-val mono">
        <strong>${bytes(estPacketBytes)}</strong> / 包
        <span class="pod-sub mono">(${totalSamples.toLocaleString()} 点采样 · ${activeSignals} 通道)</span>
      </div>
      <div class="pod-desc mono">
        周期 ${publishMs}ms 持续推流产生约 <strong>${bytes(estRateBps)}/s</strong> (${estMbps.toFixed(1)} Mbps)
      </div>
    </div>
  `;
}

function timingHint() {
  const c = currentCollector();
  if (!c) return;
  const cfg = config(c.code);
  const el = $('timingHint');
  if (c.type === 'daq') {
    const spanUs = cfg.samples * cfg.intervalUs;
    const pubUs = cfg.publishMs * 1000;
    const isFullMatch = spanUs === pubUs;
    const isUnder = spanUs < pubUs;
    const isOver = spanUs > pubUs;
    const statusClass = isOver ? ' warning' : ' verified';
    const pillText = isFullMatch ? '100% 连续对齐' : (isUnder ? `调测降采样 (${cfg.samples}点/包)` : '采样跨度超限');
    const pillClass = isOver ? 'warning' : 'verified';
    const targetFullSamples = Math.floor(pubUs / cfg.intervalUs);

    el.className = 'pod-col timing-col' + statusClass;
    el.innerHTML = `
      <div class="pod-inner">
        <div class="pod-label">
          <svg class="icon sm" style="color:${isOver ? 'var(--warning)' : 'var(--success)'};"><use href="#icon-clock"></use></svg>
          <span>板卡微秒连续性契约</span>
          <span class="pod-pill ${pillClass}">${pillText}</span>
        </div>
        <div class="pod-val mono">
          ${cfg.samples.toLocaleString()} 点 × ${cfg.intervalUs} μs = <strong>${spanUs.toLocaleString()} μs</strong>
          <span class="pod-sub mono">(周期 ${cfg.publishMs} ms)</span>
        </div>
        <div class="pod-desc mono" style="display:flex; justify-content:space-between; align-items:center;">
          <span>${isFullMatch ? `连续等间隔采样 · tsMode=-1 (${cfg.publishMs}ms 上报)` : (isUnder ? `开发调测降采样 · 跨度 ${(spanUs / 1000).toFixed(1)}ms ≤ 周期 ${cfg.publishMs}ms` : `⚠ 采样跨度超限 (${spanUs.toLocaleString()}μs > ${pubUs.toLocaleString()}μs)`)}</span>
          ${isUnder ? `<a href="javascript:void(0)" id="fillFullSamplesLink" style="color:var(--accent); text-decoration:underline; font-size:10px; margin-left:8px;">填满整包(${targetFullSamples.toLocaleString()}点)</a>` : ''}
        </div>
      </div>
    `;
    const fillBtn = $('fillFullSamplesLink');
    if (fillBtn) {
      fillBtn.onclick = (e) => {
        e.preventDefault();
        cfg.samples = targetFullSamples;
        $('samples').value = cfg.samples;
        persist();
        timingHint();
        updateChannelStressHint();
        invalidatePreview();
      };
    }
  } else {
    const spanUs = Math.ceil((cfg.samples - 1) * cfg.intervalUs * (1 + cfg.jitter));
    const pubUs = cfg.publishMs * 1000;
    const isOver = spanUs >= pubUs;
    const hz = (1000 / cfg.publishMs).toFixed(cfg.publishMs % 1000 === 0 ? 0 : (1000 % cfg.publishMs === 0 ? 1 : 2));
    el.className = 'pod-col timing-col' + (isOver ? ' warning' : ' verified');
    el.innerHTML = `
      <div class="pod-inner">
        <div class="pod-label">
          <svg class="icon sm" style="color:${isOver ? 'var(--warning)' : 'var(--accent)'};"><use href="#icon-clock"></use></svg>
          <span>PLC 采样与上报契约</span>
          <span class="pod-pill ${isOver ? 'warning' : 'verified'}">${isOver ? '跨度超限' : `${hz} Hz · ${cfg.samples}点/包`}</span>
        </div>
        <div class="pod-val mono">
          每包 <strong>${cfg.samples}</strong> 点采样 · 周期 <strong>${cfg.publishMs} ms</strong>
          <span class="pod-sub mono">(${hz} 次/秒)</span>
        </div>
        <div class="pod-desc mono">
          ${isOver ? `⚠ 最大批次跨度 ${(spanUs / 1000).toFixed(1)}ms 须小于周期 ${cfg.publishMs}ms` : `显式微秒 timestamps 数组 · 单包跨度 ${(spanUs / 1000).toFixed(1)} ms`}
        </div>
      </div>
    `;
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
  const enabledCount = cfg.signals.filter(s => s.enabled).length;
  $('pointCount').textContent = `(已启 ${enabledCount} / 共 ${ps.length} 点)`;
  if (!cfg.signals.some(s => s.code === currentPoint)) currentPoint = cfg.signals[0]?.code || null;

  const q = ($('pointSearch')?.value || '').trim().toLowerCase();
  const typeFilter = $('pointTypeFilter')?.value || 'all';
  const enabledFilter = $('pointEnabledFilter')?.value || 'all';

  const signalMap = new Map(cfg.signals.map(s => [s.code, s]));
  const filteredPts = ps.filter(p => {
    const s = signalMap.get(p.code);
    if (q) {
      const hay = `${p.code} ${p.name || ''} ${p.unit || ''}`.toLowerCase();
      if (!hay.includes(q)) return false;
    }
    if (typeFilter !== 'all') {
      const dt = (p.dataType || s?.dataType || 'float').toLowerCase();
      if (typeFilter === 'float' && !/float|double|real|num/.test(dt)) return false;
      if (typeFilter === 'integer' && !/int/.test(dt)) return false;
      if (typeFilter === 'boolean' && !/bool/.test(dt)) return false;
    }
    if (enabledFilter === 'enabled' && !s?.enabled) return false;
    if (enabledFilter === 'disabled' && s?.enabled) return false;
    return true;
  });

  const filterCountEl = $('pointFilterCount');
  if (filterCountEl) {
    filterCountEl.textContent = (q || typeFilter !== 'all' || enabledFilter !== 'all')
      ? `匹配 ${filteredPts.length} / ${ps.length}`
      : '';
  }

  $('pointsTable').innerHTML = filteredPts.length ? filteredPts.map(p => {
    const s = signalMap.get(p.code);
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
  }).join('') : `<tr><td colspan="4" style="color:var(--text-muted); text-align:center; padding:15px;">${ps.length ? '无匹配测点，请调整筛选条件' : '该采集器无测点'}</td></tr>`;
  renderSignal();
  updateChannelStressHint();
  lockEditor();
  window.lab?.updateFooter();
  window.lab?.syncRuntimeLoop?.();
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
  window.lab?.syncRuntimeLoop?.();
}

function lockEditor() {
  const locked = running(currentCode);
  $('lockNote').textContent = locked ? '· 当前推流中 (只读锁定)' : '';
  document.querySelectorAll('#editorBody input, #editorBody select, #allPoints, #noPoints, #copySignal, .pill-anomaly').forEach(el => {
    if (el.id === 'pointSearch' || el.id === 'pointTypeFilter' || el.id === 'pointEnabledFilter') {
      el.disabled = false;
    } else {
      el.disabled = locked;
    }
  });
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
  const pts = points(code);
  const activeSignals = signals.filter(s => s.enabled).map(({ enabled, ...s }) => {
    const pt = pts.find(p => p.code === s.code);
    return {
      ...s,
      dataType: s.dataType || pt?.dataType || null
    };
  });
  if (!activeSignals.length) throw Error(code + ' 没有启用的测点');

  let samples = Number(rest.samples) || 1000;
  let intervalUs = Number(rest.intervalUs) || 100;
  let publishMs = Number(rest.publishMs) || 100;
  let jitter = Number(rest.jitter) || 0;

  if (c.type === 'daq') {
    // DAQ 采样跨度不得超过上报周期
    const spanUs = samples * intervalUs;
    if (spanUs > publishMs * 1000) {
      publishMs = Math.max(10, Math.ceil(spanUs / 1000));
    }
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
    algorithm: (typeof window.lab?.linkedPlan === 'function' ? window.lab.linkedPlan(c.code) : null)
  };
}

function stateBadge(r) {
  const names = { finishing: '完成中', running: '推流中', reconnecting: '重连中', stopping: '停止中', stopped: '已停止', error: '异常' };
  return `<span class="badge ${r.state === 'running' ? 'success' : r.state === 'error' ? 'error' : r.state === 'reconnecting' ? 'warning' : 'neutral'}">${names[r.state] || r.state}</span>`;
}

function bytes(n) {
  return n < 1024 ? n + ' B' : n < 1048576 ? (n / 1024).toFixed(1) + ' KB' : (n / 1048576).toFixed(1) + ' MB';
}

let lastStatsTime = 0;
let lastBytesTotal = 0;
let lastPacketsTotal = 0;
const prevRunMap = new Map();

function updateRuntime() {
  $('brokerAddress').textContent = (project.broker.tls ? 'TLS · ' : '') + project.broker.host + ':' + project.broker.port;
  const runningCount = runtime.runs.filter(r => ['running', 'reconnecting', 'stopping', 'finishing'].includes(r.state)).length;
  const active = runningCount > 0 || runtime.pendingAlgorithms > 0;

  const validSelected = project.selected.filter(code => points(code).length > 0);

  const totalPublished = runtime.runs.reduce((n, r) => n + r.published, 0);
  const totalBytes = runtime.runs.reduce((n, r) => n + r.bytes, 0);
  const totalFailures = runtime.runs.reduce((n, r) => n + r.failures, 0);

  // 1. 实时速率与总线压力计算 (Rate, Mbps, PPS, Samples/s)
  const now = Date.now();
  let liveRateBps = 0;
  let livePps = 0;
  let liveThroughput = 0;

  if (lastStatsTime > 0) {
    const deltaSec = (now - lastStatsTime) / 1000;
    if (deltaSec >= 0.4 && deltaSec <= 10) {
      if (totalBytes >= lastBytesTotal) {
        liveRateBps = (totalBytes - lastBytesTotal) / deltaSec;
      }
      if (totalPublished >= lastPacketsTotal) {
        livePps = Math.round((totalPublished - lastPacketsTotal) / deltaSec);
      }
    }
  }

  if (runningCount === 0) {
    liveRateBps = 0;
    livePps = 0;
    liveThroughput = 0;
  } else {
    // 累加所有活跃采集器的瞬时采样通量 (S/s)
    runtime.runs.forEach(r => {
      if (['running', 'finishing'].includes(r.state)) {
        const matched = resolveCollectorByRunCode(r.code);
        const cfg = matched ? config(matched.code) : config(r.code);
        if (cfg) {
          const activeSignals = cfg.signals?.filter(s => s.enabled)?.length || 0;
          const samplesPerPkt = (Number(cfg.samples) || 1) * activeSignals;
          const pubMs = Math.max(10, Number(cfg.publishMs) || 100);
          liveThroughput += Math.round(samplesPerPkt * (1000 / pubMs));
        }
      }
    });
  }

  lastStatsTime = now;
  lastBytesTotal = totalBytes;
  lastPacketsTotal = totalPublished;

  const liveMbps = (liveRateBps * 8) / 1000000;

  // 2. 更新顶部次级计数条
  $('selectedStat').textContent = project.selected.length;
  if ($('totalCollectorsStat')) $('totalCollectorsStat').textContent = collectors().length;
  $('runningStat').textContent = runningCount;
  $('packetsStat').textContent = totalPublished.toLocaleString();
  $('bytesStat').textContent = bytes(totalBytes);

  if ($('liveBandwidthStat')) $('liveBandwidthStat').textContent = bytes(liveRateBps) + '/s';
  if ($('liveMbpsStat')) $('liveMbpsStat').textContent = `(${liveMbps.toFixed(1)} Mbps)`;
  if ($('liveThroughputStat')) {
    $('liveThroughputStat').textContent = liveThroughput >= 1000000
      ? (liveThroughput / 1000000).toFixed(2) + ' MS/s'
      : liveThroughput.toLocaleString() + ' S/s';
  }
  if ($('livePpsStat')) $('livePpsStat').textContent = livePps.toLocaleString();

  // 3. 更新右栏总线压力与资源仪表卡片
  if ($('liveBandwidthBadge')) $('liveBandwidthBadge').textContent = bytes(liveRateBps) + '/s';
  if ($('resNetRate')) $('resNetRate').textContent = bytes(liveRateBps) + '/s';
  if ($('resNetMbps')) $('resNetMbps').textContent = `${liveMbps.toFixed(1)} Mbps`;
  if ($('resThroughput')) {
    $('resThroughput').textContent = liveThroughput >= 1000000
      ? (liveThroughput / 1000000).toFixed(2) + ' MS/s'
      : liveThroughput.toLocaleString() + ' S/s';
  }
  if ($('resPps')) $('resPps').textContent = livePps.toLocaleString();

  // 压力等级与进度槽计算 (按 30 MB/s 为 100% 满量程)
  const mbPerSec = liveRateBps / 1048576;
  const stressPercent = Math.min(100, Math.max(0, (mbPerSec / 30) * 100));
  const stressBar = $('stressBar');
  if (stressBar) stressBar.style.width = stressPercent.toFixed(1) + '%';

  const stressBadge = $('stressBadge');
  const stressHint = $('stressHint');
  if (stressBadge) {
    if (runningCount === 0) {
      stressBadge.className = 'stress-badge idle';
      stressBadge.textContent = '待命中 (IDLE)';
      if (stressHint && !latestPacket) {
        stressHint.textContent = '启动采集器推流或点击“生成波形与全报文预览”，即可在此实时体验高频工业数据流对系统、网络和 Broker 的吞吐压力。';
      }
    } else if (mbPerSec < 1.0) {
      stressBadge.className = 'stress-badge low';
      stressBadge.textContent = '微量载荷 (<1MB/s)';
      if (stressHint) stressHint.textContent = `少量通道平稳推流中，当前瞬时带宽 ${bytes(liveRateBps)}/s，网络与 Broker 资源无明显压力。`;
    } else if (mbPerSec < 10.0) {
      stressBadge.className = 'stress-badge normal';
      stressBadge.textContent = '常态工业负荷';
      if (stressHint) stressHint.textContent = `典型 10kHz DAQ 板卡推流中，当前瞬时网络负载 ${bytes(liveRateBps)}/s (${liveMbps.toFixed(1)} Mbps)，采样通量 ${$('resThroughput').textContent}。`;
    } else if (mbPerSec < 25.0) {
      stressBadge.className = 'stress-badge high';
      stressBadge.textContent = '密集高通量 (HIGH)';
      if (stressHint) stressHint.textContent = `⚠️ 多板卡或 200kHz 高频流正在高速吞吐！当前网络负载达 ${bytes(liveRateBps)}/s (${liveMbps.toFixed(1)} Mbps)，Broker 与消费端需保持高效反压调度。`;
    } else {
      stressBadge.className = 'stress-badge extreme';
      stressBadge.textContent = '极限重载压测 (EXTREME)';
      if (stressHint) stressHint.textContent = `🔥 全厂高频板卡重载压测中！瞬时通量突破 ${bytes(liveRateBps)}/s (${liveMbps.toFixed(1)} Mbps)，采样点写入超 2.5 MS/s，对网络带宽、Broker 消息吞吐及磁盘 I/O 产生极限压力！`;
    }
  }

  // Broker 状态与按钮（展示后端实际连接的 host:port，防止多 IP 切换混淆）
  const activeBrokerLabel = formatBrokerLabel(runtime.broker);
  $('brokerStatus').textContent = runtime.connected ? `已连接 (${activeBrokerLabel})` : runningCount ? '重连中' : '未连接';
  if ($('brokerAddress')) {
    $('brokerAddress').textContent = runtime.connected && runtime.broker ? activeBrokerLabel : `${project.broker.host}:${project.broker.port}`;
  }
  const brokerDot = $('brokerDot');
  if (brokerDot) brokerDot.className = 'status-dot ' + (runtime.connected ? 'active' : runningCount ? 'warning' : '');

  $('connectBroker').hidden = runtime.connected;
  $('connectBroker').disabled = busy || active;
  $('disconnectBroker').hidden = !runtime.connected && !runningCount;

  // 实时更新常驻警告横幅 (解决刷新后误以为停止导致磁盘占满的致命问题)
  const alertBanner = $('runningAlertBanner');
  const alertText = $('runningAlertText');
  const isAlgoLoop = !!(runtime.algoLoop && runtime.algoLoop.running);
  const importRunningCount = activeImportLoopCount();
  const anyGlobalActive = active || isAlgoLoop || importRunningCount > 0;
  if (alertBanner && alertText) {
    if (runningCount > 0 || isAlgoLoop || importRunningCount > 0) {
      alertBanner.hidden = false;
      const parts = [];
      if (runningCount > 0) {
        parts.push(`${runningCount} 路采集器高速推流（瞬时速率 ${bytes(liveRateBps)}/s，累计 ${bytes(totalBytes)}，已投递 ${totalPublished} 包）`);
      }
      if (isAlgoLoop) {
        parts.push(`全厂算法持续推流中（周期 ${runtime.algoLoop.intervalMs} ms，已发 ${runtime.algoLoop.packetsSent} 报文）`);
      }
      if (importRunningCount > 0) {
        parts.push(`JSON 回放运行中: ${importRunningCount} 个任务`);
      }
      alertText.textContent = '当前: ' + parts.join(' + ');
    } else {
      alertBanner.hidden = true;
    }
  }

  // 动态更新左栏所有采集器卡片的推流指示与高亮
  document.querySelectorAll('.bus-card[data-code]').forEach(card => {
    const code = card.dataset.code;
    const isRun = running(code);
    card.classList.toggle('is-running', isRun);
    const badgeEl = card.querySelector('[data-run-status]');
    if (badgeEl) {
      badgeEl.innerHTML = isRun ? '<span class="badge-running">● 推流中</span>' : '';
    }
  });

  // 顶部大操作按钮状态演变 (保留 SVG 图标，仅切换 .is-running 类与标签文本)
  const totalStopTargets = runningCount + (isAlgoLoop ? 1 : 0) + importRunningCount;
  const startBtn = $('startSelected');
  const stopBtn = $('stopAll');
  const startLabel = $('startSelectedLabel');
  const stopLabel = $('stopAllLabel');
  if (runningCount > 0) {
    startBtn.classList.add('is-running');
    if (startLabel) startLabel.innerHTML = `推流中 (<strong id="startCount">${runningCount}</strong>路活跃)`;
    startBtn.disabled = busy || !validSelected.some(c => !running(c));
    stopBtn.disabled = false;
    if (stopLabel) stopLabel.textContent = `全部停止 (${totalStopTargets}项)`;
  } else {
    startBtn.classList.remove('is-running');
    if (startLabel) startLabel.innerHTML = `启动推流 (<strong id="startCount">${validSelected.length}</strong>)`;
    startBtn.disabled = busy || !validSelected.some(c => !running(c));
    stopBtn.disabled = !anyGlobalActive;
    if (stopLabel) stopLabel.textContent = totalStopTargets > 0 ? `全部停止 (${totalStopTargets}项)` : '全部停止';
  }

  $('footerStatus').textContent = runningCount
    ? `${runningCount} 路采集器高速推流中 (${bytes(liveRateBps)}/s)`
    : runtime.connected
      ? `MQTT Broker 已就绪 (${project.broker.host}:${project.broker.port})`
      : '等待连接 MQTT Broker';

  // 4. 渲染推流流水线表格 (包含单包尺寸、单路速率、采样深度)
  $('runsTable').innerHTML = runtime.runs.length ? runtime.runs.map(r => {
    const prev = prevRunMap.get(r.code);
    let runRate = 0;
    if (prev && prev.time > 0) {
      const dt = (now - prev.time) / 1000;
      if (dt > 0.4 && r.bytes >= prev.bytes) {
        runRate = (r.bytes - prev.bytes) / dt;
      }
    }
    prevRunMap.set(r.code, { bytes: r.bytes, published: r.published, time: now });

    const matched = resolveCollectorByRunCode(r.code);
    const cfg = matched ? config(matched.code) : config(r.code);
    const activeSignals = cfg?.signals?.filter(s => s.enabled)?.length || 0;
    const depth = (Number(cfg?.samples) || 1) * activeSignals;

    return `
      <tr>
        <td><strong>${escapeHtml(r.code)}</strong>${r.error ? `<br><small style="color:var(--negative)">${escapeHtml(r.error)}</small>` : ''}</td>
        <td>${stateBadge(r)}</td>
        <td class="mono" style="font-size:10px; color:var(--accent-deep); font-weight:600;">${r.lastPacketBytes > 0 ? bytes(r.lastPacketBytes) : '—'}</td>
        <td class="mono" style="font-size:10px; color:var(--text-main); font-weight:600;">${runRate > 0 ? bytes(runRate) + '/s' : '—'}</td>
        <td class="mono" style="font-size:10px; color:var(--text-muted);">${depth ? depth.toLocaleString() + ' pts' : '—'}</td>
        <td class="mono" style="color:var(--text-main);">${r.published}</td>
        <td class="mono" style="color:${r.failures ? 'var(--negative)' : 'var(--text-muted)'};">${r.failures}</td>
        <td style="font-size:10px; color:var(--text-muted);">${r.lastSentAt ? new Date(r.lastSentAt).toLocaleTimeString() : '—'}</td>
      </tr>
    `;
  }).join('') : '<tr><td colspan="8" style="color:var(--text-muted); text-align:center; padding:12px;">尚无运行推流记录</td></tr>';

  renderDockLogs();

  lockEditor();
  window.lab?.updateFooter();
  window.lab?.syncRuntimeLoop?.();
}

let dockLogFilter = 'all';
let seenErrorLogCount = 0;

function updateDockErrorBadge() {
  const badge = $('dockErrorBadge');
  const dock = $('telemetryDock');
  if (!badge || !dock) return;
  const totalErrors = (runtime.logs || []).filter(l => l.level === 'error').length;
  if (!dock.classList.contains('collapsed')) {
    seenErrorLogCount = totalErrors;
    badge.hidden = true;
    return;
  }
  const unread = Math.max(0, totalErrors - seenErrorLogCount);
  badge.hidden = unread === 0;
  if (unread > 0) badge.textContent = `${unread} 错误`;
}

function renderDockLogs() {
  const logsEl = $('logs');
  if (!logsEl) return;
  const pane = logsEl.parentElement;
  const nearBottom = pane ? (pane.scrollHeight - pane.scrollTop - pane.clientHeight < 28) : false;
  const allLogs = runtime.logs || [];
  const filteredLogs = dockLogFilter === 'error'
    ? allLogs.filter(l => l.level === 'error' || l.level === 'warn')
    : allLogs;
  logsEl.innerHTML = filteredLogs.length ? filteredLogs.map(l => `
    <div class="log-line ${escapeHtml(l.level)}"><time>${new Date(l.at).toLocaleTimeString()}</time>${l.code ? '[' + escapeHtml(l.code) + '] ' : ''}${escapeHtml(l.message)}</div>
  `).join('') : (dockLogFilter === 'error'
    ? '当前无告警或错误日志'
    : '连接 MQTT 后，运行调度与推流事件将在此流式打印...');
  if (pane && nearBottom) {
    pane.scrollTop = pane.scrollHeight;
  }
  updateDockErrorBadge();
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

/* 高精度数字示波器绘图 (DPR 高清渲染 + 暗色/亮色自适应底色 + 细分刻度网格 + 动态量程) */
function drawWave(values, pointCode) {
  const canvas = $('waveform');
  if (!canvas) return;
  const dpr = Math.min(window.devicePixelRatio || 1, 2);
  const rect = canvas.getBoundingClientRect();
  const w = Math.max(300, Math.round(rect.width || 700));
  const h = Math.max(160, Math.round(rect.height || 240));
  if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
  }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

  const isDark = document.documentElement.getAttribute('data-theme') !== 'light';
  const bg = isDark ? '#070b12' : '#f8fafc';
  const grid = isDark ? '#162234' : '#e2e8f0';
  const cross = isDark ? '#24354f' : '#cbd5e1';
  const trace = isDark ? '#38bdf8' : '#0284c7';
  const glow = isDark ? 'rgba(56, 189, 248, 0.45)' : 'rgba(2, 132, 199, 0.25)';
  const textMuted = isDark ? '#64748b' : '#94a3b8';

  // 示波器精密底色
  ctx.fillStyle = bg;
  ctx.fillRect(0, 0, w, h);

  // 精密网格线 (每 30px 一格)
  ctx.strokeStyle = grid;
  ctx.lineWidth = 0.8;
  for (let x = 0; x <= w; x += 30) { ctx.beginPath(); ctx.moveTo(x, 0); ctx.lineTo(x, h); ctx.stroke(); }
  for (let y = 0; y <= h; y += 22) { ctx.beginPath(); ctx.moveTo(0, y); ctx.lineTo(w, y); ctx.stroke(); }

  // 中心十字刻度准星 (带微细虚线)
  ctx.strokeStyle = cross;
  ctx.lineWidth = 1;
  ctx.setLineDash([2, 4]);
  ctx.beginPath(); ctx.moveTo(0, h / 2); ctx.lineTo(w, h / 2); ctx.stroke();
  ctx.beginPath(); ctx.moveTo(w / 2, 0); ctx.lineTo(w / 2, h); ctx.stroke();
  ctx.setLineDash([]);

  if (!values.length) {
    ctx.fillStyle = textMuted;
    ctx.font = '11px ui-monospace, monospace';
    ctx.textAlign = 'center';
    ctx.fillText('STANDBY · 等待生成或点选测点接收波形', w / 2, h / 2 + 4);
    ctx.textAlign = 'left';
    $('scopePointName').textContent = 'CH-1: 待命';
    $('scopeMetrics').textContent = 'Vpp: -- / RMS: --';
    if ($('scopeTimeScale')) $('scopeTimeScale').textContent = 'TIME: --';
    if ($('scopeVoltScale')) $('scopeVoltScale').textContent = 'SPAN: --';
    return;
  }

  const view = values.slice(0, Math.min(values.length, 1000));
  let min = Math.min(...view), max = Math.max(...view);
  if (max === min) { min -= 1; max += 1; }
  const vpp = max - min;
  const rms = Math.sqrt(view.reduce((acc, v) => acc + v * v, 0) / view.length);

  // 高精度工程描边与微环境光
  ctx.shadowColor = glow;
  ctx.shadowBlur = isDark ? 6 : 3;
  ctx.strokeStyle = trace;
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

  // 少量点数时绘制离散采样圆点，辅助直观观察点数
  if (view.length <= 50) {
    ctx.fillStyle = trace;
    view.forEach((v, i) => {
      const x = 8 + i / (Math.max(view.length - 1, 1)) * (w - 16);
      const y = h - 16 - (v - min) / (max - min) * (h - 32);
      ctx.beginPath();
      ctx.arc(x, y, 2.5, 0, Math.PI * 2);
      ctx.fill();
    });
  }

  // 示波器 OSD 实时测量数据指标
  $('scopePointName').textContent = pointCode ? `CH-1: ${pointCode}` : 'CH-1';
  $('scopeMetrics').textContent = `Vpp: ${vpp.toFixed(2)} | RMS: ${rms.toFixed(2)} | MAX: ${max.toFixed(2)}`;
  const cfg = config(currentCode);
  if ($('scopeTimeScale')) {
    const totalUs = view.length * (Number(cfg?.intervalUs) || 100);
    const timeLabel = totalUs >= 1000 ? `${(totalUs / 1000).toFixed(1)} ms` : `${totalUs} μs`;
    $('scopeTimeScale').textContent = `WINDOW: ${timeLabel} (${view.length} pts)`;
  }
  if ($('scopeVoltScale')) {
    $('scopeVoltScale').textContent = `RANGE: [${min.toFixed(2)}, ${max.toFixed(2)}]`;
  }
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
  if ($('settingTls')) $('settingTls').checked = !!project.broker.tls;
  $('settingTopic').value = project.topicTemplate;
  $('settingError').textContent = '';
  $('settings').showModal();
}

$('projectSettings').onclick = openSettings;
$('emptySetup').onclick = openSettings;
$('closeSettings').onclick = () => $('settings').close();
let settingsBackdropDown = false;
$('settings').addEventListener('mousedown', (e) => {
  settingsBackdropDown = e.target === $('settings');
});
$('settings').addEventListener('click', (e) => {
  if (!settingsBackdropDown || e.target !== $('settings')) return;
  settingsBackdropDown = false;
  const rect = $('settings').getBoundingClientRect();
  const inDialog = rect.top <= e.clientY && e.clientY <= rect.top + rect.height
    && rect.left <= e.clientX && e.clientX <= rect.left + rect.width;
  if (!inDialog) $('settings').close();
});

if ($('deleteProject')) {
  $('deleteProject').onclick = () => action(async () => {
    if (!confirm('确认重置当前项目的通信参数、采集配置与选定状态为出厂默认？')) return;
    if (runtime.connected) {
      try { await api('/brokers/disconnect', {}); } catch (_) {}
    }
    const fresh = newProject();
    const idx = projects.findIndex(p => p.id === project.id);
    if (idx >= 0) projects[idx] = fresh;
    else projects = [fresh];
    credentials.delete(project.id);
    project = fresh;
    activeId = fresh.id;
    currentCode = null;
    currentPoint = null;
    $('settings').close();
    persist();
    invalidatePreview();
    await refreshStatus();
    await loadProductionBaseline();
    toast('已重置为出厂默认配置与 16 流生产基线');
  });
}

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
      tls: !!$('settingTls')?.checked
    };
    const pwd = $('settingPassword').value;
    credentials.set(project.id, { bearerToken: $('settingToken').value, password: pwd, brokerPassword: pwd, userEntered: true });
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
    notice(`主系统 18880 暂未连接 (${error.message})，已为您保留出厂 16 流 507 测点生产基线供正常调测。`);
    toast('主系统未连接，继续使用离线生产基线', true);
  }
}, $('loadAssets'));

/* 载入出厂全量 16 采集流与 507 测点生产基线 */
async function loadProductionBaseline() {
  action(async () => {
    notice('正在载入全量 16 采集来源与 507 测点生产基线…');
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
    // 默认选中拥有物理测点的有效采集器 (8 DAQ + 8 子系统 PLC)
    project.selected = data.collectors.filter(c => points(c.code).length > 0).map(c => c.code);
    currentCode = data.collectors[0].code;
    currentPoint = null;
    assetReadState.set(project.id, 'verified');
    persist();
    invalidatePreview();
    renderProject();
    notice('');
    const daqCnt = data.collectors.filter(c => c.type === 'daq').length;
    const plcCnt = data.collectors.filter(c => c.type === 'plc').length;
    toast(`✅ ${data.collectors.length} 采集来源 (${daqCnt} DAQ + ${plcCnt} PLC) 与 ${data.points.length} 物理测点生产基线载入就绪！`);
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
  ensureBrokerPasswordReady();
  await api('/brokers/connect', { ...project.broker, password: secret().password });
  await refreshStatus();
  toast(`⚡ MQTT Broker (${project.broker.host}:${project.broker.port}) 连接成功`);
}, $('connectBroker'));

$('disconnectBroker').onclick = () => action(async () => {
  await api('/brokers/disconnect', {});
  await refreshStatus();
  toast('已断开 MQTT 连接并停止全部推流');
}, $('disconnectBroker'));

/* 采集器切换 (支持点击与键盘 Enter/Space，非阻塞预览) */
function selectCollectorCard(code) {
  if (!code) return;
  currentCode = code;
  currentPoint = null;
  if ($('pointSearch')) $('pointSearch').value = '';
  if ($('pointTypeFilter')) $('pointTypeFilter').value = 'all';
  if ($('pointEnabledFilter')) $('pointEnabledFilter').value = 'all';
  invalidatePreview();
  renderList();
  renderEditor();
  previewCurrentCollector(true);
}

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
  if (row) selectCollectorCard(row.dataset.code);
};

$('collectorList').onkeydown = event => {
  if (event.key !== 'Enter' && event.key !== ' ') return;
  if (event.target.matches('input,button,select')) return;
  const row = event.target.closest('.bus-card[data-code]');
  if (row) {
    event.preventDefault();
    selectCollectorCard(row.dataset.code);
  }
};

if ($('pointSearch')) $('pointSearch').oninput = renderPoints;
if ($('pointTypeFilter')) $('pointTypeFilter').onchange = renderPoints;
if ($('pointEnabledFilter')) $('pointEnabledFilter').onchange = renderPoints;

if ($('jumpSseFromTab1')) {
  $('jumpSseFromTab1').onclick = () => {
    window.lab?.jumpToSse?.({ collector: currentCollector(), point: currentPoint });
  };
}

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

    // DAQ 允许用户在开发测试阶段自主配置采样点数（如10点或200点）；仅当采样跨度超出上报周期时才自动扩展周期
    if (cfg.type === 'daq') {
      const spanUs = cfg.samples * cfg.intervalUs;
      const pubUs = cfg.publishMs * 1000;
      if (spanUs > pubUs) {
        if (key === 'samples' || key === 'intervalUs') {
          cfg.publishMs = Math.max(10, Math.ceil(spanUs / 1000));
          $('publishMs').value = cfg.publishMs;
        } else if (key === 'publishMs') {
          cfg.samples = Math.max(1, Math.floor(pubUs / cfg.intervalUs));
          $('samples').value = cfg.samples;
        }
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
    updateChannelStressHint();
    invalidatePreview();
  };
}

/* 测点选择与修改 (就地更新选中态与勾选，避免重建 410 行 DOM) */
$('pointsTable').onclick = e => {
  const row = e.target.closest('[data-point]');
  if (!row || e.target.matches('input,select')) return;
  const nextPoint = row.dataset.point;
  if (nextPoint !== currentPoint) {
    currentPoint = nextPoint;
    const prevRow = $('pointsTable').querySelector('tr.active-channel');
    if (prevRow) prevRow.classList.remove('active-channel');
    row.classList.add('active-channel');
    renderSignal();
  }
  if (latestPacket?.payload?.fields && latestPacket.payload.values) {
    const fIdx = latestPacket.payload.fields.indexOf(currentPoint);
    if (fIdx >= 0) {
      drawWave(latestPacket.payload.values[fIdx], currentPoint);
      $('chartMeta').textContent = `${latestPacket.payload.values[fIdx].length} 采样点 (${currentPoint})`;
    } else {
      previewCurrentCollector(true);
    }
  }
};

let livePreviewTimer = null;
function scheduleLivePreview() {
  clearTimeout(livePreviewTimer);
  livePreviewTimer = setTimeout(() => {
    if (currentCode) previewCurrentCollector(true);
  }, 200);
}

$('pointsTable').onchange = e => {
  if (running(currentCode)) return;
  const cfg = config(currentCode);
  if (e.target.dataset.pointCheck) {
    const code = e.target.dataset.pointCheck;
    const s = cfg.signals.find(s => s.code === code);
    if (s) s.enabled = e.target.checked;
    persist();
    invalidatePreview();
    const ps = points(currentCode);
    const enabledCount = cfg.signals.filter(sig => sig.enabled).length;
    $('pointCount').textContent = `(已启 ${enabledCount} / 共 ${ps.length} 点)`;
    updateChannelStressHint();
    if (($('pointEnabledFilter')?.value || 'all') !== 'all') {
      renderPoints();
    }
    return;
  }
  if (e.target.dataset.kind) {
    currentPoint = e.target.dataset.kind;
    const s = cfg.signals.find(s => s.code === currentPoint);
    if (s) s.kind = e.target.value;
    const prevRow = $('pointsTable').querySelector('tr.active-channel');
    if (prevRow) prevRow.classList.remove('active-channel');
    const row = e.target.closest('tr[data-point]');
    if (row) row.classList.add('active-channel');
    persist();
    invalidatePreview();
    renderSignal();
    scheduleLivePreview();
  }
};

$('signalFields').oninput = e => {
  if (!e.target.dataset.signalField || running(currentCode)) return;
  if (e.target.value === '') return;
  const value = Number(e.target.value);
  if (!Number.isFinite(value)) return;
  const sig = config(currentCode)?.signals.find(s => s.code === currentPoint);
  if (!sig) return;
  sig[e.target.dataset.signalField] = value;
  persist();
  invalidatePreview();
  scheduleLivePreview();
};

$('signalFields').onchange = e => {
  if (!e.target.dataset.signalField || running(currentCode)) return;
  const value = Number(e.target.value);
  if (!Number.isFinite(value) || e.target.value === '') { renderSignal(); return; }
  const sig = config(currentCode)?.signals.find(s => s.code === currentPoint);
  if (!sig) return;
  sig[e.target.dataset.signalField] = value;
  persist();
  invalidatePreview();
  scheduleLivePreview();
};

$('allPoints').onclick = () => { config(currentCode).signals.forEach(s => s.enabled = true); persist(); renderPoints(); invalidatePreview(); };
$('noPoints').onclick = () => { config(currentCode).signals.forEach(s => s.enabled = false); persist(); renderPoints(); invalidatePreview(); };
$('copySignal').onclick = () => {
  const cfg = config(currentCode), source = cfg.signals.find(s => s.code === currentPoint);
  if (!source) return;
  const enabledCount = cfg.signals.filter(s => s.enabled).length;
  if (!confirm(`确认将当前测点 [${source.code}] 的波形规则 (${kinds[source.kind] || source.kind}) 覆盖应用到全部 ${enabledCount} 个已启用测点？`)) return;
  cfg.signals = cfg.signals.map(s => s.enabled ? { ...source, code: s.code, enabled: true } : s);
  persist();
  renderPoints();
  invalidatePreview();
  toast(`已将 [${source.code}] 波形规则应用至全部 ${enabledCount} 个启用测点`);
};

/* 预览与发包 (支持非阻塞后台预览，避免切换 200kHz DAQ 时锁死 UI) */
let previewSeq = 0;
async function previewCurrentCollector(silent = false) {
  if (!currentCode) return;
  const reqSeq = ++previewSeq;
  const targetCode = currentCode;
  if (!silent && $('previewBtn')) $('previewBtn').disabled = true;
  if ($('chartMeta')) $('chartMeta').textContent = '生成预览中…';
  try {
    const packet = await api('/simulations/preview', buildRun(targetCode));
    if (reqSeq !== previewSeq || currentCode !== targetCode) return;
    latestPacket = packet;
    $('packetPreview').textContent = packetSummary(latestPacket);
    $('topicPreview').textContent = latestPacket.topic;

    // 实时分析单包资源占用 (Packet Size & Throughput)
    const payloadBytes = JSON.stringify(latestPacket).length;
    if ($('resPacketSize')) $('resPacketSize').textContent = bytes(payloadBytes);
    const totalSamplesInPkt = (latestPacket.payload.values?.[0]?.length || 0) * (latestPacket.payload.fields?.length || 0);
    if ($('resPacketSamples')) $('resPacketSamples').textContent = `单包 ${totalSamplesInPkt.toLocaleString()} 采样`;

    const cfg = config(targetCode);
    const pubMs = Math.max(10, Number(cfg?.publishMs) || 100);
    const estRate = payloadBytes * (1000 / pubMs);
    const estMbps = (estRate * 8) / 1000000;
    if ($('stressHint') && !runtime.runs.some(r => r.state === 'running')) {
      $('stressHint').innerHTML = `🔍 <strong>${escapeHtml(targetCode)}</strong> 单包载荷达 <strong>${bytes(payloadBytes)}</strong> (${totalSamplesInPkt.toLocaleString()} 点采样) · 周期 ${pubMs}ms 持续推流将产生约 <strong>${bytes(estRate)}/s (${estMbps.toFixed(1)} Mbps)</strong> 瞬时网络带宽。`;
    }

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
  } catch (e) {
    if (reqSeq !== previewSeq) return;
    if ($('chartMeta')) $('chartMeta').textContent = '预览失败';
    if (!silent) {
      toast(e.message, true);
      notice(e.message, true);
    }
  } finally {
    if (!silent && $('previewBtn')) $('previewBtn').disabled = busy;
  }
}

$('previewBtn').onclick = () => previewCurrentCollector(false);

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
    copyTextToClipboard(text, '已复制 JSON 报文到剪贴板');
  };
}

/* 核心启动逻辑：自动连接 MQTT，过滤掉无测点的采集器，确保 0 失败率 */
async function startCodes(codes, once) {
  if (!runtime.connected || (runtime.broker && runtime.broker !== expectedBrokerUri())) {
    const brokerLabel = `${project.broker.host}:${project.broker.port}`;
    ensureBrokerPasswordReady();
    notice(`正在自动连接 MQTT Broker (${brokerLabel})...`);
    try {
      await api('/brokers/connect', { ...project.broker, password: secret().password });
      await refreshStatus();
      notice('');
    } catch (e) {
      notice('');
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
  try { await api('/algorithms/loop/stop', {}); } catch (ignored) {}
  try {
    if (window.fieldlabImportLoops?.stopAll) {
      await window.fieldlabImportLoops.stopAll();
    } else {
      await api('/packets/loops/stop-all', {});
    }
  } catch (ignored) {}
  await refreshStatus();
  toast('已全部停止推流（采集器 + 合成算法 + JSON 回放池）');
}, $('stopAll'));

const bannerStopBtn = $('bannerStopAllBtn');
if (bannerStopBtn) bannerStopBtn.onclick = () => $('stopAll').click();

if ($('exportLogs')) $('exportLogs').onclick = () => download('pulsebench-events.json', runtime.logs);
$('exportBtn').onclick = () => download('pulsebench-projects.json', { version: 1, activeId: project.id, projects });
$('importBtn').onclick = () => $('importFile').click();

function stripProjectSecrets(raw) {
  const clone = JSON.parse(JSON.stringify(raw));
  if (clone.platform) {
    delete clone.platform.bearerToken;
    delete clone.platform.token;
    delete clone.platform.secret;
  }
  if (clone.broker) {
    delete clone.broker.password;
    delete clone.broker.brokerPassword;
    delete clone.broker.secret;
  }
  delete clone.bearerToken;
  delete clone.password;
  delete clone.brokerPassword;
  return clone;
}

$('importFile').onchange = async e => {
  const file = e.target.files?.[0];
  e.target.value = '';
  if (!file) return;
  try {
    if (anyRunning()) {
      toast('请先停止全部推流后再导入项目配置', true);
      return;
    }
    const text = await file.text();
    const data = JSON.parse(text);
    const importedList = Array.isArray(data?.projects)
      ? data.projects
      : (data && typeof data === 'object' && (data.platform || data.broker || data.configs) ? [data] : null);
    if (!importedList || !importedList.length) {
      throw Error('JSON 文件不是有效的 PulseBench 项目配置格式');
    }
    const existingIds = new Set(projects.map(p => p.id));
    const added = [];
    for (const raw of importedList) {
      const clean = stripProjectSecrets(raw);
      const base = newProject(clean.name || '导入项目');
      const merged = {
        ...base,
        ...clean,
        id: clean.id && !existingIds.has(clean.id) ? clean.id : crypto.randomUUID(),
        platform: {
          ...base.platform,
          ...(clean.platform || {}),
          mapping: { ...defaultMapping, ...(clean.platform?.mapping || {}) }
        },
        broker: { ...base.broker, ...(clean.broker || {}) },
        configs: clean.configs && typeof clean.configs === 'object' ? clean.configs : {},
        selected: Array.isArray(clean.selected) ? clean.selected : []
      };
      existingIds.add(merged.id);
      projects.push(merged);
      added.push(merged);
    }
    project = added[0];
    activeId = project.id;
    currentCode = project.assets?.collectors?.[0]?.code || null;
    currentPoint = null;
    persist();
    invalidatePreview();
    renderProject();
    toast(`✅ 已导入 ${added.length} 个项目配置（已自动剔除敏感凭据），当前已切换至 [${project.name}]`);
  } catch (err) {
    toast('导入项目失败: ' + err.message, true);
  }
};

// 主题初始化与切换
const savedTheme = localStorage.getItem('fieldlab.theme') || 'light';
document.documentElement.setAttribute('data-theme', savedTheme);
if ($('serverPort')) {
  $('serverPort').textContent = location.port || (location.protocol === 'https:' ? '443' : '80');
}

function redrawScope() {
  if (latestPacket?.payload?.fields && latestPacket.payload.values) {
    const idx = Math.max(0, latestPacket.payload.fields.indexOf(currentPoint));
    drawWave(latestPacket.payload.values[idx] || [], latestPacket.payload.fields[idx] || currentPoint);
  } else {
    drawWave([]);
  }
}

if ($('themeToggleBtn')) {
  $('themeToggleBtn').onclick = () => {
    const current = document.documentElement.getAttribute('data-theme') || 'light';
    const next = current === 'dark' ? 'light' : 'dark';
    document.documentElement.setAttribute('data-theme', next);
    localStorage.setItem('fieldlab.theme', next);
    toast(next === 'dark' ? '已切换至工业暗色工作舱' : '已切换至明亮工程白底');
    redrawScope();
    window.lab?.redrawCanvases?.();
  };
}

// 右栏透视面板视图模式切换 (全部 / 示波器 / 报文)
function applyInspectorView(mode, shouldSave = true) {
  const validMode = ['all', 'scope', 'json'].includes(mode) ? mode : 'all';
  const tabs = $('inspectorViewTabs');
  if (tabs) {
    tabs.querySelectorAll('.segment-btn').forEach(b => {
      const active = b.dataset.inspectorView === validMode;
      b.classList.toggle('active', active);
      b.setAttribute('aria-selected', String(active));
    });
  }
  const deck = $('inspectorDeck');
  if (deck) {
    deck.className = 'inspector-deck' + (validMode === 'all' ? '' : ' mode-' + validMode);
  }
  if (shouldSave) saveUiState({ inspectorView: validMode });
  requestAnimationFrame(() => redrawScope());
}

const inspectorViewTabs = $('inspectorViewTabs');
if (inspectorViewTabs) {
  inspectorViewTabs.onclick = e => {
    const btn = e.target.closest('[data-inspector-view]');
    if (!btn) return;
    applyInspectorView(btn.dataset.inspectorView, true);
  };
}

// 底部监控抽屉日志过滤 (全部 / 仅错误)
const dockLogFilterEl = $('dockLogFilter');
if (dockLogFilterEl) {
  dockLogFilterEl.onclick = e => {
    const btn = e.target.closest('[data-log-filter]');
    if (!btn) return;
    dockLogFilter = btn.dataset.logFilter === 'error' ? 'error' : 'all';
    dockLogFilterEl.querySelectorAll('.segment-btn').forEach(b => {
      const active = b === btn;
      b.classList.toggle('active', active);
      b.setAttribute('aria-selected', String(active));
    });
    renderDockLogs();
  };
}

// 底部监控台拖拽调高、视图切换与折叠/展开
const DOCK_DEFAULT_HEIGHT = 168;
const DOCK_MIN_HEIGHT = 110;
const DOCK_WORKSPACE_MIN = 200;

function getDockMaxHeight() {
  const dock = $('telemetryDock');
  const parentHeight = dock?.parentElement?.clientHeight || (window.innerHeight - 120);
  return Math.max(DOCK_MIN_HEIGHT, Math.round(parentHeight - DOCK_WORKSPACE_MIN));
}

function updateExpandDockBtn(heightPx) {
  const btn = $('expandDockBtn');
  if (!btn) return;
  const maxH = getDockMaxHeight();
  const isExpanded = heightPx >= Math.min(maxH - 12, Math.max(DOCK_DEFAULT_HEIGHT + 80, Math.round(maxH * 0.58)));
  btn.textContent = isExpanded ? '还原' : '放大';
  btn.classList.toggle('active', isExpanded);
}

function applyDockHeight(px, shouldSave = true) {
  const dock = $('telemetryDock');
  if (!dock) return DOCK_DEFAULT_HEIGHT;
  const clamped = Math.max(DOCK_MIN_HEIGHT, Math.min(getDockMaxHeight(), Math.round(px || DOCK_DEFAULT_HEIGHT)));
  dock.style.height = clamped + 'px';
  updateExpandDockBtn(clamped);
  if (shouldSave) saveUiState({ dockHeight: clamped });
  requestAnimationFrame(() => redrawScope());
  return clamped;
}

function applyDockView(mode, shouldSave = true) {
  const validMode = ['split', 'runs', 'logs'].includes(mode) ? mode : 'split';
  const tabs = $('dockViewTabs');
  if (tabs) {
    tabs.querySelectorAll('.segment-btn').forEach(b => {
      const active = b.dataset.dockView === validMode;
      b.classList.toggle('active', active);
      b.setAttribute('aria-selected', String(active));
    });
  }
  const body = $('dockBody');
  if (body) {
    body.classList.toggle('view-runs', validMode === 'runs');
    body.classList.toggle('view-logs', validMode === 'logs');
  }
  if (shouldSave) saveUiState({ dockView: validMode });
}

const dockViewTabsEl = $('dockViewTabs');
if (dockViewTabsEl) {
  dockViewTabsEl.onclick = e => {
    const btn = e.target.closest('[data-dock-view]');
    if (!btn) return;
    applyDockView(btn.dataset.dockView, true);
    const dock = $('telemetryDock');
    if (dock?.classList.contains('collapsed')) applyDockCollapsed(false, true);
  };
}

function toggleDockExpanded() {
  const dock = $('telemetryDock');
  if (!dock) return;
  if (dock.classList.contains('collapsed')) applyDockCollapsed(false, true);
  const currentH = Math.round(dock.getBoundingClientRect().height) || DOCK_DEFAULT_HEIGHT;
  const maxH = getDockMaxHeight();
  const expandedH = Math.min(maxH, Math.max(DOCK_MIN_HEIGHT + 60, Math.round((dock.parentElement?.clientHeight || 780) * 0.52)));
  const isAlreadyExpanded = currentH >= expandedH - 24;
  applyDockHeight(isAlreadyExpanded ? DOCK_DEFAULT_HEIGHT : expandedH, true);
}

if ($('expandDockBtn')) {
  $('expandDockBtn').onclick = toggleDockExpanded;
}

const dockResizerEl = $('dockResizer');
if (dockResizerEl) {
  let dragState = null;
  dockResizerEl.addEventListener('pointerdown', e => {
    if (e.button !== 0) return;
    const dock = $('telemetryDock');
    if (!dock) return;
    const wasCollapsed = dock.classList.contains('collapsed');
    const startHeight = wasCollapsed ? 38 : Math.round(dock.getBoundingClientRect().height);
    if (wasCollapsed) applyDockCollapsed(false, false);
    dock.classList.add('resizing');
    document.body.style.cursor = 'ns-resize';
    dragState = { pointerId: e.pointerId, startY: e.clientY, startHeight };
    dockResizerEl.setPointerCapture?.(e.pointerId);
    e.preventDefault();
  });

  dockResizerEl.addEventListener('pointermove', e => {
    if (!dragState || e.pointerId !== dragState.pointerId) return;
    const nextHeight = dragState.startHeight + (dragState.startY - e.clientY);
    applyDockHeight(nextHeight, false);
  });

  const finishDrag = e => {
    if (!dragState || e.pointerId !== dragState.pointerId) return;
    const dock = $('telemetryDock');
    if (dock) {
      dock.classList.remove('resizing');
      const finalH = applyDockHeight(Math.round(dock.getBoundingClientRect().height), true);
      saveUiState({ dockCollapsed: false, dockHeight: finalH });
    }
    document.body.style.cursor = '';
    try { dockResizerEl.releasePointerCapture?.(e.pointerId); } catch {}
    dragState = null;
  };
  dockResizerEl.addEventListener('pointerup', finishDrag);
  dockResizerEl.addEventListener('pointercancel', finishDrag);
  dockResizerEl.addEventListener('dblclick', toggleDockExpanded);
}

// 底部监控抽屉折叠/展开
function applyDockCollapsed(collapsed, shouldSave = true) {
  const dock = $('telemetryDock');
  if (!dock) return;
  dock.classList.toggle('collapsed', !!collapsed);
  const isCollapsed = dock.classList.contains('collapsed');
  const icon = $('toggleDockBtn')?.querySelector('use');
  if (icon) icon.setAttribute('href', isCollapsed ? '#icon-chevron-up' : '#icon-chevron-down');
  if (shouldSave) saveUiState({ dockCollapsed: isCollapsed });
  updateDockErrorBadge();
  requestAnimationFrame(() => redrawScope());
}

if ($('toggleDockBtn')) {
  $('toggleDockBtn').onclick = () => {
    const dock = $('telemetryDock');
    if (dock) applyDockCollapsed(!dock.classList.contains('collapsed'), true);
  };
}

// 恢复工作区视图持久化状态 (不含任何敏感凭据)
const initialUiState = loadUiState();
if (initialUiState.inspectorView) applyInspectorView(initialUiState.inspectorView, false);
if (initialUiState.dockView) applyDockView(initialUiState.dockView, false);
if (initialUiState.dockHeight) applyDockHeight(initialUiState.dockHeight, false);
if (initialUiState.dockCollapsed) applyDockCollapsed(true, false);

// 窗口尺寸变化时防抖重绘示波器与 SSE 画布 (防 DPR 模糊)
let resizeRedrawTimer = null;
window.addEventListener('resize', () => {
  clearTimeout(resizeRedrawTimer);
  resizeRedrawTimer = setTimeout(() => {
    const dock = $('telemetryDock');
    if (dock && !dock.classList.contains('collapsed') && dock.style.height) {
      applyDockHeight(parseInt(dock.style.height, 10), false);
    }
    redrawScope();
    window.lab?.redrawCanvases?.();
  }, 120);
});

// 效率快捷键: Alt+1/2/3 切页, / 聚焦当前搜索框, Esc 清空已聚焦搜索框
document.addEventListener('keydown', e => {
  if (document.querySelector('dialog[open]')) return;
  if (e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey) {
    if (e.key === '1') { e.preventDefault(); window.lab?.switchView?.('collectorPage'); return; }
    if (e.key === '2') { e.preventDefault(); window.lab?.switchView?.('algorithmPage'); return; }
    if (e.key === '3') { e.preventDefault(); window.lab?.switchView?.('verificationPage'); return; }
  }
  const active = document.activeElement;
  const isTyping = active && (
    active.tagName === 'INPUT' ||
    active.tagName === 'TEXTAREA' ||
    active.tagName === 'SELECT' ||
    active.isContentEditable
  );
  if (e.key === '/' && !isTyping && !e.ctrlKey && !e.metaKey && !e.altKey) {
    const searchEl = !$('collectorPage')?.hidden
      ? $('search')
      : (!$('algorithmPage')?.hidden ? $('algoSearch') : null);
    if (searchEl) {
      e.preventDefault();
      searchEl.focus();
      searchEl.select();
    }
    return;
  }
  if (e.key === 'Escape' && active && ['search', 'pointSearch', 'algoSearch'].includes(active.id)) {
    if (active.value) {
      active.value = '';
      active.dispatchEvent(new Event('input', { bubbles: true }));
    }
    active.blur();
  }
});

// 实时微秒时钟指示器 (μs)
setInterval(() => {
  const liveEl = $('liveMicros');
  if (liveEl) {
    const nowUs = (typeof performance !== 'undefined' && performance.timeOrigin)
      ? Math.round((performance.timeOrigin + performance.now()) * 1000)
      : Date.now() * 1000;
    liveEl.textContent = nowUs + ' μs';
  }
}, 100);

// 初始化：优先即时同步后台推流状态，保证刷新页面时状态绝不丢失
(async () => {
  await refreshStatus();
  if (!project.assets || !project.assets.collectors?.length) {
    await loadProductionBaseline();
  } else {
    renderProject();
    setTimeout(() => {
      if (currentCode && $('previewBtn') && !latestPacket) $('previewBtn').click();
    }, 120);
  }
  await refreshStatus();
})();

setInterval(refreshStatus, 1500);
