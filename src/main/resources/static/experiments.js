'use strict';
(() => {
  let catalog = null, currentProfile = '', sseController = null, sseEnabled = false, sseVersion = 0, lastRaw = null;
  let frameCounts = { RAW_DATA: 0, POINT_VALUES: 0, FEATURE_VALUES: 0, OVERVIEW_SNAPSHOT: 0 };
  let featureTrends = new Map();
  let currentView = 'collectorPage';
  let matrixFilter = 'all'; // 'all', 'mechanical', 'process'
  let faultOnlyFilter = false;
  let currentScenario = 'normal';

  const lastPushedMap = new Map(); // key -> { ts: Date.now(), mode: '...' }
  const selectedKeys = new Set();
  const componentFaults = new Map(); // key -> { enabled: true, healthState: 3, faultAlarmFlag: 1, delaySeconds: 0, durationSeconds: 0, score: 28.0 }

  function getFaultsPayload() {
    const obj = {};
    for (const [k, v] of componentFaults.entries()) {
      if (v && v.enabled) {
        obj[k] = {
          healthState: v.healthState,
          faultAlarmFlag: v.faultAlarmFlag,
          delaySeconds: v.delaySeconds,
          durationSeconds: v.durationSeconds,
          score: v.score
        };
      }
    }
    return Object.keys(obj).length ? obj : null;
  }

  const healthNames = ['0 · 正常', '1 · 关注', '2 · 预警', '3 · 报警'];
  const platform = () => {
    let base = 'http://127.0.0.1:18880';
    let collectorsPath = '/api/v1/collectors/list';
    let pointsPath = '/api/v1/points/list';
    let mapping = {};
    try {
      if (typeof project !== 'undefined' && project && project.platform) {
        if (project.platform.baseUrl) base = project.platform.baseUrl;
        if (project.platform.collectorsPath) collectorsPath = project.platform.collectorsPath;
        if (project.platform.pointsPath) pointsPath = project.platform.pointsPath;
        if (project.platform.mapping && typeof project.platform.mapping === 'object') mapping = project.platform.mapping;
      }
    } catch (_) {}
    let token = '';
    try {
      if (typeof secret === 'function') {
        token = secret().bearerToken || '';
      }
    } catch (_) {}
    return {
      baseUrl: base,
      collectorsPath,
      pointsPath,
      bearerToken: token,
      mapping
    };
  };
  function profileKey() { return project.id + '|' + platformSignature(); }

  function syncProject() {
    if (currentProfile !== profileKey()) {
      disconnectSse();
      catalog = null;
      currentProfile = profileKey();
      clearReception();
      loadAlgorithmBaseline();
    }
  }

  function switchView(view, shouldSave = true) {
    if (!['collectorPage', 'algorithmPage', 'verificationPage'].includes(view)) view = 'collectorPage';
    currentView = view;
    if (typeof notice === 'function') notice('');
    for (const id of ['collectorPage', 'algorithmPage', 'verificationPage']) $(id).hidden = id !== view;
    document.querySelectorAll('.nav-tabs [data-view]').forEach(b => {
      const isAct = b.dataset.view === view;
      b.classList.toggle('active', isAct);
      b.setAttribute('aria-selected', String(isAct));
    });
    if (shouldSave) window.fieldlabUiState?.save?.({ activeView: view });
    if (view === 'algorithmPage') {
      if (!catalog) loadAlgorithmBaseline();
      else renderMatrix();
    } else if (view === 'verificationPage') {
      loadComponents();
      redrawCanvases();
    }
    updateRuntime();
  }
  document.querySelectorAll('.nav-tabs [data-view]').forEach(b => b.onclick = () => switchView(b.dataset.view));
  $('sseClient').value = 'fieldlab-' + crypto.randomUUID().slice(0, 8);

  /* 载入生产级 86 组算法字典基准 (39 机械 + 47 工艺，共 767 特征，1128 子系统分组) */
  async function loadAlgorithmBaseline() {
    try {
      const res = await fetch('/baseline_algorithms.json');
      if (!res.ok) throw new Error('baseline_algorithms.json HTTP ' + res.status);
      const data = await res.json();

      const devicesMap = new Map();
      const subsystemsMap = new Map();
      const groups = data.groups.map(g => {
        if (!devicesMap.has(g.deviceCode)) {
          devicesMap.set(g.deviceCode, { id: g.deviceCode, code: g.deviceCode, name: g.deviceName });
        }
        const subCode = g.subsystemCode || g.deviceCode;
        const subName = g.subsystemName || g.deviceName;
        if (!subsystemsMap.has(subCode)) {
          subsystemsMap.set(subCode, { code: subCode, name: subName, deviceCode: g.deviceCode });
        }
        return {
          key: g.key,
          deviceCode: g.deviceCode,
          deviceName: g.deviceName,
          subsystemCode: subCode,
          subsystemName: subName,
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
        subsystems: Array.from(subsystemsMap.values()),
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
    const subsystems = catalog.subsystems || (() => {
      const m = new Map();
      for (const g of catalog.groups) {
        const sc = g.subsystemCode || g.deviceCode;
        if (!m.has(sc)) m.set(sc, { code: sc, name: g.subsystemName || g.deviceName, deviceCode: g.deviceCode });
      }
      return Array.from(m.values());
    })();
    catalog.subsystems = subsystems;
    $('algoActiveBadge').textContent = `${catalog.groups.length} 组算法 · ${subsystems.length} 子系统就绪 (1128)`;

    // 动态同步分类触发按钮的组数
    const jxCount = catalog.groups.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS')).length;
    const gyCount = catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).length;
    const jxBtnSpan = $('pushJxBtn')?.querySelector('span');
    if (jxBtnSpan) jxBtnSpan.textContent = `仅机械 (${jxCount})`;
    const gyBtnSpan = $('pushGyBtn')?.querySelector('span');
    if (gyBtnSpan) gyBtnSpan.textContent = `仅工艺 (${gyCount})`;

    // 动态同步筛选胶囊的组数
    const allPill = document.querySelector('[data-algo-filter="all"]');
    if (allPill) allPill.textContent = `全部 (${catalog.groups.length})`;
    const jxPill = document.querySelector('[data-algo-filter="mechanical"]');
    if (jxPill) jxPill.textContent = `机械 (${jxCount})`;
    const gyPill = document.querySelector('[data-algo-filter="process"]');
    if (gyPill) gyPill.textContent = `工艺 (${gyCount})`;

    // 填充按系统/子系统推送下拉选框
    const devFilter = $('algoDeviceFilter');
    if (devFilter) {
      devFilter.innerHTML = [
        `<option value="all">全厂全部 (${catalog.groups.length} 组 + 智能调控)</option>`,
        `<optgroup label="按工艺子系统 (1128 报文根键)">`,
        ...subsystems.map(s => {
          const count = catalog.groups.filter(g => (g.subsystemCode || g.deviceCode) === s.code).length;
          return `<option value="sub:${escapeHtml(s.code)}">${escapeHtml(s.name)} (${escapeHtml(s.code)} · ${count}组)</option>`;
        }),
        `</optgroup>`,
        `<optgroup label="按五大系统设备">`,
        ...catalog.devices.map(d => {
          const count = catalog.groups.filter(g => g.deviceCode === d.code).length;
          return `<option value="${escapeHtml(d.code)}">${escapeHtml(d.name || d.code)} (${escapeHtml(d.code)} · ${count}组)</option>`;
        }),
        `</optgroup>`
      ].join('');

      devFilter.onchange = () => {
        matrixFilter = devFilter.value;
        updateMatrixFilterPills();
        renderMatrix();
      };
    }

    initControlParamsGrid();
    renderMatrix();
  }

  const DEFAULT_CTRL_ROWS = [
    { name: 'PLC_FTGT_AIR_FLOW_SET_1', present: 0.9, lower: 0.81, upper: 0.99 },
    { name: 'PLC_FTGT_SCR_SPD_SET_1', present: 0.9, lower: 0.88, upper: 0.92 },
    { name: 'PLC_FTGT_OPEN_PCT_1', present: 30.0, lower: 29.0, upper: 31.0 },
    { name: 'PLC_FTGT_OPEN_PCT_3', present: 30.0, lower: 29.0, upper: 31.0 }
  ];

  function initControlParamsGrid() {
    const grid = $('ctrlParamsGrid');
    if (!grid || grid.dataset.ready === '1') return;
    grid.dataset.ready = '1';
    const header = `<span style="color:var(--text-faint);">调控设定测点</span>
      <span style="color:var(--text-faint); text-align:center;">当前值</span>
      <span style="color:var(--text-faint); text-align:center;">下限</span>
      <span style="color:var(--text-faint); text-align:center;">上限</span>`;
    const rows = DEFAULT_CTRL_ROWS.map((r, i) => `
      <span class="mono" style="font-size:10px; color:var(--text-main); overflow:hidden; text-overflow:ellipsis; white-space:nowrap;" title="${r.name}">${r.name.replace('PLC_FTGT_', '')}</span>
      <input type="number" step="0.01" id="ctrlPresent_${i}" value="${r.present}" style="height:22px; font-size:10px; font-family:var(--font-mono); text-align:center; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm); color:var(--text-main); width:100%;">
      <input type="number" step="0.01" id="ctrlLower_${i}" value="${r.lower}" style="height:22px; font-size:10px; font-family:var(--font-mono); text-align:center; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm); color:var(--text-main); width:100%;">
      <input type="number" step="0.01" id="ctrlUpper_${i}" value="${r.upper}" style="height:22px; font-size:10px; font-family:var(--font-mono); text-align:center; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm); color:var(--text-main); width:100%;">
    `).join('');
    grid.innerHTML = header + rows;
  }

  function getControlConfig() {
    const names = DEFAULT_CTRL_ROWS.map(r => r.name);
    const present = DEFAULT_CTRL_ROWS.map((r, i) => Number($(`ctrlPresent_${i}`)?.value ?? r.present));
    const lower = DEFAULT_CTRL_ROWS.map((r, i) => Number($(`ctrlLower_${i}`)?.value ?? r.lower));
    const upper = DEFAULT_CTRL_ROWS.map((r, i) => Number($(`ctrlUpper_${i}`)?.value ?? r.upper));
    return {
      state: Number($('ctrlStateSelect')?.value ?? 0),
      names,
      present,
      lower,
      upper,
      weightSamples: Number($('ctrlWeightSamples')?.value ?? 64)
    };
  }

  function formatGroupFieldsSummary(g, isPlc) {
    if (isPlc) return 'gy_feature';
    const typeCounts = new Map();
    const fieldMap = {
      vibration: 'vib',
      vib: 'vib',
      current: 'current',
      voltage: 'voltage',
      acoustic_emission: 'AE',
      ae: 'AE',
      differential_pressure: 'DP',
      pressure: 'DP',
      noise: 'noise',
      temperature: 'temp',
      temp: 'temp',
      leak: 'leak'
    };
    for (const f of g.features || []) {
      const t = f.type || 'vibration';
      typeCounts.set(t, (typeCounts.get(t) || 0) + 1);
    }
    return Array.from(typeCounts.entries()).map(([t, cnt]) => `${fieldMap[t] || t}(${cnt})`).join(' · ');
  }

  function filterAlgoGroups(groups) {
    let list = groups || [];
    if (matrixFilter === 'mechanical') {
      list = list.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS'));
    } else if (matrixFilter === 'process') {
      list = list.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS'));
    } else if (matrixFilter && matrixFilter.startsWith('sub:')) {
      const sub = matrixFilter.slice(4);
      list = list.filter(g => (g.subsystemCode || g.deviceCode) === sub);
    } else if (matrixFilter && matrixFilter !== 'all') {
      list = list.filter(g => g.deviceCode === matrixFilter);
    }
    return list;
  }

  $('loadAlgoBaselineBtn').onclick = () => {
    loadAlgorithmBaseline();
    toast(`已重新载入全厂 ${catalog?.groups?.length || 86} 组算法基准字典`);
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

  function getVisibleMatrixGroups() {
    if (!catalog) return [];
    let list = filterAlgoGroups(catalog.groups);
    if (faultOnlyFilter) {
      list = list.filter(g => componentFaults.get(g.key)?.enabled);
    }
    const query = ($('algoSearch')?.value || '').trim().toLowerCase();
    if (query) {
      list = list.filter(g =>
        (g.deviceCode && g.deviceCode.toLowerCase().includes(query)) ||
        (g.deviceName && g.deviceName.toLowerCase().includes(query)) ||
        (g.subsystemCode && g.subsystemCode.toLowerCase().includes(query)) ||
        (g.subsystemName && g.subsystemName.toLowerCase().includes(query)) ||
        (g.componentCode && g.componentCode.toLowerCase().includes(query)) ||
        (g.componentName && g.componentName.toLowerCase().includes(query)) ||
        (g.algorithmCode && g.algorithmCode.toLowerCase().includes(query)) ||
        (g.features || []).some(f => f.code && f.code.toLowerCase().includes(query))
      );
    }
    return list;
  }

  /* 渲染 86 组算法矩阵全景表 */
  function renderMatrix() {
    const tbody = $('algoMatrixTbody');
    if (!tbody || !catalog) return;

    const jxScore = Number($('jxScoreRange').value);
    const gyScore = Number($('gyScoreRange').value);
    const globalHealth = Number($('algorithmHealth').value);

    const faultCount = Array.from(componentFaults.values()).filter(v => v && v.enabled).length;
    if ($('algoFaultCount')) $('algoFaultCount').textContent = String(faultCount);
    if ($('algoClearAllFaultsBtn')) $('algoClearAllFaultsBtn').hidden = faultCount === 0;
    if ($('algoFaultOnlyBtn')) $('algoFaultOnlyBtn').classList.toggle('active', faultOnlyFilter);

    const list = getVisibleMatrixGroups();

    $('algoListCount').textContent = list.length;

    tbody.innerHTML = list.length ? list.map((g, idx) => {
      const isPlc = g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS');
      const subCode = g.subsystemCode || g.deviceCode;
      const fieldsSummary = formatGroupFieldsSummary(g, isPlc);
      let score = isPlc ? gyScore : jxScore;
      let health = isPlc ? null : globalHealth;

      // 部件故障独立配置检查
      const cf = componentFaults.get(g.key);
      const hasFault = cf && cf.enabled;

      let anomalyNote = '';
      let healthTag = '';

      if (hasFault) {
        if (isPlc) {
          score = cf.score != null ? cf.score : 52.0;
          anomalyNote = '<span style="color:var(--danger); font-size:9px;">[设定异常]</span>';
          healthTag = `<span class="badge error mono" style="font-size:9px; cursor:pointer;" data-fault-btn="${escapeHtml(g.key)}" title="工艺效能异常 (延时${cf.delaySeconds||0}s, 持续${cf.durationSeconds ? cf.durationSeconds+'s' : '永久'})">🔴 效能异常${cf.delaySeconds ? `(${cf.delaySeconds}s后)` : ''}</span>`;
        } else {
          health = cf.healthState != null ? cf.healthState : 3;
          score = cf.score != null ? cf.score : (health >= 3 ? 28.0 : (health === 2 ? 42.0 : 65.0));
          anomalyNote = `<span style="color:var(--danger); font-size:9px;">[设定${health === 3 ? '报警' : '预警'}]</span>`;
          const hText = healthNames[health]?.split('·')[1]?.trim() || health;
          healthTag = `<span class="badge ${health >= 3 ? 'error' : (health === 2 ? 'warning' : 'info')} mono" style="font-size:9px; cursor:pointer;" data-fault-btn="${escapeHtml(g.key)}" title="故障已注入 (标记:${cf.faultAlarmFlag}, 状态:${health}, 延时${cf.delaySeconds||0}s, 持续${cf.durationSeconds ? cf.durationSeconds+'s' : '永久'})">🔴 故障[${hText}]${cf.delaySeconds ? `(${cf.delaySeconds}s后)` : ''}</span>`;
        }
      } else {
        // 工况异常高亮 (真实 wd-process 湿法冶炼系统工况)
        if ((currentScenario === 'pump_cavitation' || currentScenario === 'bearing_warn') && (g.deviceCode.includes('FEED') || g.key.includes('P221'))) {
          score = 42.0; health = 2; anomalyNote = '<span style="color:var(--warning); font-size:9px;">[气蚀预警]</span>';
        } else if ((currentScenario === 'vacuum_anomaly' || currentScenario === 'preheater_plug') && (g.deviceCode.includes('FILT') || g.key.includes('V116'))) {
          score = 52.0; anomalyNote = '<span style="color:var(--danger); font-size:9px;">[真空异常]</span>';
        } else if ((currentScenario === 'exhaust_alarm' || currentScenario === 'cooler_alarm') && (g.deviceCode.includes('FTGT') || g.key.includes('W406'))) {
          score = 28.0; health = 3; anomalyNote = '<span style="color:var(--danger); font-size:9px;">[风机报警]</span>';
        }

        healthTag = isPlc
          ? '<span style="color:var(--text-muted); font-size:10px;">工艺效能</span>'
          : `<span class="badge ${health === 0 ? 'success' : health === 1 ? 'warning' : 'error'}">${healthNames[health] || health}</span>`;
      }

      const isPushed = lastPushedMap.has(g.key);
      const isChecked = selectedKeys.has(g.key);
      const rowClass = isChecked ? 'row-selected' : (isPushed ? (isPlc ? 'row-pushed-gy' : 'row-pushed') : '');

      return `<tr class="${rowClass}" data-group-key="${escapeHtml(g.key)}" title="双击行可快捷配置部件故障注入">
        <td style="text-align:center;">
          <input type="checkbox" class="algo-row-cb" data-key="${escapeHtml(g.key)}" ${isChecked ? 'checked' : ''} style="cursor:pointer; width:13px; height:13px; accent-color:var(--accent);">
        </td>
        <td class="mono" style="color:var(--text-faint); font-size:10px;">${idx + 1}</td>
        <td><strong>${escapeHtml(g.subsystemName || g.deviceName || g.deviceCode)}</strong><br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.deviceCode)} / <span style="color:var(--accent);">${escapeHtml(subCode)}</span></small></td>
        <td><strong>${escapeHtml(g.componentName || '设备级')}</strong> ${anomalyNote}<br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.componentCode || '—')}</small></td>
        <td><span class="badge-tag ${isPlc ? 'plc' : 'daq'}">${isPlc ? '工艺 GY' : '机械 JX'}</span></td>
        <td class="mono" style="font-size:10px; color:var(--text-muted);">${escapeHtml(fieldsSummary)}</td>
        <td class="mono" style="font-size:11px;">${g.features.length} 维</td>
        <td class="mono" style="font-weight:700; color:${isPlc ? 'var(--success)' : 'var(--accent)'}; font-size:12px;">${score.toFixed(1)}</td>
        <td>${healthTag}</td>
        <td style="text-align:right;">
          <div style="display:flex; align-items:center; justify-content:flex-end; gap:4px;">
            <button class="ghost-btn" style="height:22px; font-size:10px; padding:0 6px; ${hasFault ? 'color:var(--danger); border-color:var(--danger); font-weight:700; background:var(--danger-subtle);' : ''}" data-fault-btn="${escapeHtml(g.key)}" title="点击配置部件故障注入参数">⚙️ ${hasFault ? '已设故障' : '故障'}</button>
            ${isPushed ? '<span class="pushed-badge">● 已推送</span>' : '<span style="font-size:10px; color:var(--text-faint); margin-right:2px;">待推</span>'}
            <button class="ghost-btn" style="height:22px; font-size:10px; padding:0 6px;" data-push-single="${escapeHtml(g.key)}">${isPushed ? '重推' : '单组'}</button>
          </div>
        </td>
      </tr>`;
    }).join('') : '<tr><td colspan="10" style="text-align:center; padding:20px; color:var(--text-muted);">未搜索到匹配算法部件</td></tr>';

    // 绑定故障设置按钮事件
    tbody.querySelectorAll('[data-fault-btn]').forEach(btn => {
      btn.onclick = (e) => {
        e.stopPropagation();
        openFaultDialog(btn.dataset.faultBtn);
      };
    });

    // 绑定行复选框联动
    tbody.querySelectorAll('.algo-row-cb').forEach(cb => {
      cb.onchange = (e) => {
        e.stopPropagation();
        const k = cb.dataset.key;
        if (cb.checked) selectedKeys.add(k);
        else selectedKeys.delete(k);
        updateSelectedUI(list);
      };
    });

    // 绑定单组推送事件
    tbody.querySelectorAll('[data-push-single]').forEach(btn => {
      btn.onclick = (e) => {
        e.stopPropagation();
        action(async () => {
          await pushAlgorithms({ mode: 'single', groupKey: btn.dataset.pushSingle });
        }, btn);
      };
    });

    // 双击行打开故障注入配置对话框
    tbody.querySelectorAll('tr[data-group-key]').forEach(tr => {
      tr.ondblclick = (e) => {
        if (e.target.closest('button,input,select,a')) return;
        openFaultDialog(tr.dataset.groupKey);
      };
    });

    syncSelectAllCheckbox(list);
  }

  function updateSelectedUI(list) {
    const selCount = selectedKeys.size;
    const btn = $('pushSelectedBtn');
    const clearBtn = $('clearSelectedBtn');
    const cntEl = $('algoSelectedCount');
    if (cntEl) cntEl.textContent = selCount;
    if (btn) btn.style.display = selCount > 0 ? 'inline-flex' : 'none';
    if (clearBtn) clearBtn.style.display = selCount > 0 ? 'inline-flex' : 'none';
    syncSelectAllCheckbox(list);
    document.querySelectorAll('#algoMatrixTbody tr').forEach(tr => {
      const cb = tr.querySelector('.algo-row-cb');
      if (cb) {
        tr.classList.toggle('row-selected', cb.checked);
      }
    });
  }

  if ($('clearSelectedBtn')) {
    $('clearSelectedBtn').onclick = () => {
      if (!selectedKeys.size) return;
      selectedKeys.clear();
      const list = getVisibleMatrixGroups();
      renderMatrix();
      updateSelectedUI(list);
    };
  }

  function syncSelectAllCheckbox(list) {
    const allCb = $('algoSelectAll');
    if (!allCb || !list || !list.length) return;
    const allVisibleSelected = list.every(g => selectedKeys.has(g.key));
    const someVisibleSelected = list.some(g => selectedKeys.has(g.key));
    allCb.checked = allVisibleSelected;
    allCb.indeterminate = !allVisibleSelected && someVisibleSelected;
  }

  const masterSelectAll = $('algoSelectAll');
  if (masterSelectAll) {
    masterSelectAll.onchange = () => {
      const list = getVisibleMatrixGroups();
      if (masterSelectAll.checked) {
        list.forEach(g => selectedKeys.add(g.key));
      } else {
        list.forEach(g => selectedKeys.delete(g.key));
      }
      renderMatrix();
      updateSelectedUI(list);
    };
  }

  if ($('algoFaultOnlyBtn')) {
    $('algoFaultOnlyBtn').onclick = () => {
      faultOnlyFilter = !faultOnlyFilter;
      renderMatrix();
    };
  }

  if ($('algoClearAllFaultsBtn')) {
    $('algoClearAllFaultsBtn').onclick = () => {
      const cnt = Array.from(componentFaults.values()).filter(v => v && v.enabled).length;
      if (!cnt) return;
      if (!confirm(`确认清除全部 ${cnt} 个部件的故障注入配置并恢复基线状态？`)) return;
      componentFaults.clear();
      faultOnlyFilter = false;
      renderMatrix();
      toast('已清除全部部件故障配置，恢复正常基线');
    };
  }

  if ($('jumpSseFromTab2')) {
    $('jumpSseFromTab2').onclick = () => {
      jumpToSse({ channel: 'features' });
    };
  }

  // 搜索框联动
  $('algoSearch').oninput = renderMatrix;

  // 过滤分类切换
  document.querySelectorAll('[data-algo-filter]').forEach(btn => {
    btn.onclick = () => {
      matrixFilter = btn.dataset.algoFilter;
      updateMatrixFilterPills();
      renderMatrix();
    };
  });

  // 场景预设切换 (对齐真实 wd-process 湿法冶炼系统工况，切换前先清空旧故障)
  document.querySelectorAll('.pill-scenario').forEach(pill => {
    pill.onclick = () => {
      document.querySelectorAll('.pill-scenario').forEach(p => p.classList.remove('active'));
      pill.classList.add('active');
      currentScenario = pill.dataset.scenario;

      // 切换场景前统一清除上次注入的部件故障并复位全局基线
      componentFaults.clear();
      $('jxScoreRange').value = 94.5; $('jxScoreVal').textContent = '94.5 分';
      $('gyScoreRange').value = 91.0; $('gyScoreVal').textContent = '91.0 分';
      setHealthState(0);

      if (currentScenario === 'normal') {
        toast('已应用: 全系统平稳健康基线 (所有部件已复位正常)');
      } else if (currentScenario === 'pump_cavitation' || currentScenario === 'bearing_warn') {
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FEED') || g.key.includes('P221')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 1, healthState: 2, delaySeconds: 0, durationSeconds: 0, score: 42.0 });
          }
        });
        toast('已注入: 供料草酸计量泵气蚀预警 (仅 FEED P221: healthState=2, faultAlarmFlag=1)');
      } else if (currentScenario === 'vacuum_anomaly' || currentScenario === 'preheater_plug') {
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FILT') || g.key.includes('V116')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 0, healthState: 0, delaySeconds: 0, durationSeconds: 0, score: 52.0 });
          }
        });
        toast('已注入: 过滤系统真空缓冲罐压差异常 (仅 FILT V116: gy效能评分 52.0)');
      } else if (currentScenario === 'exhaust_alarm' || currentScenario === 'cooler_alarm') {
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FTGT') || g.key.includes('W406')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 1, healthState: 3, delaySeconds: 0, durationSeconds: 0, score: 28.0 });
          }
        });
        toast('已注入: 炉尾气处理引风机过载报警 (仅 FTGT W406: healthState=3, faultAlarmFlag=1)');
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
    const expectedUri = window.fieldlabExpectedBrokerUri ? window.fieldlabExpectedBrokerUri() : null;
    if (runtime && runtime.connected && (!expectedUri || !runtime.broker || runtime.broker === expectedUri)) return;
    const brokerLabel = `${project.broker.host}:${project.broker.port}`;
    window.fieldlabEnsureBrokerPassword?.();
    notice(`正在连接 MQTT Broker (${brokerLabel})...`);
    try {
      const pwd = secret().password ?? '';
      await api('/brokers/connect', { ...project.broker, password: pwd });
      await refreshStatus();
      notice('');
    } catch (e) {
      notice('');
      throw new Error(`MQTT Broker (${brokerLabel}) 未连接: ${e.message}，请确保服务已启动`);
    }
  }

  function highPrecisionMicros() {
    let us;
    if (typeof performance !== 'undefined' && performance.timeOrigin && performance.now) {
      us = Math.round((performance.timeOrigin + performance.now()) * 1000);
    } else {
      us = Date.now() * 1000;
    }
    if (us % 1000 === 0) {
      us += Math.floor(Math.random() * 998 + 1);
    }
    return us;
  }

  function buildPushRequest(mode = 'all', extra = {}) {
    if (!catalog) throw Error('请先载入算法配置基线');
    return {
      catalogId: catalog.id,
      producerCode: $('algoProducer')?.value.trim() || 'ALG_SIM_01',
      mode,
      deviceCode: extra.deviceCode || null,
      subsystemCode: extra.subsystemCode || null,
      groupKey: extra.groupKey || null,
      groupKeys: extra.groupKeys || null,
      healthState: Number($('algorithmHealth')?.value || 0),
      faultAlarmFlag: Number($('algorithmFault')?.value || 0),
      jxScore: Number($('jxScoreRange')?.value || 94.5),
      dqScore: Number($('dqScoreInput')?.value || 0),
      gyScore: Number($('gyScoreRange')?.value || 91.0),
      scenario: currentScenario,
      addNoise: !!$('algoAddNoise')?.checked,
      includeCorrelation: $('algoIncludeCorr') ? !!$('algoIncludeCorr').checked : true,
      includeImportance: $('algoIncludeImp') ? !!$('algoIncludeImp').checked : true,
      control: getControlConfig(),
      ts: highPrecisionMicros(),
      faults: getFaultsPayload()
    };
  }

  let lastReceipt = null;
  let activeInspectorTab = 'receipt';

  function switchInspectorTab(tab) {
    activeInspectorTab = tab;
    document.querySelectorAll('[data-inspector-tab]').forEach(b => {
      b.classList.toggle('active', b.dataset.inspectorTab === tab);
    });
    renderInspector();
  }

  function updateCategoryPushButtons() {
    ['pushJxBtn', 'pushGyBtn', 'pushControlBtn', 'pushDeviceBtn', 'pushSelectedBtn'].forEach(id => {
      const el = $(id);
      if (el) el.classList.remove('active');
    });
  }

  function updateMatrixFilterPills() {
    document.querySelectorAll('[data-algo-filter]').forEach(b => {
      b.classList.toggle('active', b.dataset.algoFilter === matrixFilter);
    });
    const devFilter = $('algoDeviceFilter');
    if (devFilter) {
      const hasOpt = Array.from(devFilter.options).some(o => o.value === matrixFilter);
      if (hasOpt) devFilter.value = matrixFilter;
      else if (matrixFilter === 'all') devFilter.value = 'all';
    }
    if (matrixFilter === 'mechanical') {
      updateCategoryPushButtons('jx');
    } else if (matrixFilter === 'process') {
      updateCategoryPushButtons('gy');
    } else if (matrixFilter && (matrixFilter.startsWith('sub:') || ['FEED', 'FILT', 'FTGT', 'CAS', 'NPCS'].includes(matrixFilter))) {
      updateCategoryPushButtons('device');
    } else {
      updateCategoryPushButtons(null);
    }
  }

  function renderInspector() {
    const meta = $('algoReceiptMeta');
    const content = $('algoInspectorContent');
    if (!content) return;

    if (!lastReceipt) {
      content.innerHTML = '<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:180px;">点击“单次推送”、“仅调控 (FTGT)”或“预览 1128 报文”，在此实时查看符合主系统 18880 1128 契约的 JSON 报文与确认回执。</pre>';
      if (meta) meta.textContent = '等待推送';
      return;
    }

    if (activeInspectorTab === 'receipt') {
      if (meta) meta.textContent = `已确认推送 ${lastReceipt.totalGroups} 组对象 · ${new Date(lastReceipt.ts / 1000).toLocaleTimeString()}`;
      const scopeSet = new Set();
      if (lastReceipt.packets) {
        for (const p of lastReceipt.packets) {
          if (p && p.payload && typeof p.payload === 'object' && !Array.isArray(p.payload)) {
            for (const key of Object.keys(p.payload)) {
              scopeSet.add(key === 'process_ctrl' ? 'FTGT_process (智能调控)' : key);
            }
          }
        }
      }
      const coveredText = scopeSet.size
        ? Array.from(scopeSet).join(' · ')
        : (lastReceipt.devicesCount ? `覆盖 ${lastReceipt.devicesCount} 个子系统` : '1128 子系统推送');

      content.innerHTML = `
        <div style="display:grid; grid-template-columns:repeat(5, 1fr); gap:8px; margin-bottom:8px;">
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--text-muted);">已确认总对象</div>
            <div style="font-size:16px; font-weight:800; color:var(--text-main); font-family:var(--font-mono);">${lastReceipt.totalGroups} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--accent);">状态表征 (jx · 1s)</div>
            <div style="font-size:16px; font-weight:800; color:var(--accent); font-family:var(--font-mono);">${lastReceipt.mechanicalGroups || 0} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--success);">关键参数 (gy · 50ms)</div>
            <div style="font-size:16px; font-weight:800; color:var(--success); font-family:var(--font-mono);">${lastReceipt.processGroups || 0} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--warning);">智能调控 (control)</div>
            <div style="font-size:16px; font-weight:800; color:var(--warning); font-family:var(--font-mono);">${lastReceipt.controlGroups || 0} 组</div>
          </div>
          <div class="stat-card" style="padding:8px 10px; background:var(--surface); border:1px solid var(--border); border-radius:var(--radius-sm);">
            <div style="font-size:10px; color:var(--text-muted);">微秒业务时间戳</div>
            <div style="font-size:11px; font-weight:700; color:var(--text-main); font-family:var(--font-mono); padding-top:4px;">${lastReceipt.ts}</div>
          </div>
        </div>
        <div style="font-size:11px; color:var(--text-muted); line-height:1.6; background:var(--surface); padding:8px 10px; border-radius:var(--radius-sm); border:1px solid var(--border);">
          <div><strong>上行工业主题:</strong> <span class="mono" style="color:var(--text-main);">${escapeHtml((lastReceipt.topics || []).join(' · '))}</span></div>
          <div><strong>覆盖 1128 根键:</strong> <span class="mono">${escapeHtml(coveredText)}</span></div>
          <div><strong>状态响应断言:</strong> <span class="badge success">${escapeHtml(lastReceipt.status)}</span> · 报文数 ${(lastReceipt.packets || []).length}</div>
        </div>
      `;
    } else if (activeInspectorTab === 'jx' || activeInspectorTab === 'gy' || activeInspectorTab === 'control') {
      const marker = `/${activeInspectorTab}/`;
      const packet = lastReceipt.packets?.find(p => p.topic.includes(marker));
      if (packet) {
        content.innerHTML = `<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:220px;">${escapeHtml(JSON.stringify(packet, null, 2))}</pre>`;
      } else {
        const labels = { jx: '状态表征 (jx)', gy: '关键控制参数 (gy)', control: '智能调控 (control)' };
        const available = (lastReceipt.packets || []).map(p => p.topic.includes('/jx/') ? 'jx' : (p.topic.includes('/gy/') ? 'gy' : 'control'));
        content.innerHTML = `<div style="padding:20px; text-align:center; color:var(--text-muted); font-size:12px; background:var(--surface); border:1px dashed var(--border); border-radius:var(--radius-sm);">
          本次报文不含【${labels[activeInspectorTab]}】。
          ${available.length ? `<div style="margin-top:8px; display:flex; gap:8px; justify-content:center;">${available.map(t => `<button type="button" class="ghost-btn sm" data-switch-ins="${t}">👉 查看 ${labels[t]}</button>`).join('')}</div>` : ''}
        </div>`;
        content.querySelectorAll('[data-switch-ins]').forEach(b => {
          b.onclick = () => switchInspectorTab(b.dataset.switchIns);
        });
      }
    }
  }

  document.querySelectorAll('[data-inspector-tab]').forEach(btn => {
    btn.onclick = () => {
      switchInspectorTab(btn.dataset.inspectorTab);
    };
  });

  /* 核心推送方法 */
  async function pushAlgorithms(params) {
    if (!catalog) await loadAlgorithmBaseline();
    await ensureBrokerConnected();
    const req = buildPushRequest(params.mode, params);
    const receipt = await api('/algorithms/push-all', req);
    lastReceipt = receipt;

    // 记录本次推送的算法组
    let pushedKeys = [];
    let desc = '';
    if (params.mode === 'jx') {
      pushedKeys = catalog.groups.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS')).map(g => g.key);
      desc = `状态表征 jx (${pushedKeys.length}组)`;
    } else if (params.mode === 'gy') {
      pushedKeys = catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).map(g => g.key);
      desc = `关键参数 gy (${pushedKeys.length}组)`;
    } else if (params.mode === 'control') {
      pushedKeys = [];
      desc = '智能调控 FTGT_process';
    } else if (params.mode === 'all') {
      pushedKeys = catalog.groups.map(g => g.key);
      desc = `全厂 1128 全量 (${pushedKeys.length}组 + 调控)`;
    } else if (params.mode === 'subsystem') {
      pushedKeys = catalog.groups.filter(g => (g.subsystemCode || g.deviceCode) === params.subsystemCode).map(g => g.key);
      desc = `子系统 [${params.subsystemCode}] (${pushedKeys.length}组)`;
    } else if (params.mode === 'device') {
      pushedKeys = catalog.groups.filter(g => g.deviceCode === params.deviceCode).map(g => g.key);
      const devName = catalog.devices.find(d => d.code === params.deviceCode)?.name || params.deviceCode;
      desc = `${devName} [${params.deviceCode}] (${pushedKeys.length}组)`;
    } else if (params.mode === 'single') {
      pushedKeys = [params.groupKey];
      desc = `单组 [${params.groupKey}]`;
    } else if (params.mode === 'selected') {
      pushedKeys = params.groupKeys || [];
      desc = `自定义勾选 (${pushedKeys.length}组)`;
    }

    const now = Date.now();
    for (const k of pushedKeys) {
      lastPushedMap.set(k, { ts: now, mode: params.mode });
    }

    const badge = $('algoPushedSummaryBadge');
    if (badge) {
      badge.style.display = 'inline-flex';
      badge.className = 'badge-tag success mono';
      badge.textContent = `● 已推送: ${desc} · ${new Date().toLocaleTimeString()}`;
    }

    renderMatrix();
    renderInspector();

    if (params.mode === 'jx') {
      toast(`⚡ 成功发布 ${pushedKeys.length} 组状态表征 (jx) 1128 报文！`);
    } else if (params.mode === 'gy') {
      toast(`⚡ 成功发布 ${pushedKeys.length} 组关键控制参数 (gy) 1128 报文！`);
    } else if (params.mode === 'control') {
      toast(`🎛️ 成功发布智能调控 (FTGT_process) 报文！`);
    } else if (params.mode === 'all') {
      toast(`⚡ 成功发布全厂 1128 三类算法报文 (${receipt.totalGroups} 组对象)！`);
    } else if (params.mode === 'subsystem') {
      toast(`⚡ 成功发布子系统 [${params.subsystemCode}] 下的 ${receipt.totalGroups} 组算法结果！`);
    } else if (params.mode === 'device') {
      toast(`⚡ 成功发布系统 [${params.deviceCode}] 下的 ${receipt.totalGroups} 组算法结果！`);
    } else if (params.mode === 'selected') {
      toast(`⚡ 成功发布自定义勾选的 ${pushedKeys.length} 组算法结果！`);
    } else if (params.mode === 'single') {
      toast(`⚡ 成功发布单组算法 [${params.groupKey}] 结果！`);
    } else {
      toast(`⚡ 成功发布 ${receipt.totalGroups} 组对象！`);
    }
  }

  $('pushJxBtn').onclick = () => action(async () => {
    switchInspectorTab('jx');
    await pushAlgorithms({ mode: 'jx' });
  }, $('pushJxBtn'));

  $('pushGyBtn').onclick = () => action(async () => {
    switchInspectorTab('gy');
    await pushAlgorithms({ mode: 'gy' });
  }, $('pushGyBtn'));

  const pushCtrlBtn = $('pushControlBtn');
  if (pushCtrlBtn) {
    pushCtrlBtn.onclick = () => action(async () => {
      switchInspectorTab('control');
      await pushAlgorithms({ mode: 'control' });
    }, pushCtrlBtn);
  }

  const pushDevBtn = $('pushDeviceBtn');
  if (pushDevBtn) {
    pushDevBtn.onclick = () => action(async () => {
      const sel = $('algoDeviceFilter').value;
      if (sel === 'all') {
        await pushAlgorithms({ mode: 'all' });
      } else if (sel.startsWith('sub:')) {
        await pushAlgorithms({ mode: 'subsystem', subsystemCode: sel.slice(4) });
      } else {
        await pushAlgorithms({ mode: 'device', deviceCode: sel });
      }
    }, pushDevBtn);
  }

  const pushSelBtn = $('pushSelectedBtn');
  if (pushSelBtn) {
    pushSelBtn.onclick = () => action(async () => {
      if (!selectedKeys.size) return;
      const keys = Array.from(selectedKeys);
      await pushAlgorithms({ mode: 'selected', groupKeys: keys });
    }, pushSelBtn);
  }

  $('previewAllBtn').onclick = () => action(async () => {
    updateCategoryPushButtons(null);
    if (!catalog) await loadAlgorithmBaseline();
    const req = buildPushRequest('all');
    const packets = await api('/algorithms/preview-all', req);
    lastReceipt = {
      ts: req.ts,
      totalGroups: catalog.groups.length + 1,
      mechanicalGroups: catalog.groups.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS')).length,
      processGroups: catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).length,
      controlGroups: packets.some(p => p.topic.includes('/control/')) ? 1 : 0,
      devicesCount: (catalog.subsystems || catalog.devices).length,
      topics: packets.map(p => p.topic),
      packets,
      status: 'preview-only'
    };
    renderInspector();
    toast(`全量 1128 算法报文预览生成成功 (${packets.length} 路报文: jx + gy + control)`);
  }, $('previewAllBtn'));

  $('copyAlgoJsonBtn').onclick = () => {
    let text = '';
    if (activeInspectorTab === 'jx' || activeInspectorTab === 'gy' || activeInspectorTab === 'control') {
      const p = lastReceipt?.packets?.find(p => p.topic.includes(`/${activeInspectorTab}/`));
      text = p ? JSON.stringify(p, null, 2) : '';
    } else {
      text = JSON.stringify(lastReceipt, null, 2);
    }
    if (text) {
      copyTextToClipboard(text, '已复制报文内容至剪贴板');
    } else {
      toast('暂无可复制报文内容', true);
    }
  };

  /* 全量算法持续自动推流调度 (机械 1000ms + 工艺 50ms + 智能调控 1000ms) */
  $('startAlgoLoopBtn').onclick = () => action(async () => {
    if (!catalog) await loadAlgorithmBaseline();
    await ensureBrokerConnected();
    const includeControl = $('algoLoopControl') ? !!$('algoLoopControl').checked : true;
    const req = {
      catalogId: catalog?.id || 'baseline-algorithms-v2',
      producerCode: $('algoProducer')?.value.trim() || 'ALG_SIM_01',
      intervalMs: 1000,
      jxIntervalMs: 1000,
      gyIntervalMs: 50,
      controlIntervalMs: 1000,
      includeControl,
      healthState: Number($('algorithmHealth')?.value || 0),
      faultAlarmFlag: Number($('algorithmFault')?.value || 0),
      jxScore: Number($('jxScoreRange')?.value || 94.5),
      dqScore: Number($('dqScoreInput')?.value || 0),
      gyScore: Number($('gyScoreRange')?.value || 91.0),
      scenario: currentScenario,
      addNoise: !!$('algoAddNoise')?.checked,
      includeCorrelation: $('algoIncludeCorr') ? !!$('algoIncludeCorr').checked : true,
      includeImportance: $('algoIncludeImp') ? !!$('algoIncludeImp').checked : true,
      control: getControlConfig(),
      faults: getFaultsPayload()
    };
    const status = await api('/algorithms/loop/start', req);
    syncLoopUI(status);
    toast(`▶ 全量 1128 持续推流已启动 (jx 1s + gy 50ms${includeControl ? ' + control 1s' : ''})`);
    await refreshStatus();
  }, $('startAlgoLoopBtn'));

  $('stopAlgoLoopBtn').onclick = () => action(async () => {
    const status = await api('/algorithms/loop/stop', {});
    syncLoopUI(status);
    toast('⏹ 全量算法持续推流已停止');
    await refreshStatus();
  }, $('stopAlgoLoopBtn'));

  function syncLoopUI(loopStatus) {
    const running = !!(loopStatus && loopStatus.running);
    if ($('startAlgoLoopBtn')) $('startAlgoLoopBtn').hidden = running;
    if ($('stopAlgoLoopBtn')) $('stopAlgoLoopBtn').hidden = !running;
    if ($('algoLoopBadge')) {
      $('algoLoopBadge').hidden = !running;
      if (running) {
        $('algoLoopBadge').textContent = `● 推流 (${loopStatus.jxIntervalMs || 1000}/${loopStatus.gyIntervalMs || 50}/${loopStatus.controlIntervalMs || 1000}ms)`;
      }
    }
    if ($('algoReceiptMeta')) {
      if (running) {
        $('algoReceiptMeta').textContent = `持续推流中 (jx ${loopStatus.jxIntervalMs || 1000}ms + gy ${loopStatus.gyIntervalMs || 50}ms + ctrl ${loopStatus.controlIntervalMs || 1000}ms · 已发 ${loopStatus.packetsSent} 报文)`;
      } else if (lastReceipt) {
        $('algoReceiptMeta').textContent = `已确认推送 ${lastReceipt.totalGroups} 组对象 · ${new Date(lastReceipt.ts / 1000).toLocaleTimeString()}`;
      } else {
        $('algoReceiptMeta').textContent = '等待推送';
      }
    }
    if (typeof renderLiveBus === 'function') renderLiveBus();
  }

  // 供外部 runtime 轮询调用
  function syncRuntimeLoop() {
    if (runtime && runtime.algoLoop) {
      syncLoopUI(runtime.algoLoop);
    } else if (typeof renderLiveBus === 'function') {
      renderLiveBus();
    }
    const brokerPill = $('algoBrokerBadge');
    const brokerText = $('algoBrokerText');
    if (brokerPill && brokerText) {
      const isConn = !!runtime?.connected;
      const connectedLabel = window.fieldlabFormatBroker ? window.fieldlabFormatBroker(runtime?.broker) : `${project.broker.host}:${project.broker.port}`;
      brokerPill.className = 'badge-tag ' + (isConn ? 'success' : 'danger');
      brokerText.textContent = isConn ? `MQTT 已连接 (${connectedLabel})` : 'MQTT 未连接 (点击连接)';
    }
  }

  const algoBrokerBtn = $('algoBrokerBadge');
  if (algoBrokerBtn) {
    algoBrokerBtn.onclick = () => action(async () => {
      const brokerLabel = `${project.broker.host}:${project.broker.port}`;
      if (runtime?.connected) {
        await api('/brokers/disconnect', {});
        toast('已断开 MQTT 连接');
      } else {
        window.fieldlabEnsureBrokerPassword?.();
        notice(`正在连接 MQTT Broker (${brokerLabel})...`);
        await api('/brokers/connect', { ...project.broker, password: secret().password ?? '' });
        notice('');
        toast(`⚡ MQTT Broker (${brokerLabel}) 连接成功`);
      }
      await refreshStatus();
    });
  }

  // ==========================================
  // Tab 2 双模式切换、顶部统一总线、冲突检测 & 多文件 JSON 回放任务池
  // ==========================================
  let activeAlgoView = 'synthetic'; // 'synthetic' | 'import'
  let importTasks = [];
  let selectedImportTaskId = null;
  let activeInspTab = 'baseline'; // 'baseline' | 'latest'
  let customPacketLoopsTimer = null;
  let lastKnownImportRunningCount = 0;

  const PACKET_KIND_LABELS = {
    jx: '板卡状态表征 (jx)',
    gy: 'PLC关键控制参数 (gy)',
    control: '智能调控 (control)',
    raw_daq: 'DAQ原始采集 (raw_daq)',
    raw_plc: 'PLC原始采集 (raw_plc)',
    custom: '自定义Topic (custom)',
    auto: '自动识别 (auto)'
  };

  const PACKET_KIND_SHORT = {
    jx: 'JX',
    gy: 'GY',
    control: 'CONTROL',
    raw_daq: 'DAQ',
    raw_plc: 'PLC',
    custom: 'CUSTOM',
    auto: 'AUTO'
  };

  function defaultIntervalForKind(kind) {
    if (kind === 'gy') return 500;
    return 1000;
  }

  function isRawKind(kind) {
    return kind === 'raw_daq' || kind === 'raw_plc';
  }

  function formatSizeBytes(n) {
    if (n == null || !Number.isFinite(Number(n))) return '—';
    const v = Number(n);
    if (v < 1024) return `${v} B`;
    if (v < 1048576) return `${(v / 1024).toFixed(1)} KB`;
    return `${(v / 1048576).toFixed(2)} MB`;
  }

  function switchAlgoView(mode, shouldSave = true) {
    activeAlgoView = mode === 'import' ? 'import' : 'synthetic';
    if ($('algoSyntheticView')) $('algoSyntheticView').hidden = activeAlgoView !== 'synthetic';
    if ($('algoImportView')) $('algoImportView').hidden = activeAlgoView !== 'import';
    document.querySelectorAll('[data-algo-view]').forEach(btn => {
      const isAct = btn.dataset.algoView === activeAlgoView;
      btn.classList.toggle('active', isAct);
      btn.setAttribute('aria-selected', String(isAct));
    });
    if (shouldSave) window.fieldlabUiState?.save?.({ algoView: activeAlgoView });
    renderLiveBus();
  }

  document.querySelectorAll('[data-algo-view]').forEach(btn => {
    btn.onclick = () => switchAlgoView(btn.dataset.algoView);
  });

  function showImportGlobalError(msg) {
    const el = $('importGlobalError');
    if (!el) return;
    el.hidden = !msg;
    el.textContent = msg || '';
  }

  function extractProducerFromTopic(topic) {
    if (!topic) return null;
    const m = /^process\/v1\/algorithm\/([^/]+)\/(jx|gy|control)\/result\/up$/.exec(topic);
    return m ? m[1] : null;
  }

  function resolveTaskTopic(task) {
    if (!task) return '';
    if (task.topicOverride && task.topicOverride.trim()) return task.topicOverride.trim();
    if (task.topic && task.topic.trim()) return task.topic.trim();
    const effKind = (task.kind && task.kind !== 'auto') ? task.kind : task.detectedKind;
    if (effKind === 'jx' || effKind === 'gy' || effKind === 'control') {
      const prod = (task.producerCode || 'JSON_REPLAY').trim() || 'JSON_REPLAY';
      return `process/v1/algorithm/${prod}/${effKind}/result/up`;
    }
    if (effKind === 'raw_daq' || effKind === 'raw_plc') {
      const tpl = (typeof project !== 'undefined' && project?.topicTemplate)
        ? project.topicTemplate
        : 'process/v1/collector/{collectorCode}/telemetry/up';
      const col = (task.collectorCode || '').trim();
      return col ? tpl.replaceAll('{collectorCode}', col) : '';
    }
    return '';
  }

  function getSyntheticActiveTopics() {
    const map = new Map();
    if (!runtime?.algoLoop?.running) return map;
    const prod = (runtime.algoLoop.producerCode || $('algoProducer')?.value?.trim() || 'ALG_SIM_01').trim();
    const includeControl = runtime.algoLoop.includeControl !== false && ($('algoLoopControl') ? !!$('algoLoopControl').checked : true);
    map.set(`process/v1/algorithm/${prod}/jx/result/up`, `合成引擎 (jx · ${prod})`);
    map.set(`process/v1/algorithm/${prod}/gy/result/up`, `合成引擎 (gy · ${prod})`);
    if (includeControl) {
      map.set(`process/v1/algorithm/${prod}/control/result/up`, `合成引擎 (control · ${prod})`);
    }
    return map;
  }

  function computeTopicConflicts() {
    const synthTopics = getSyntheticActiveTopics();
    const topicBuckets = new Map(); // topic -> Array<{ type: 'synthetic'|'json', label, taskId?, running? }>

    for (const [topic, label] of synthTopics.entries()) {
      topicBuckets.set(topic, [{ type: 'synthetic', label, running: true }]);
    }

    for (const task of importTasks) {
      if (!task.running && !task.selected) continue;
      const topic = resolveTaskTopic(task);
      if (!topic) continue;
      if (!topicBuckets.has(topic)) topicBuckets.set(topic, []);
      topicBuckets.get(topic).push({
        type: 'json',
        label: task.fileName || task.taskId,
        taskId: task.taskId,
        running: !!task.running
      });
    }

    const conflictTaskIds = new Set();
    let overlapsWithSynthetic = false;
    const details = [];

    for (const [topic, entries] of topicBuckets.entries()) {
      if (entries.length > 1) {
        const hasSynth = entries.some(e => e.type === 'synthetic');
        const hasJson = entries.some(e => e.type === 'json');
        if (!hasJson) continue;
        if (hasSynth) overlapsWithSynthetic = true;
        entries.forEach(e => {
          if (e.taskId) conflictTaskIds.add(e.taskId);
        });
        details.push({
          topic,
          withSynthetic: hasSynth,
          sources: entries.map(e => e.label + (e.type === 'json' && e.running ? ' [运行中]' : ''))
        });
      }
    }

    return { conflictTaskIds, overlapsWithSynthetic, details };
  }

  function renderConflictBanner(conflicts) {
    const banner = $('algoConflictBanner');
    const textEl = $('algoConflictText');
    const stopSynthBtn = $('conflictStopSyntheticBtn');
    const fixProdBtn = $('conflictFixProducerBtn');
    if (!banner || !textEl) return;

    if (!conflicts || !conflicts.details.length) {
      banner.hidden = true;
      return;
    }

    banner.hidden = false;
    const lines = conflicts.details.map(d =>
      `<div><strong>Topic 冲突:</strong> <code>${escapeHtml(d.topic)}</code> ← ${d.sources.map(s => escapeHtml(s)).join(' 与 ')}</div>`
    ).join('');
    const advice = conflicts.overlapsWithSynthetic
      ? '<div style="margin-top:2px; color:var(--text-muted);">建议：点击右侧 <strong>“停止合成引擎”</strong>，或将 JSON 任务的 <code>producerCode</code> 改为 <code>JSON_REPLAY</code> 以独立并行发送。</div>'
      : '<div style="margin-top:2px; color:var(--text-muted);">建议：修改冲突任务的 <code>producerCode</code> 或 <code>Topic 覆盖</code> 以避免同一主题交错写入。</div>';
    textEl.innerHTML = lines + advice;

    if (stopSynthBtn) {
      stopSynthBtn.hidden = !conflicts.overlapsWithSynthetic;
    }
    if (fixProdBtn) {
      const canAutoFix = importTasks.some(t =>
        conflicts.conflictTaskIds.has(t.taskId)
        && !t.running
        && !isRawKind(t.detectedKind)
        && (t.producerCode || '').trim() !== 'JSON_REPLAY'
      );
      fixProdBtn.hidden = !canAutoFix;
    }
  }

  function renderLiveBus() {
    const synthRunning = !!(runtime?.algoLoop?.running);
    const runningTasks = importTasks.filter(t => t.running);
    const totalTasks = importTasks.length;
    const anyActive = synthRunning || runningTasks.length > 0;

    const busEl = $('algoLiveBus');
    if (busEl) busEl.classList.toggle('has-active', anyActive);

    // 1. 合成三轨引擎状态槽
    const synthPill = $('busSyntheticPill');
    const stopSynthBtn = $('busStopSyntheticBtn');
    const synthDot = $('algoSyntheticLiveDot');
    if (synthPill) {
      if (synthRunning) {
        const tracks = runtime.algoLoop.includeControl === false ? 'jx/gy' : 'jx/gy/control';
        synthPill.className = 'bus-status-pill running';
        synthPill.textContent = `● 运行中 · ${tracks} (${runtime.algoLoop.packetsSent || 0}包)`;
      } else {
        synthPill.className = 'bus-status-pill idle';
        synthPill.textContent = '○ 空闲';
      }
    }
    if (stopSynthBtn) stopSynthBtn.hidden = !(synthRunning && activeAlgoView !== 'synthetic');
    if (synthDot) synthDot.hidden = !synthRunning;

    // 2. JSON 基准回放池状态槽
    const poolPill = $('busImportPoolPill');
    const chipsWrap = $('busImportChips');
    const stopAllImportBtn = $('busStopAllImportBtn');
    const poolBadge = $('algoImportPoolBadge');

    if (poolPill) {
      poolPill.className = 'bus-status-pill ' + (runningTasks.length > 0 ? 'running' : 'idle');
      poolPill.textContent = runningTasks.length > 0
        ? `● ${runningTasks.length}/${totalTasks} 运行中`
        : `${runningTasks.length}/${totalTasks} 运行中`;
    }
    if (poolBadge) {
      poolBadge.textContent = `${runningTasks.length}/${totalTasks}`;
      poolBadge.classList.toggle('has-running', runningTasks.length > 0);
    }
    if (stopAllImportBtn) stopAllImportBtn.hidden = !(runningTasks.length > 0 && activeAlgoView !== 'import');

    if (chipsWrap) {
      chipsWrap.innerHTML = runningTasks.map(t => {
        const k = PACKET_KIND_SHORT[t.detectedKind] || 'JSON';
        const name = (t.fileName || t.taskId).replace(/\.json$/i, '');
        const shortName = name.length > 18 ? name.slice(0, 16) + '…' : name;
        return `<button type="button" class="bus-task-chip" data-bus-jump="${escapeHtml(t.taskId)}" title="点击跳转查看任务: ${escapeHtml(t.fileName || t.taskId)} (${escapeHtml(t.topic || '')})">
          <span class="chip-dot"></span>
          <span>${escapeHtml(k)} · ${escapeHtml(shortName)} · ${t.sentCount || 0}包</span>
        </button>`;
      }).join('');
      chipsWrap.querySelectorAll('[data-bus-jump]').forEach(btn => {
        btn.onclick = () => {
          switchAlgoView('import');
          selectImportTask(btn.dataset.busJump);
        };
      });
    }

    // 3. 全局 Tab-2 停止按钮（仅当两套引擎同时运行时显示，避免与单模式停止按钮重复）
    const globalStopBtn = $('algoStopAllEnginesBtn');
    if (globalStopBtn) {
      const bothRunning = synthRunning && runningTasks.length > 0;
      globalStopBtn.hidden = !bothRunning;
      globalStopBtn.disabled = !bothRunning;
    }

    // 4. 冲突检测横幅
    const conflicts = computeTopicConflicts();
    renderConflictBanner(conflicts);

    // 5. 若运行任务数变化，立即同步全局 topbar 警示横幅
    if (runningTasks.length !== lastKnownImportRunningCount) {
      lastKnownImportRunningCount = runningTasks.length;
      if (typeof updateRuntime === 'function') updateRuntime();
    }

    return conflicts;
  }

  function createImportTask(overrides = {}) {
    const id = overrides.taskId || ('json-' + crypto.randomUUID().slice(0, 8));
    return {
      taskId: id,
      fileName: overrides.fileName || `custom-${importTasks.length + 1}.json`,
      selected: overrides.selected !== undefined ? !!overrides.selected : true,
      kind: overrides.kind || 'auto',
      detectedKind: overrides.detectedKind || 'auto',
      producerCode: overrides.producerCode || 'JSON_REPLAY',
      collectorCode: overrides.collectorCode || '',
      topicOverride: overrides.topicOverride || '',
      topic: overrides.topic || '',
      rewriteTimestamp: overrides.rewriteTimestamp !== undefined ? !!overrides.rewriteTimestamp : true,
      intervalMs: overrides.intervalMs ?? 1000,
      jitterPct: overrides.jitterPct ?? 2,
      maxCount: overrides.maxCount != null && overrides.maxCount > 0 ? String(overrides.maxCount) : '',
      baselineText: overrides.baselineText || '',
      baselinePayload: overrides.baselinePayload || null,
      bytes: overrides.bytes || 0,
      maxBytes: overrides.maxBytes || 0,
      subsystems: overrides.subsystems || [],
      componentCount: overrides.componentCount || 0,
      featureGroupCount: overrides.featureGroupCount || 0,
      warnings: overrides.warnings || [],
      running: !!overrides.running,
      sentCount: overrides.sentCount || 0,
      failedCount: overrides.failedCount || 0,
      lastSentAt: overrides.lastSentAt || null,
      lastTimestampUs: overrides.lastTimestampUs || null,
      lastBytes: overrides.lastBytes || 0,
      lastError: overrides.lastError || null,
      lastPayload: overrides.lastPayload || null,
      parseError: overrides.parseError || null,
      intervalAutoSet: !!overrides.intervalAutoSet,
      dirty: false
    };
  }

  function getImportTask(taskId) {
    return importTasks.find(t => t.taskId === taskId) || null;
  }

  function parseTaskBaseline(task) {
    if (task.baselinePayload && typeof task.baselinePayload === 'object' && !Array.isArray(task.baselinePayload)) {
      return task.baselinePayload;
    }
    const raw = (task.baselineText || '').trim();
    if (!raw) {
      throw new Error(`任务 [${task.fileName}] 尚未填入 JSON 报文内容`);
    }
    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch (e) {
      throw new Error(`任务 [${task.fileName}] JSON 语法错误: ${e.message}`);
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error(`任务 [${task.fileName}] 根节点必须为 JSON 对象 ({ ... })`);
    }
    task.baselinePayload = parsed;
    return parsed;
  }

  function buildTaskPacketReq(task, parsedPayload) {
    const kind = task.kind || 'auto';
    const prod = (task.producerCode || 'JSON_REPLAY').trim() || 'JSON_REPLAY';
    if (!isRawKind(kind) && !isRawKind(task.detectedKind) && prod.toUpperCase() === 'PLATFORM') {
      throw new Error(`任务 [${task.fileName}] producerCode 禁止使用 PLATFORM`);
    }
    return {
      kind,
      topic: (task.topicOverride || '').trim() || null,
      producerCode: prod,
      collectorCode: (task.collectorCode || '').trim() || null,
      topicTemplate: (typeof project !== 'undefined' && project?.topicTemplate)
        ? project.topicTemplate
        : 'process/v1/collector/{collectorCode}/telemetry/up',
      rewriteTimestamp: !!task.rewriteTimestamp,
      fileName: task.fileName || null,
      catalogId: catalog?.id || null,
      payload: parsedPayload
    };
  }

  function applyInspectResultToTask(task, res) {
    const prevKind = task.detectedKind;
    task.detectedKind = res.detectedKind || task.kind || 'custom';
    task.topic = res.topic || '';
    task.bytes = res.bytes ?? 0;
    task.maxBytes = res.maxBytes ?? 0;
    task.subsystems = Array.isArray(res.subsystems) ? res.subsystems : [];
    task.componentCount = res.componentCount ?? 0;
    task.featureGroupCount = res.featureGroupCount ?? 0;
    task.warnings = Array.isArray(res.warnings) ? res.warnings.filter(Boolean) : [];
    task.parseError = null;
    if (res.timestampUs != null && !task.running) {
      task.lastTimestampUs = res.timestampUs;
    }
    if (!task.intervalAutoSet && task.detectedKind && task.detectedKind !== 'auto' && prevKind === 'auto') {
      task.intervalMs = defaultIntervalForKind(task.detectedKind);
      task.intervalAutoSet = true;
    }
  }

  async function inspectImportTask(task, silent = true) {
    if (!task) return;
    try {
      const parsed = parseTaskBaseline(task);
      const res = await api('/packets/inspect', buildTaskPacketReq(task, parsed));
      applyInspectResultToTask(task, res);
      if (!silent) {
        toast(`🔍 [${task.fileName}] 校验成功: ${PACKET_KIND_LABELS[task.detectedKind] || task.detectedKind} (${formatSizeBytes(task.bytes)})`);
      }
    } catch (e) {
      task.parseError = e.message;
      if (!silent) toast(e.message, true);
    }
    renderImportDeck();
  }

  async function importFilesBatch(fileList) {
    const files = Array.from(fileList || []).filter(f => f && (f.name.toLowerCase().endsWith('.json') || f.type === 'application/json' || !f.type));
    if (!files.length) {
      toast('请选择有效的 .json 文件', true);
      return;
    }
    showImportGlobalError('');
    switchAlgoView('import');

    let firstAddedId = null;
    let addedCount = 0;

    for (const file of files) {
      const text = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(typeof reader.result === 'string' ? reader.result : '');
        reader.onerror = () => reject(new Error(`读取文件 ${file.name} 失败`));
        reader.readAsText(file, 'utf-8');
      }).catch(err => {
        showImportGlobalError(err.message);
        return null;
      });
      if (text === null) continue;

      const task = createImportTask({
        fileName: file.name,
        baselineText: text,
        producerCode: 'JSON_REPLAY',
        jitterPct: 2
      });
      importTasks.push(task);
      if (!firstAddedId) firstAddedId = task.taskId;
      addedCount++;

      // 自动调用后端 inspect 检测 kind / topic / warnings
      await inspectImportTask(task, true);
    }

    if (firstAddedId && !selectedImportTaskId) {
      selectedImportTaskId = firstAddedId;
    } else if (firstAddedId) {
      selectedImportTaskId = firstAddedId;
    }
    renderImportDeck();
    if (addedCount > 0) {
      toast(`✅ 已导入 ${addedCount} 个 JSON 基准文件至任务池`);
    }
  }

  function taskStateMeta(task) {
    if (task.running) return { cls: 'running', text: '● 运行中' };
    if (task.parseError || task.lastError) return { cls: 'error', text: '异常' };
    const maxN = Number(task.maxCount);
    if (maxN > 0 && task.sentCount >= maxN) return { cls: 'done', text: '已完成' };
    if (task.sentCount > 0) return { cls: 'stopped', text: '已停止' };
    return { cls: 'idle', text: '待命' };
  }

  function hasTaskBaselineContent(task) {
    if (!task) return false;
    if (task.taskId === selectedImportTaskId && task.dirty) {
      return Boolean(($('inspBaselineTextarea')?.value || '').trim());
    }
    return Boolean((task.baselineText || '').trim());
  }

  function updateImportBatchToolbar() {
    const total = importTasks.length;
    const selectedCount = importTasks.filter(t => t.selected).length;
    const runningCount = importTasks.filter(t => t.running).length;
    const idleCount = total - runningCount;

    if ($('importDeckCount')) $('importDeckCount').textContent = String(total);
    const selAll = $('importSelectAll');
    if (selAll) {
      selAll.disabled = total === 0;
      selAll.checked = total > 0 && selectedCount === total;
      selAll.indeterminate = selectedCount > 0 && selectedCount < total;
    }

    const startBtn = $('importBatchStartBtn');
    const startLabel = $('importBatchStartLabel');
    if (startBtn && startLabel) {
      const targetTasks = selectedCount > 0 ? importTasks.filter(t => t.selected) : importTasks;
      const canStartCount = targetTasks.filter(t => !t.running && hasTaskBaselineContent(t)).length;
      startLabel.textContent = selectedCount > 0 ? `启动已选 (${selectedCount})` : '启动全部';
      startBtn.disabled = canStartCount === 0;
    }

    const stopBtn = $('importBatchStopBtn');
    if (stopBtn) {
      const selectedRunning = importTasks.filter(t => t.selected && t.running).length;
      stopBtn.disabled = runningCount === 0;
      const stopSpan = stopBtn.querySelector('span');
      if (stopSpan) {
        stopSpan.textContent = selectedRunning > 0 ? `停止已选 (${selectedRunning})` : '停止全部';
      }
    }
    if ($('importBatchPublishBtn')) {
      const targetTasks = selectedCount > 0 ? importTasks.filter(t => t.selected) : importTasks;
      $('importBatchPublishBtn').disabled = targetTasks.filter(t => hasTaskBaselineContent(t)).length === 0;
    }
    if ($('importClearIdleBtn')) $('importClearIdleBtn').disabled = idleCount === 0;
  }

  function renderImportTaskList(conflicts) {
    const listEl = $('importTaskList');
    if (!listEl) return;

    if (!importTasks.length) {
      listEl.innerHTML = `<div class="import-empty-deck">
        <div class="import-empty-icon"><svg class="icon lg"><use href="#icon-layers"></use></svg></div>
        <div class="import-empty-title">多文件 JSON 回放任务池为空</div>
        <div class="import-empty-desc">
          点击上方 <strong>“选择多个 JSON 文件”</strong> 或直接拖入 <code>.json</code> 文件，每个文件将作为独立可启停的基准回放任务加入队列；也可点击 <strong>“新建空白/粘贴任务”</strong> 手动粘贴 JSON。
        </div>
      </div>`;
      updateImportBatchToolbar();
      return;
    }

    const conflictIds = conflicts?.conflictTaskIds || new Set();

    listEl.innerHTML = importTasks.map(task => {
      const effKind = (task.detectedKind && task.detectedKind !== 'auto') ? task.detectedKind : (task.kind || 'auto');
      const kindShort = PACKET_KIND_SHORT[effKind] || 'CUSTOM';
      const state = taskStateMeta(task);
      const isSelected = task.taskId === selectedImportTaskId;
      const hasConflict = conflictIds.has(task.taskId);
      const hasError = !!(task.parseError || task.lastError);
      const isRaw = isRawKind(effKind);
      const topic = resolveTaskTopic(task);
      const disabledAttr = task.running ? 'disabled' : '';
      const sizeBytes = task.lastBytes || task.bytes || 0;

      return `<div class="import-task-card ${isSelected ? 'is-selected' : ''} ${task.running ? 'is-running' : ''} ${hasConflict ? 'has-conflict' : ''} ${hasError ? 'has-error' : ''}" data-task-id="${escapeHtml(task.taskId)}">
        <div class="task-card-top">
          <div class="task-card-identity">
            <input type="checkbox" class="task-select-cb" data-task-check="${escapeHtml(task.taskId)}" ${task.selected ? 'checked' : ''}>
            <span class="kind-pill kind-${escapeHtml(effKind)}">${escapeHtml(kindShort)}</span>
            <span class="task-filename" data-task-inspect="${escapeHtml(task.taskId)}" title="${escapeHtml(task.fileName)}">${escapeHtml(task.fileName)}</span>
            ${task.warnings?.length ? `<span class="task-warn-pill" title="${escapeHtml(task.warnings.join('；'))}">⚠ 局部提示(${task.warnings.length})</span>` : ''}
            ${hasConflict ? `<span class="task-conflict-pill" title="Topic 与其他运行中/已选流重叠">⚡ Topic冲突</span>` : ''}
          </div>
          <div class="task-card-actions">
            <button type="button" class="ghost-btn sm" data-task-publish="${escapeHtml(task.taskId)}" ${task.running ? 'disabled' : ''} title="单次点发此任务基准报文">单次发送</button>
            ${task.running
              ? `<button type="button" class="ghost-btn sm danger" data-task-stop="${escapeHtml(task.taskId)}"><svg class="icon sm"><use href="#icon-square"></use></svg><span>停止</span></button>`
              : `<button type="button" class="ghost-btn sm" style="color:var(--success); border-color:var(--success);" data-task-start="${escapeHtml(task.taskId)}"><svg class="icon sm"><use href="#icon-play"></use></svg><span>启动</span></button>`
            }
            <button type="button" class="ghost-btn sm ${isSelected ? 'active' : ''}" data-task-inspect="${escapeHtml(task.taskId)}" style="${isSelected ? 'border-color:var(--accent); color:var(--accent);' : ''}">详情/编辑</button>
            <button type="button" class="ghost-btn sm" data-task-clone="${escapeHtml(task.taskId)}" title="复制一份独立回放任务">复制任务</button>
            <button type="button" class="ghost-btn sm danger" data-task-delete="${escapeHtml(task.taskId)}" ${task.running ? 'disabled title="请先停止任务再删除"' : 'title="从任务池移除"'}>删除</button>
          </div>
        </div>

        <div class="task-card-controls">
          ${isRaw
            ? `<label class="task-inline-field"><span>采集器</span><input type="text" class="inp-code" data-task-field="collectorCode" data-id="${escapeHtml(task.taskId)}" value="${escapeHtml(task.collectorCode || '')}" placeholder="PLC_CNFS" maxlength="64" ${disabledAttr}></label>`
            : `<label class="task-inline-field"><span>生产者</span><input type="text" class="inp-code" data-task-field="producerCode" data-id="${escapeHtml(task.taskId)}" value="${escapeHtml(task.producerCode || 'JSON_REPLAY')}" placeholder="JSON_REPLAY" maxlength="64" ${disabledAttr}></label>`
          }
          <label class="task-inline-field"><span>间隔(ms)</span><input type="number" class="inp-ms" data-task-field="intervalMs" data-id="${escapeHtml(task.taskId)}" value="${escapeHtml(task.intervalMs)}" min="50" max="60000" step="50" ${disabledAttr}></label>
          <label class="task-inline-field"><span>微调(%)</span><input type="number" class="inp-pct" data-task-field="jitterPct" data-id="${escapeHtml(task.taskId)}" value="${escapeHtml(task.jitterPct)}" min="0" max="50" step="0.5" ${disabledAttr}></label>
          <label class="task-inline-field"><span>次数</span><input type="number" class="inp-max" data-task-field="maxCount" data-id="${escapeHtml(task.taskId)}" value="${escapeHtml(task.maxCount)}" placeholder="持续" min="1" ${disabledAttr}></label>
          <label class="import-checkbox-label" title="勾选后保留原包结构与字段，仅刷新微秒时间戳">
            <input type="checkbox" data-task-field="rewriteTimestamp" data-id="${escapeHtml(task.taskId)}" ${task.rewriteTimestamp ? 'checked' : ''} ${disabledAttr}>
            <span>刷新时间</span>
          </label>
        </div>

        <div class="task-card-telemetry mono">
          <div class="task-telemetry-left">
            <span class="task-state-pill ${state.cls}" data-tel-state="${escapeHtml(task.taskId)}">${state.text}</span>
            <span data-tel-counts="${escapeHtml(task.taskId)}">已发 <strong>${task.sentCount || 0}</strong> / 失败 <strong style="color:${(task.failedCount || 0) > 0 ? 'var(--danger)' : 'inherit'};">${task.failedCount || 0}</strong></span>
            <span data-tel-size="${escapeHtml(task.taskId)}">载荷 ${formatSizeBytes(sizeBytes)}</span>
            <span data-tel-ts="${escapeHtml(task.taskId)}">TS ${task.lastTimestampUs != null ? escapeHtml(String(task.lastTimestampUs)) : '—'}</span>
          </div>
          <span class="task-topic-line" data-tel-topic="${escapeHtml(task.taskId)}" title="目标 MQTT Topic">${escapeHtml(topic || 'Topic 待解析')}</span>
        </div>
        ${(task.parseError || task.lastError)
          ? `<div class="task-error-line mono" data-tel-err="${escapeHtml(task.taskId)}">⚠ ${escapeHtml(task.parseError || task.lastError)}</div>`
          : `<div class="task-error-line mono" data-tel-err="${escapeHtml(task.taskId)}" hidden></div>`
        }
      </div>`;
    }).join('');

    bindImportTaskListEvents();
    updateImportBatchToolbar();
  }

  function bindImportTaskListEvents() {
    const listEl = $('importTaskList');
    if (!listEl) return;

    listEl.querySelectorAll('[data-task-check]').forEach(cb => {
      cb.onchange = () => {
        const t = getImportTask(cb.dataset.taskCheck);
        if (t) t.selected = cb.checked;
        updateImportBatchToolbar();
        const conflicts = renderLiveBus();
        syncTaskConflictClasses(conflicts);
      };
    });

    listEl.querySelectorAll('[data-task-inspect]').forEach(el => {
      el.onclick = () => selectImportTask(el.dataset.taskInspect);
    });

    listEl.querySelectorAll('[data-task-publish]').forEach(btn => {
      btn.onclick = () => action(async () => {
        const t = getImportTask(btn.dataset.taskPublish);
        if (t) await publishSingleImportTask(t);
      }, btn);
    });

    listEl.querySelectorAll('[data-task-start]').forEach(btn => {
      btn.onclick = () => action(async () => {
        const t = getImportTask(btn.dataset.taskStart);
        if (t) await startSingleImportTask(t);
      }, btn);
    });

    listEl.querySelectorAll('[data-task-stop]').forEach(btn => {
      btn.onclick = () => action(async () => {
        const t = getImportTask(btn.dataset.taskStop);
        if (t) await stopSingleImportTask(t);
      }, btn);
    });

    listEl.querySelectorAll('[data-task-clone]').forEach(btn => {
      btn.onclick = async () => {
        const orig = getImportTask(btn.dataset.taskClone);
        if (!orig) return;
        const baseName = (orig.fileName || 'task.json').replace(/\.json$/i, '');
        const clone = createImportTask({
          fileName: `${baseName}-copy.json`,
          selected: true,
          kind: orig.kind,
          detectedKind: orig.detectedKind,
          producerCode: orig.producerCode,
          collectorCode: orig.collectorCode,
          topicOverride: orig.topicOverride,
          topic: orig.topic,
          rewriteTimestamp: orig.rewriteTimestamp,
          intervalMs: orig.intervalMs,
          jitterPct: orig.jitterPct,
          maxCount: orig.maxCount,
          baselineText: orig.baselineText,
          baselinePayload: orig.baselinePayload ? JSON.parse(JSON.stringify(orig.baselinePayload)) : null,
          bytes: orig.bytes,
          maxBytes: orig.maxBytes,
          subsystems: [...(orig.subsystems || [])],
          componentCount: orig.componentCount,
          featureGroupCount: orig.featureGroupCount,
          warnings: [...(orig.warnings || [])],
          intervalAutoSet: orig.intervalAutoSet
        });
        importTasks.push(clone);
        selectedImportTaskId = clone.taskId;
        renderImportDeck();
        toast(`已复制任务: ${clone.fileName}`);
      };
    });

    listEl.querySelectorAll('[data-task-delete]').forEach(btn => {
      btn.onclick = () => action(async () => {
        const id = btn.dataset.taskDelete;
        const t = getImportTask(id);
        if (!t || t.running) return;
        if (t.baselineText && t.baselineText.trim() && !confirm(`确认移除任务 [${t.fileName}]？`)) return;
        await api('/packets/loop/remove', { taskId: id });
        importTasks = importTasks.filter(x => x.taskId !== id);
        if (selectedImportTaskId === id) {
          selectedImportTaskId = importTasks[0]?.taskId || null;
        }
        renderImportDeck();
      }, btn);
    });

    listEl.querySelectorAll('[data-task-field]').forEach(inp => {
      const eventName = inp.type === 'checkbox' ? 'change' : 'change';
      inp.addEventListener(eventName, async () => {
        const t = getImportTask(inp.dataset.id);
        if (!t || t.running) return;
        const field = inp.dataset.taskField;
        if (field === 'rewriteTimestamp') {
          t.rewriteTimestamp = inp.checked;
        } else if (field === 'intervalMs') {
          const v = Math.round(Number(inp.value));
          t.intervalMs = Number.isFinite(v) && v >= 50 && v <= 60000 ? v : 1000;
          t.intervalAutoSet = true;
          inp.value = t.intervalMs;
        } else if (field === 'jitterPct') {
          const v = Number(inp.value);
          t.jitterPct = Number.isFinite(v) && v >= 0 && v <= 50 ? v : 2;
          inp.value = t.jitterPct;
        } else if (field === 'maxCount') {
          const raw = inp.value.trim();
          const n = Math.round(Number(raw));
          t.maxCount = (raw === '' || !Number.isFinite(n) || n <= 0) ? '' : String(n);
          inp.value = t.maxCount;
        } else if (field === 'producerCode') {
          t.producerCode = inp.value.trim() || 'JSON_REPLAY';
          t.topic = '';
          if (t.baselineText.trim()) await inspectImportTask(t, true);
          else renderImportDeck();
          return;
        } else if (field === 'collectorCode') {
          t.collectorCode = inp.value.trim();
          t.topic = '';
          if (t.baselineText.trim()) await inspectImportTask(t, true);
          else renderImportDeck();
          return;
        }
        if (t.taskId === selectedImportTaskId) renderImportInspector();
        renderLiveBus();
      });
    });
  }

  function syncTaskConflictClasses(conflicts) {
    const conflictIds = conflicts?.conflictTaskIds || new Set();
    document.querySelectorAll('#importTaskList .import-task-card[data-task-id]').forEach(card => {
      card.classList.toggle('has-conflict', conflictIds.has(card.dataset.taskId));
    });
  }

  function patchImportTaskTelemetry() {
    for (const task of importTasks) {
      const id = CSS.escape(task.taskId);
      const state = taskStateMeta(task);
      const stateEl = document.querySelector(`[data-tel-state="${id}"]`);
      if (stateEl) {
        stateEl.className = `task-state-pill ${state.cls}`;
        stateEl.textContent = state.text;
      }
      const countsEl = document.querySelector(`[data-tel-counts="${id}"]`);
      if (countsEl) {
        countsEl.innerHTML = `已发 <strong>${task.sentCount || 0}</strong> / 失败 <strong style="color:${(task.failedCount || 0) > 0 ? 'var(--danger)' : 'inherit'};">${task.failedCount || 0}</strong>`;
      }
      const sizeEl = document.querySelector(`[data-tel-size="${id}"]`);
      if (sizeEl) {
        sizeEl.textContent = `载荷 ${formatSizeBytes(task.lastBytes || task.bytes || 0)}`;
      }
      const tsEl = document.querySelector(`[data-tel-ts="${id}"]`);
      if (tsEl) {
        tsEl.textContent = `TS ${task.lastTimestampUs != null ? task.lastTimestampUs : '—'}`;
      }
      const errEl = document.querySelector(`[data-tel-err="${id}"]`);
      if (errEl) {
        const msg = task.parseError || task.lastError;
        errEl.hidden = !msg;
        errEl.textContent = msg ? `⚠ ${msg}` : '';
      }
    }

    // 同步选中任务检视器的最新发送报文与状态，不干扰正在编辑的 baseline textarea
    const sel = getImportTask(selectedImportTaskId);
    if (sel) {
      const st = taskStateMeta(sel);
      if ($('inspStateBadge')) {
        $('inspStateBadge').className = `task-state-pill ${st.cls}`;
        $('inspStateBadge').textContent = st.text;
      }
      if ($('inspTsVal')) {
        $('inspTsVal').textContent = sel.lastTimestampUs != null ? String(sel.lastTimestampUs) : '—';
      }
      if ($('inspSizeVal') && (sel.lastBytes || sel.bytes)) {
        const b = sel.lastBytes || sel.bytes;
        $('inspSizeVal').textContent = sel.maxBytes > 0
          ? `${formatSizeBytes(b)} / ${formatSizeBytes(sel.maxBytes)}`
          : formatSizeBytes(b);
      }
      renderInspectorLatestPre(sel);
    }
  }

  function syncInspectorDirtyUI(task) {
    const badge = $('inspDirtyBadge');
    const ta = $('inspBaselineTextarea');
    const dirty = !!(task && task.dirty && !task.running);
    if (badge) badge.hidden = !dirty;
    if (ta) ta.classList.toggle('is-dirty', dirty);
  }

  function autoApplyDirtyBaselineIfNeeded(task, warnOnly = false) {
    if (!task || task.running || task.taskId !== selectedImportTaskId) return true;
    const ta = $('inspBaselineTextarea');
    if (!ta || !task.dirty) return true;
    const nextText = ta.value;
    if (warnOnly) {
      task.baselineText = nextText;
      task.baselinePayload = null;
      task.dirty = false;
      syncInspectorDirtyUI(task);
      return true;
    }
    const trimmed = nextText.trim();
    if (trimmed) {
      try {
        const parsed = JSON.parse(trimmed);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
          throw new Error('根节点必须为 JSON 对象 ({ ... })');
        }
        task.baselineText = nextText;
        task.baselinePayload = parsed;
        task.dirty = false;
        syncInspectorDirtyUI(task);
        return true;
      } catch (e) {
        throw new Error(`任务 [${task.fileName}] 编辑器中存在未应用的无效 JSON: ${e.message}`);
      }
    }
    task.baselineText = nextText;
    task.baselinePayload = null;
    task.dirty = false;
    syncInspectorDirtyUI(task);
    return true;
  }

  function renderInspectorLatestPre(task, force = false) {
    const pre = $('inspLatestPre');
    if (!pre) return;
    if (!task || task.lastPayload == null) {
      if (pre.dataset.renderedTaskId !== 'empty' || force) {
        pre.textContent = '尚未发送。点击任务卡片上的“单次发送”或“启动”后，此处将实时展示最近一次发出的微调报文。';
        pre.dataset.renderedTaskId = 'empty';
        pre.dataset.renderedTs = '';
      }
      return;
    }
    const tsKey = String(task.lastTimestampUs ?? task.sentCount ?? '');
    if (!force && pre.dataset.renderedTaskId === task.taskId && pre.dataset.renderedTs === tsKey) {
      return;
    }
    const prevTop = pre.scrollTop;
    const prevLeft = pre.scrollLeft;
    const jsonText = JSON.stringify(task.lastPayload, null, 2);
    const maxChars = 160000;
    pre.textContent = jsonText.length > maxChars
      ? jsonText.slice(0, maxChars) + `\n\n… (共 ${jsonText.length.toLocaleString()} 字符，界面仅展示前 ${maxChars.toLocaleString()} 字符，点击“复制”或“下载 JSON”获取完整内容)`
      : jsonText;
    pre.dataset.renderedTaskId = task.taskId;
    pre.dataset.renderedTs = tsKey;
    pre.scrollTop = prevTop;
    pre.scrollLeft = prevLeft;
  }

  async function fetchSelectedTaskLatestPayloadIfVisible() {
    if (currentView !== 'algorithmPage' || activeAlgoView !== 'import' || activeInspTab !== 'latest') return;
    const task = getImportTask(selectedImportTaskId);
    if (!task) return;
    const pre = $('inspLatestPre');
    const tsKey = String(task.lastTimestampUs ?? task.sentCount ?? '');
    const needsFetch = task.running
      ? (task.lastPayload == null || !pre || pre.dataset.renderedTaskId !== task.taskId || pre.dataset.renderedTs !== tsKey)
      : (task.sentCount > 0 && task.lastPayload == null);
    if (!needsFetch) return;
    try {
      const detail = await api('/packets/loop/status?taskId=' + encodeURIComponent(task.taskId));
      if (detail && detail.lastPayload != null) {
        mergeBackendTaskStatus(task, detail);
        renderInspectorLatestPre(task);
      }
    } catch (_) {
      // ignore transient errors or tasks only sent via one-shot publish
    }
  }

  function switchInspTab(tab) {
    activeInspTab = tab === 'latest' ? 'latest' : 'baseline';
    document.querySelectorAll('[data-insp-tab]').forEach(btn => {
      btn.classList.toggle('active', btn.dataset.inspTab === activeInspTab);
    });
    if ($('inspBaselineWrap')) $('inspBaselineWrap').hidden = activeInspTab !== 'baseline';
    if ($('inspLatestWrap')) $('inspLatestWrap').hidden = activeInspTab !== 'latest';
    const task = getImportTask(selectedImportTaskId);
    if ($('inspApplyJsonBtn')) {
      $('inspApplyJsonBtn').hidden = activeInspTab !== 'baseline';
      $('inspApplyJsonBtn').disabled = !task || task.running;
    }
    if ($('inspFormatJsonBtn')) {
      $('inspFormatJsonBtn').hidden = activeInspTab !== 'baseline';
      $('inspFormatJsonBtn').disabled = !task || task.running;
    }
    updateJsonSyntaxPill();
    if (activeInspTab === 'latest') {
      fetchSelectedTaskLatestPayloadIfVisible();
    }
  }

  document.querySelectorAll('[data-insp-tab]').forEach(btn => {
    btn.onclick = () => switchInspTab(btn.dataset.inspTab);
  });

  function renderImportInspector() {
    const emptyEl = $('importInspectorEmpty');
    const bodyEl = $('importInspectorBody');
    const task = getImportTask(selectedImportTaskId);
    if (!emptyEl || !bodyEl) return;

    if (!task) {
      emptyEl.hidden = false;
      bodyEl.hidden = true;
      return;
    }

    emptyEl.hidden = true;
    bodyEl.hidden = false;

    const effKind = (task.detectedKind && task.detectedKind !== 'auto') ? task.detectedKind : (task.kind || 'auto');
    if ($('inspKindBadge')) {
      $('inspKindBadge').className = `kind-pill kind-${effKind}`;
      $('inspKindBadge').textContent = PACKET_KIND_SHORT[effKind] || 'CUSTOM';
    }
    if ($('inspFileName')) {
      $('inspFileName').textContent = task.fileName || task.taskId;
      $('inspFileName').title = task.fileName || task.taskId;
    }
    const st = taskStateMeta(task);
    if ($('inspStateBadge')) {
      $('inspStateBadge').className = `task-state-pill ${st.cls}`;
      $('inspStateBadge').textContent = st.text;
    }
    if ($('inspLockNote')) $('inspLockNote').hidden = !task.running;

    const locked = !!task.running;
    if ($('inspKindSelect')) { $('inspKindSelect').value = task.kind || 'auto'; $('inspKindSelect').disabled = locked; }
    if ($('inspProducerInput')) { $('inspProducerInput').value = task.producerCode || 'JSON_REPLAY'; $('inspProducerInput').disabled = locked; }
    if ($('inspCollectorInput')) { $('inspCollectorInput').value = task.collectorCode || ''; $('inspCollectorInput').disabled = locked; }
    if ($('inspTopicOverride')) { $('inspTopicOverride').value = task.topicOverride || ''; $('inspTopicOverride').disabled = locked; }

    if ($('inspResolvedTopic')) $('inspResolvedTopic').textContent = resolveTaskTopic(task) || '—';
    if ($('inspSizeVal')) {
      const b = task.lastBytes || task.bytes || 0;
      $('inspSizeVal').textContent = task.maxBytes > 0
        ? `${formatSizeBytes(b)} / ${formatSizeBytes(task.maxBytes)}`
        : (b > 0 ? formatSizeBytes(b) : '—');
    }
    if ($('inspCountsVal')) {
      const subs = task.subsystems || [];
      const subText = subs.length ? `${subs.length}子系统(${subs.slice(0, 3).join(',')}${subs.length > 3 ? '…' : ''})` : '0子系统';
      $('inspCountsVal').textContent = `${subText} · ${task.componentCount || 0}部件 · ${task.featureGroupCount || 0}特征组`;
    }
    if ($('inspTsVal')) {
      $('inspTsVal').textContent = task.lastTimestampUs != null ? String(task.lastTimestampUs) : '—';
    }

    const warnBox = $('inspWarningsBox');
    if (warnBox) {
      if (task.warnings?.length) {
        warnBox.hidden = false;
        warnBox.innerHTML = `<strong>⚠ 局部报文非阻塞提示 (${task.warnings.length} 项，原包结构已保留):</strong><ul>${task.warnings.map(w => `<li>${escapeHtml(w)}</li>`).join('')}</ul>`;
      } else {
        warnBox.hidden = true;
        warnBox.innerHTML = '';
      }
    }

    const errBox = $('inspErrorBox');
    if (errBox) {
      const errMsg = task.parseError || task.lastError;
      errBox.hidden = !errMsg;
      errBox.textContent = errMsg || '';
    }

    const ta = $('inspBaselineTextarea');
    if (ta) {
      if (ta.dataset.boundTaskId !== task.taskId || (document.activeElement !== ta && !task.dirty)) {
        ta.value = task.baselineText || '';
        ta.dataset.boundTaskId = task.taskId;
      }
      ta.readOnly = locked;
    }
    syncInspectorDirtyUI(task);

    renderInspectorLatestPre(task);
    switchInspTab(activeInspTab);
  }

  function selectImportTask(taskId) {
    if (selectedImportTaskId && selectedImportTaskId !== taskId) {
      const prev = getImportTask(selectedImportTaskId);
      if (prev && prev.dirty && !prev.running) {
        autoApplyDirtyBaselineIfNeeded(prev, true);
        toast(`已暂存 [${prev.fileName}] 的 JSON 编辑内容（发送前将自动校验）`);
      }
    }
    selectedImportTaskId = taskId;
    renderImportDeck();
  }

  function renderImportDeck() {
    const conflicts = renderLiveBus();
    renderImportTaskList(conflicts);
    renderImportInspector();
  }

  // 任务执行操作: 单次发送 / 启动 / 停止 / 批量操作
  async function publishSingleImportTask(task, silentToast = false) {
    autoApplyDirtyBaselineIfNeeded(task, false);
    const parsed = parseTaskBaseline(task);
    await ensureBrokerConnected();
    const res = await api('/packets/publish', buildTaskPacketReq(task, parsed));
    applyInspectResultToTask(task, res);
    task.sentCount = (task.sentCount || 0) + 1;
    task.lastSentAt = Date.now();
    task.lastTimestampUs = res.timestampUs ?? task.lastTimestampUs;
    task.lastBytes = res.bytes ?? task.lastBytes;
    task.lastPayload = res.payload ?? parsed;
    task.lastError = null;
    renderImportDeck();
    if (!silentToast) {
      toast(`⚡ [${task.fileName}] 单次发送成功 → ${res.topic}`);
    }
    await refreshStatus();
  }

  async function startSingleImportTask(task, silentToast = false) {
    autoApplyDirtyBaselineIfNeeded(task, false);
    const parsed = parseTaskBaseline(task);
    const intervalMs = Math.round(Number(task.intervalMs ?? 1000));
    if (!Number.isFinite(intervalMs) || intervalMs < 50 || intervalMs > 60000) {
      throw new Error(`[${task.fileName}] 发送间隔必须在 50 ~ 60000 ms 之间`);
    }
    const jitterPct = Number(task.jitterPct ?? 2);
    if (!Number.isFinite(jitterPct) || jitterPct < 0 || jitterPct > 50) {
      throw new Error(`[${task.fileName}] 微调幅度必须在 0 ~ 50 % 之间`);
    }
    const maxRaw = String(task.maxCount ?? '').trim();
    const maxCount = maxRaw === '' ? null : (Math.round(Number(maxRaw)) > 0 ? Math.round(Number(maxRaw)) : null);

    await ensureBrokerConnected();
    const req = {
      taskId: task.taskId,
      ...buildTaskPacketReq(task, parsed),
      intervalMs,
      jitterPct,
      maxCount
    };
    const status = await api('/packets/loop/start', req);
    mergeBackendTaskStatus(task, status);
    startCustomPacketLoopsPolling();
    renderImportDeck();
    if (!silentToast) {
      toast(`▶ [${task.fileName}] 已启动持续微调发送 (${intervalMs}ms, ±${jitterPct}%)`);
    }
    await refreshStatus();
  }

  async function stopSingleImportTask(task, silentToast = false) {
    const status = await api('/packets/loop/stop', { taskId: task.taskId });
    mergeBackendTaskStatus(task, status);
    renderImportDeck();
    if (!silentToast) {
      toast(`⏹ [${task.fileName}] 已停止发送`);
    }
    if (!importTasks.some(t => t.running)) {
      stopCustomPacketLoopsPolling();
    }
    await refreshStatus();
  }

  async function stopAllImportTasks(silentToast = false) {
    const data = await api('/packets/loops/stop-all', {});
    syncAllBackendLoopsStatus(data);
    stopCustomPacketLoopsPolling();
    if (!silentToast) {
      toast('⏹ 已停止全部 JSON 基准回放任务');
    }
    await refreshStatus();
  }

  function mergeBackendTaskStatus(task, s) {
    if (!task || !s) return;
    task.running = !!s.running;
    if (s.detectedKind) task.detectedKind = s.detectedKind;
    if (s.topic) task.topic = s.topic;
    if (s.fileName && !task.fileName) task.fileName = s.fileName;
    if (s.intervalMs != null) task.intervalMs = s.intervalMs;
    if (s.jitterPct != null) task.jitterPct = s.jitterPct;
    if (s.maxCount != null && s.maxCount > 0) task.maxCount = String(s.maxCount);
    task.sentCount = s.sentCount ?? task.sentCount;
    task.failedCount = s.failedCount ?? task.failedCount;
    task.lastSentAt = s.lastSentAt ?? task.lastSentAt;
    task.lastTimestampUs = s.lastTimestampUs ?? task.lastTimestampUs;
    task.lastBytes = s.lastBytes ?? task.lastBytes;
    task.lastError = s.lastError || null;
    if (s.lastPayload != null) task.lastPayload = s.lastPayload;
  }

  function syncAllBackendLoopsStatus(data) {
    const backendTasks = Array.isArray(data?.tasks) ? data.tasks : [];
    const seenIds = new Set();
    let structuralChanged = false;

    for (const s of backendTasks) {
      if (!s || !s.taskId) continue;
      seenIds.add(s.taskId);
      let local = getImportTask(s.taskId);
      if (!local) {
        if (!s.running) continue;
        const extractedProd = extractProducerFromTopic(s.topic) || 'JSON_REPLAY';
        local = createImportTask({
          taskId: s.taskId,
          fileName: s.fileName || s.taskId,
          detectedKind: s.detectedKind || 'auto',
          producerCode: extractedProd,
          topic: s.topic || '',
          intervalMs: s.intervalMs ?? 1000,
          jitterPct: s.jitterPct ?? 2,
          maxCount: s.maxCount,
          baselineText: s.lastPayload ? JSON.stringify(s.lastPayload, null, 2) : '',
          baselinePayload: s.lastPayload || null,
          running: !!s.running,
          sentCount: s.sentCount || 0,
          failedCount: s.failedCount || 0,
          lastSentAt: s.lastSentAt || null,
          lastTimestampUs: s.lastTimestampUs || null,
          lastBytes: s.lastBytes || 0,
          lastError: s.lastError || null,
          lastPayload: s.lastPayload || null,
          intervalAutoSet: true
        });
        importTasks.push(local);
        if (!selectedImportTaskId) selectedImportTaskId = local.taskId;
        structuralChanged = true;
      } else {
        const prevRunning = local.running;
        const prevTopic = local.topic;
        mergeBackendTaskStatus(local, s);
        if (prevRunning !== local.running || prevTopic !== local.topic) {
          structuralChanged = true;
        }
      }
    }

    for (const local of importTasks) {
      if (local.running && !seenIds.has(local.taskId)) {
        local.running = false;
        structuralChanged = true;
      }
    }

    const anyRunningNow = importTasks.some(t => t.running);
    if (anyRunningNow) startCustomPacketLoopsPolling();
    else stopCustomPacketLoopsPolling();

    if (structuralChanged) {
      renderImportDeck();
    } else {
      renderLiveBus();
      patchImportTaskTelemetry();
    }
  }

  function stopCustomPacketLoopsPolling() {
    if (customPacketLoopsTimer) {
      clearInterval(customPacketLoopsTimer);
      customPacketLoopsTimer = null;
    }
  }

  function startCustomPacketLoopsPolling() {
    if (customPacketLoopsTimer) return;
    customPacketLoopsTimer = setInterval(() => {
      pollCustomPacketLoopsStatus();
    }, 1000);
  }

  async function pollCustomPacketLoopsStatus() {
    try {
      const data = await api('/packets/loops/status?includePayload=false');
      syncAllBackendLoopsStatus(data);
      await fetchSelectedTaskLatestPayloadIfVisible();
    } catch (_) {
      // 静默忽略初始化或短暂网络抖动
    }
  }

  // ---- 绑定导入区、批量工具栏、检视器与顶部总线按钮事件 ----
  if ($('choosePacketFileBtn') && $('importPacketFile')) {
    $('choosePacketFileBtn').onclick = () => $('importPacketFile').click();
    $('importPacketFile').onchange = e => {
      if (e.target.files?.length) importFilesBatch(e.target.files);
      e.target.value = '';
    };
  }

  if ($('importDropzone')) {
    const dz = $('importDropzone');
    dz.ondragover = e => { e.preventDefault(); dz.classList.add('drag-over'); };
    dz.ondragleave = () => dz.classList.remove('drag-over');
    dz.ondrop = e => {
      e.preventDefault();
      dz.classList.remove('drag-over');
      if (e.dataTransfer?.files?.length) importFilesBatch(e.dataTransfer.files);
    };
  }

  if ($('newBlankTaskBtn')) {
    $('newBlankTaskBtn').onclick = () => {
      const task = createImportTask({
        fileName: `paste-${importTasks.length + 1}.json`,
        producerCode: 'JSON_REPLAY',
        baselineText: ''
      });
      importTasks.push(task);
      selectedImportTaskId = task.taskId;
      activeInspTab = 'baseline';
      renderImportDeck();
      if ($('inspBaselineTextarea')) $('inspBaselineTextarea').focus();
    };
  }

  if ($('loadSample1128Btn')) {
    $('loadSample1128Btn').onclick = () => action(async () => {
      if (!catalog) await loadAlgorithmBaseline();
      const req = buildPushRequest('all');
      const packets = await api('/algorithms/preview-all', req);
      if (!Array.isArray(packets) || !packets.length) {
        throw new Error('未返回任何 1128 样例报文');
      }
      showImportGlobalError('');
      let firstId = null;
      let added = 0;
      for (const pkt of packets) {
        if (!pkt || !pkt.payload) continue;
        const kindTag = pkt.topic?.includes('/jx/') ? 'jx'
          : (pkt.topic?.includes('/gy/') ? 'gy'
            : (pkt.topic?.includes('/control/') ? 'control' : 'auto'));
        const fileName = `1128-sample-${kindTag}.json`;
        const text = JSON.stringify(pkt.payload, null, 2);
        const task = createImportTask({
          fileName,
          kind: kindTag,
          detectedKind: kindTag,
          producerCode: 'JSON_REPLAY',
          baselineText: text,
          baselinePayload: pkt.payload,
          intervalMs: defaultIntervalForKind(kindTag),
          intervalAutoSet: true,
          jitterPct: 2
        });
        importTasks.push(task);
        if (!firstId) firstId = task.taskId;
        added++;
        await inspectImportTask(task, true);
      }
      if (firstId) selectedImportTaskId = firstId;
      activeInspTab = 'baseline';
      renderImportDeck();
      toast(`✅ 已一键载入 ${added} 份 1128 样例包 (jx / gy / control)`);
    }, $('loadSample1128Btn'));
  }

  if ($('importSelectAll')) {
    $('importSelectAll').onchange = e => {
      const checked = e.target.checked;
      importTasks.forEach(t => { t.selected = checked; });
      renderImportDeck();
    };
  }

  if ($('importBatchStartBtn')) {
    $('importBatchStartBtn').onclick = () => action(async () => {
      const selected = importTasks.filter(t => t.selected);
      const targets = (selected.length ? selected : importTasks).filter(t => !t.running && hasTaskBaselineContent(t));
      if (!targets.length) {
        toast('没有可启动的待命任务', true);
        return;
      }
      await ensureBrokerConnected();
      let ok = 0;
      const errs = [];
      for (const t of targets) {
        try {
          await startSingleImportTask(t, true);
          ok++;
        } catch (e) {
          t.lastError = e.message;
          errs.push(`${t.fileName}: ${e.message}`);
        }
      }
      renderImportDeck();
      if (errs.length) {
        showImportGlobalError(`部分任务启动失败: ${errs.join('；')}`);
        toast(`已启动 ${ok} 个任务，${errs.length} 个失败`, true);
      } else {
        showImportGlobalError('');
        toast(`▶ 已批量启动 ${ok} 个 JSON 基准回放任务`);
      }
    }, $('importBatchStartBtn'));
  }

  if ($('importBatchStopBtn')) {
    $('importBatchStopBtn').onclick = () => action(async () => {
      const selectedRunning = importTasks.filter(t => t.selected && t.running);
      if (selectedRunning.length > 0 && selectedRunning.length < importTasks.filter(t => t.running).length) {
        let stopped = 0;
        for (const t of selectedRunning) {
          try {
            await stopSingleImportTask(t, true);
            stopped++;
          } catch (_) {}
        }
        renderImportDeck();
        toast(`⏹ 已停止选中的 ${stopped} 个 JSON 回放任务`);
        await refreshStatus();
      } else {
        await stopAllImportTasks(false);
      }
    }, $('importBatchStopBtn'));
  }

  if ($('importBatchPublishBtn')) {
    $('importBatchPublishBtn').onclick = () => action(async () => {
      const selected = importTasks.filter(t => t.selected);
      const targets = (selected.length ? selected : importTasks).filter(t => hasTaskBaselineContent(t));
      if (!targets.length) {
        toast('没有可发送的任务', true);
        return;
      }
      await ensureBrokerConnected();
      let ok = 0;
      const errs = [];
      for (const t of targets) {
        try {
          await publishSingleImportTask(t, true);
          ok++;
        } catch (e) {
          t.lastError = e.message;
          errs.push(`${t.fileName}: ${e.message}`);
        }
      }
      renderImportDeck();
      if (errs.length) {
        showImportGlobalError(`部分任务单次发送失败: ${errs.join('；')}`);
        toast(`单次发送完成：成功 ${ok} 个，失败 ${errs.length} 个`, true);
      } else {
        showImportGlobalError('');
        toast(`⚡ 已批量单次发送 ${ok} 个 JSON 基准报文`);
      }
    }, $('importBatchPublishBtn'));
  }

  if ($('importClearIdleBtn')) {
    $('importClearIdleBtn').onclick = () => action(async () => {
      const idleCount = importTasks.filter(t => !t.running).length;
      if (!idleCount) return;
      if (!confirm(`确认清空全部 ${idleCount} 个未运行的 JSON 回放任务？`)) return;
      await api('/packets/loops/clear-idle', {});
      importTasks = importTasks.filter(t => t.running);
      if (!importTasks.some(t => t.taskId === selectedImportTaskId)) {
        selectedImportTaskId = importTasks[0]?.taskId || null;
      }
      showImportGlobalError('');
      renderImportDeck();
      toast(`已清空 ${idleCount} 个未运行的 JSON 任务`);
    }, $('importClearIdleBtn'));
  }

  // 检视器字段编辑
  if ($('inspKindSelect')) {
    $('inspKindSelect').onchange = async e => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.kind = e.target.value;
      t.topic = '';
      if (t.baselineText.trim()) await inspectImportTask(t, true);
      else renderImportDeck();
    };
  }
  if ($('inspProducerInput')) {
    $('inspProducerInput').onchange = async e => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.producerCode = e.target.value.trim() || 'JSON_REPLAY';
      t.topic = '';
      if (t.baselineText.trim()) await inspectImportTask(t, true);
      else renderImportDeck();
    };
  }
  if ($('inspCollectorInput')) {
    $('inspCollectorInput').onchange = async e => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.collectorCode = e.target.value.trim();
      t.topic = '';
      if (t.baselineText.trim()) await inspectImportTask(t, true);
      else renderImportDeck();
    };
  }
  if ($('inspTopicOverride')) {
    $('inspTopicOverride').onchange = async e => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.topicOverride = e.target.value.trim();
      t.topic = '';
      if (t.baselineText.trim()) await inspectImportTask(t, true);
      else renderImportDeck();
    };
  }
  let jsonSyntaxTimer = null;
  function updateJsonSyntaxPill() {
    const pill = $('inspJsonSyntaxPill');
    const ta = $('inspBaselineTextarea');
    if (!pill || !ta) return;
    if (activeInspTab !== 'baseline') {
      pill.hidden = true;
      return;
    }
    const raw = (ta.value || '').trim();
    if (!raw) {
      pill.hidden = true;
      return;
    }
    try {
      const parsed = JSON.parse(raw);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        pill.hidden = false;
        pill.className = 'json-syntax-pill invalid';
        pill.textContent = '✗ 须为 JSON 对象';
        pill.title = '根节点必须为 JSON 对象 ({ ... })';
      } else {
        pill.hidden = false;
        pill.className = 'json-syntax-pill valid';
        pill.textContent = '✓ JSON 有效';
        pill.title = 'JSON 语法校验通过，按 Cmd/Ctrl+Enter 应用并重新校验';
      }
    } catch (err) {
      pill.hidden = false;
      pill.className = 'json-syntax-pill invalid';
      pill.textContent = '✗ 语法错误';
      pill.title = err.message || 'JSON 语法错误';
    }
  }

  function scheduleJsonSyntaxCheck() {
    clearTimeout(jsonSyntaxTimer);
    jsonSyntaxTimer = setTimeout(updateJsonSyntaxPill, 250);
  }

  if ($('inspBaselineTextarea')) {
    $('inspBaselineTextarea').oninput = e => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.dirty = e.target.value !== (t.baselineText || '');
      syncInspectorDirtyUI(t);
      updateImportBatchToolbar();
      scheduleJsonSyntaxCheck();
    };
    $('inspBaselineTextarea').addEventListener('keydown', e => {
      if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
        e.preventDefault();
        if ($('inspApplyJsonBtn') && !$('inspApplyJsonBtn').disabled) {
          $('inspApplyJsonBtn').click();
        }
      }
    });
  }
  if ($('inspFormatJsonBtn')) {
    $('inspFormatJsonBtn').onclick = () => {
      const t = getImportTask(selectedImportTaskId);
      const ta = $('inspBaselineTextarea');
      if (!t || !ta || t.running) return;
      const raw = ta.value.trim();
      if (!raw) { toast('基准 JSON 为空', true); return; }
      try {
        const formatted = JSON.stringify(JSON.parse(raw), null, 2);
        ta.value = formatted;
        t.dirty = formatted !== (t.baselineText || '');
        syncInspectorDirtyUI(t);
        updateImportBatchToolbar();
        updateJsonSyntaxPill();
        toast('已格式化基准 JSON');
      } catch (e) {
        toast('JSON 语法错误，无法格式化: ' + e.message, true);
      }
    };
  }
  if ($('inspApplyJsonBtn')) {
    $('inspApplyJsonBtn').onclick = () => action(async () => {
      const t = getImportTask(selectedImportTaskId);
      if (!t || t.running) return;
      t.baselineText = $('inspBaselineTextarea')?.value || '';
      t.baselinePayload = null;
      t.dirty = false;
      t.topic = '';
      syncInspectorDirtyUI(t);
      await inspectImportTask(t, false);
    }, $('inspApplyJsonBtn'));
  }
  if ($('inspDownloadJsonBtn')) {
    $('inspDownloadJsonBtn').onclick = () => {
      const t = getImportTask(selectedImportTaskId);
      if (!t) return;
      const isLatest = activeInspTab === 'latest';
      const content = isLatest
        ? (t.lastPayload != null ? JSON.stringify(t.lastPayload, null, 2) : '')
        : ($('inspBaselineTextarea')?.value || t.baselineText || '');
      if (!content) {
        toast('暂无可下载的 JSON 内容', true);
        return;
      }
      const base = (t.fileName || 'packet.json').replace(/\.json$/i, '');
      download(isLatest ? `${base}-latest.json` : `${base}.json`, content);
    };
  }
  if ($('inspCopyJsonBtn')) {
    $('inspCopyJsonBtn').onclick = () => {
      const t = getImportTask(selectedImportTaskId);
      if (!t) return;
      const text = activeInspTab === 'latest'
        ? (t.lastPayload != null ? JSON.stringify(t.lastPayload, null, 2) : '')
        : ($('inspBaselineTextarea')?.value || t.baselineText || '');
      if (!text) {
        toast('暂无可复制的 JSON 内容', true);
        return;
      }
      copyTextToClipboard(text, activeInspTab === 'latest' ? '已复制最新微调报文至剪贴板' : '已复制基准 JSON 至剪贴板');
    };
  }

  // 顶部总线与冲突横幅快捷按钮
  if ($('busStopSyntheticBtn')) {
    $('busStopSyntheticBtn').onclick = () => action(async () => {
      const status = await api('/algorithms/loop/stop', {});
      syncLoopUI(status);
      toast('⏹ 合成三轨引擎已停止');
      await refreshStatus();
    }, $('busStopSyntheticBtn'));
  }
  if ($('busStopAllImportBtn')) {
    $('busStopAllImportBtn').onclick = () => action(async () => {
      await stopAllImportTasks(false);
    }, $('busStopAllImportBtn'));
  }
  if ($('algoStopAllEnginesBtn')) {
    $('algoStopAllEnginesBtn').onclick = () => action(async () => {
      if (runtime?.algoLoop?.running) {
        try {
          const st = await api('/algorithms/loop/stop', {});
          syncLoopUI(st);
        } catch (_) {}
      }
      if (importTasks.some(t => t.running)) {
        try {
          await stopAllImportTasks(true);
        } catch (_) {}
      }
      toast('⏹ 已停止全部算法发送引擎（合成三轨 + JSON 回放池）');
      await refreshStatus();
    }, $('algoStopAllEnginesBtn'));
  }
  if ($('conflictStopSyntheticBtn')) {
    $('conflictStopSyntheticBtn').onclick = () => $('busStopSyntheticBtn')?.click();
  }
  if ($('conflictFixProducerBtn')) {
    $('conflictFixProducerBtn').onclick = () => action(async () => {
      const conflicts = computeTopicConflicts();
      let fixed = 0;
      for (const t of importTasks) {
        if (conflicts.conflictTaskIds.has(t.taskId) && !t.running && !isRawKind(t.detectedKind) && (t.producerCode || '').trim() !== 'JSON_REPLAY') {
          t.producerCode = 'JSON_REPLAY';
          t.topic = '';
          if (t.baselineText.trim()) await inspectImportTask(t, true);
          fixed++;
        }
      }
      renderImportDeck();
      if (fixed > 0) toast(`✅ 已将 ${fixed} 个冲突任务的 producerCode 切换为 JSON_REPLAY`);
    }, $('conflictFixProducerBtn'));
  }

  // 暴露给 app.js 全局顶栏 (#runningAlertBanner & #stopAll)
  window.fieldlabImportLoops = {
    getStatus: () => ({
      runningCount: importTasks.filter(t => t.running).length,
      totalCount: importTasks.length,
      tasks: importTasks
    }),
    refresh: () => pollCustomPacketLoopsStatus(),
    stopAll: () => stopAllImportTasks(true)
  };

  // ==========================================
  // 部件算法故障注入设置面板 (Fault Injection Modal)
  // ==========================================
  function setDialogHealthState(h, syncFlag = true) {
    const val = Number(h);
    if ($('faultHealthStateSelect')) $('faultHealthStateSelect').value = val;
    document.querySelectorAll('[data-fault-health]').forEach(b => {
      b.classList.toggle('active', b.dataset.faultHealth === String(val));
    });
    const label = $('faultHealthLabel');
    if (label) {
      label.textContent = healthNames[val] || val;
      label.style.color = val === 0 ? 'var(--success)' : val === 1 ? 'var(--accent)' : val === 2 ? 'var(--warning)' : 'var(--danger)';
    }
    // 联动设置故障标记 (仅用户交互或明确要求时同步，打开弹窗回填时不覆盖已保存值)
    if (syncFlag) {
      if (val >= 2) {
        setDialogFaultFlag(1);
      } else if (val === 0) {
        setDialogFaultFlag(0);
      }
    }
  }

  function setDialogFaultFlag(flag) {
    const f = Number(flag);
    if ($('faultAlarmFlagSelect')) $('faultAlarmFlagSelect').value = f;
    const btn1 = $('faultFlagBtn1');
    const btn0 = $('faultFlagBtn0');
    if (btn1 && btn0) {
      btn1.classList.toggle('active', f === 1);
      btn0.classList.toggle('active', f === 0);
      btn1.style.background = f === 1 ? 'var(--danger-subtle)' : '';
      btn1.style.borderColor = f === 1 ? 'var(--danger)' : '';
      btn1.style.color = f === 1 ? 'var(--danger)' : '';
      btn0.style.background = f === 0 ? 'var(--success-subtle)' : '';
      btn0.style.borderColor = f === 0 ? 'var(--success)' : '';
      btn0.style.color = f === 0 ? 'var(--success)' : '';
    }
  }

  function setDialogScore(scoreVal) {
    const score = Math.max(0, Math.min(100, Number(scoreVal)));
    if ($('faultScoreInput')) $('faultScoreInput').value = score.toFixed(1);
    if ($('faultScoreRange')) $('faultScoreRange').value = score;
    const preview = $('faultScorePreview');
    if (preview) {
      if (score < 60) {
        preview.className = 'badge error mono';
        preview.textContent = `${score.toFixed(1)} 分 · 报警区`;
      } else if (score < 85) {
        preview.className = 'badge warning mono';
        preview.textContent = `${score.toFixed(1)} 分 · 预警区`;
      } else {
        preview.className = 'badge success mono';
        preview.textContent = `${score.toFixed(1)} 分 · 正常区`;
      }
    }
  }

  function setDialogEnableSwitch(enabled) {
    const sw = $('faultEnableSwitch');
    if (sw) sw.checked = !!enabled;
    const label = $('faultEnableSwitchLabel');
    if (label) {
      label.className = enabled ? 'badge error mono' : 'badge success mono';
      label.textContent = enabled ? '已启用故障' : '未启用 (基线正常)';
    }
    const group = $('faultFieldsGroup');
    if (group) {
      group.style.opacity = enabled ? '1' : '0.45';
      group.style.pointerEvents = enabled ? 'auto' : 'none';
    }
  }

  function openFaultDialog(groupKey) {
    if (!catalog) return;
    const g = catalog.groups.find(x => x.key === groupKey);
    if (!g) return;

    $('faultTargetKey').value = groupKey;
    $('faultCompName').textContent = g.componentName || '设备级组件';
    $('faultCompCode').textContent = `(${g.componentCode || g.key})`;
    $('faultDevName').textContent = `${g.deviceName || g.deviceCode} (${g.deviceCode})`;
    $('faultAlgoCode').textContent = g.algorithmCode;

    const isPlc = g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS');
    $('faultCompTypeBadge').className = 'badge-tag ' + (isPlc ? 'plc' : 'daq');
    $('faultCompTypeBadge').textContent = isPlc ? '工艺 GY · PLC 50ms' : '机械 JX · 板卡 1000ms';
    $('faultGyWarningNotice').style.display = isPlc ? 'block' : 'none';
    $('faultMechanicalFields').style.display = isPlc ? 'none' : 'flex';

    const existing = componentFaults.get(groupKey);
    setDialogEnableSwitch(existing ? !!existing.enabled : true);
    setDialogHealthState(existing ? (existing.healthState ?? 3) : 3, false);
    setDialogFaultFlag(existing ? (existing.faultAlarmFlag ?? 1) : 1);
    $('faultDelayInput').value = existing ? String(existing.delaySeconds ?? 0) : '0';
    $('faultDurationInput').value = existing ? String(existing.durationSeconds ?? 0) : '0';
    setDialogScore(existing ? (existing.score ?? (isPlc ? 52.0 : 28.0)) : (isPlc ? 52.0 : 28.0));

    $('faultDialog').showModal();
  }

  $('closeFaultDialog').onclick = () => $('faultDialog').close();
  $('cancelFaultDialog').onclick = () => $('faultDialog').close();
  let faultBackdropDown = false;
  $('faultDialog').addEventListener('mousedown', (e) => {
    faultBackdropDown = e.target === $('faultDialog');
  });
  $('faultDialog').addEventListener('click', (e) => {
    if (!faultBackdropDown || e.target !== $('faultDialog')) return;
    faultBackdropDown = false;
    const rect = $('faultDialog').getBoundingClientRect();
    const isInDialog = (rect.top <= e.clientY && e.clientY <= rect.top + rect.height
      && rect.left <= e.clientX && e.clientX <= rect.left + rect.width);
    if (!isInDialog) {
      $('faultDialog').close();
    }
  });

  $('faultEnableSwitch').onchange = e => {
    setDialogEnableSwitch(e.target.checked);
  };

  document.querySelectorAll('[data-fault-health]').forEach(btn => {
    btn.onclick = () => {
      setDialogHealthState(btn.dataset.faultHealth);
    };
  });

  $('faultFlagBtn1').onclick = () => setDialogFaultFlag(1);
  $('faultFlagBtn0').onclick = () => setDialogFaultFlag(0);

  $('faultScoreRange').oninput = e => {
    setDialogScore(e.target.value);
  };
  $('faultScoreInput').oninput = e => {
    setDialogScore(e.target.value);
  };

  $('presetFaultPermanent').onclick = () => {
    const isPlc = $('faultCompTypeBadge').textContent.includes('GY');
    setDialogEnableSwitch(true);
    setDialogFaultFlag(1);
    setDialogHealthState(3);
    $('faultDelayInput').value = '0';
    $('faultDurationInput').value = '0';
    setDialogScore(isPlc ? 52.0 : 28.0);
    toast('已应用预设: 立即永久报警');
  };

  $('presetFaultTransient').onclick = () => {
    const isPlc = $('faultCompTypeBadge').textContent.includes('GY');
    setDialogEnableSwitch(true);
    setDialogFaultFlag(1);
    setDialogHealthState(3);
    $('faultDelayInput').value = '5';
    $('faultDurationInput').value = '15';
    setDialogScore(isPlc ? 52.0 : 28.0);
    toast('已应用预设: 5s后触发报警 (持续15s自愈)');
  };

  $('presetFaultRecover').onclick = () => {
    const isPlc = $('faultCompTypeBadge').textContent.includes('GY');
    setDialogEnableSwitch(false);
    setDialogFaultFlag(0);
    setDialogHealthState(0);
    $('faultDelayInput').value = '0';
    $('faultDurationInput').value = '0';
    setDialogScore(isPlc ? 91.0 : 94.5);
    toast('已应用预设: 恢复正常平稳');
  };

  $('clearComponentFaultBtn').onclick = () => {
    const key = $('faultTargetKey').value;
    componentFaults.delete(key);
    $('faultDialog').close();
    renderMatrix();
    toast('已清除该部件故障配置，恢复基线状态');
  };

  $('faultForm').onsubmit = (e) => {
    e.preventDefault();
    const key = $('faultTargetKey').value;
    const isEnabled = $('faultEnableSwitch').checked;
    const isPlc = $('faultCompTypeBadge').textContent.includes('GY');

    if (!isEnabled) {
      componentFaults.delete(key);
      toast('已关闭该部件故障注入，恢复正常状态');
    } else {
      componentFaults.set(key, {
        enabled: true,
        faultAlarmFlag: isPlc ? 0 : Number($('faultAlarmFlagSelect').value),
        healthState: isPlc ? 0 : Number($('faultHealthStateSelect').value),
        delaySeconds: Math.max(0, Number($('faultDelayInput').value || 0)),
        durationSeconds: Math.max(0, Number($('faultDurationInput').value || 0)),
        score: Math.max(0, Math.min(100, Number($('faultScoreInput').value || (isPlc ? 52.0 : 28.0))))
      });
      const compName = $('faultCompName').textContent;
      toast(`已设置部件 [${compName}] 故障注入: ${isPlc ? '效能异常' : '报警'} (延时${$('faultDelayInput').value}s)`);
    }
    $('faultDialog').close();
    renderMatrix();
  };

  // ==========================================
  // TAB 3: SSE 实时核验 (深度对齐 wd-process 18880 四大流接口)
  // ==========================================
  let selectedSseChannel = 'points'; // 'points', 'hf/points', 'features', 'overview'
  let allComponents = [];
  let baselineCollectors = [];
  let baselinePoints = [];
  let lastSseFrame = null;
  let sseFrameFrozen = false;
  let pointTrends = new Map();

  async function loadComponents() {
    if (allComponents.length) return allComponents;
    try {
      const res = await fetch('/baseline_assets.json');
      if (res.ok) {
        const data = await res.json();
        allComponents = data.components || [];
        baselineCollectors = data.collectors || [];
        baselinePoints = data.points || [];
        renderComponentOptions();
      }
    } catch (e) {
      console.warn('载入部件基线失败:', e);
    }
    return allComponents;
  }

  function resolvePointMeta(pointId) {
    const targetId = String(pointId);
    const livePts = (typeof project !== 'undefined' && project?.assets?.points) ? project.assets.points : [];
    const liveCols = (typeof project !== 'undefined' && project?.assets?.collectors) ? project.assets.collectors : [];
    const findIn = (pts, cols) => {
      const pt = pts.find(p => String(p.id) === targetId);
      if (!pt) return null;
      const col = cols.find(c => String(c.id) === String(pt.collectorId) || (pt.collectorCode && c.code === pt.collectorCode));
      const baseCol = baselineCollectors.find(c => (pt.collectorCode && c.code === pt.collectorCode) || String(c.id) === String(pt.collectorId));
      const effCol = col || baseCol;
      const type = effCol?.type || (/^PLC_/i.test(pt.collectorCode || '') ? 'plc' : 'daq');
      const frequencyHz = type === 'daq'
        ? (effCol?.frequency || (effCol?.code?.endsWith('_200K') ? 200000 : 10000))
        : null;
      return { id: pt.id, code: pt.code, type, frequencyHz };
    };
    return findIn(livePts, liveCols) || findIn(baselinePoints, baselineCollectors);
  }

  function renderComponentOptions() {
    const sel = $('sseComponent');
    if (!sel) return;
    const groups = {
      FEED: '供料系统 FEED (24部件)',
      FILT: '过滤系统 FILT (28部件)',
      FTGT: '炉尾气处理系统 FTGT (30部件)',
      CAS: '压空系统 CAS (28部件)',
      NPCS: '负压控制系统 NPCS (30部件)'
    };
    let html = '';
    let first = true;
    for (const [sys, label] of Object.entries(groups)) {
      const comps = allComponents.filter(c => c.deviceCode === sys);
      if (comps.length) {
        html += `<optgroup label="${escapeHtml(label)}">`;
        for (const c of comps) {
          html += `<option value="${escapeHtml(c.id)}" ${first ? 'selected' : ''}>[${escapeHtml(c.deviceCode)}] ${escapeHtml(c.name || c.code)} (${escapeHtml(c.code)}, ID:${escapeHtml(c.id)})</option>`;
          first = false;
        }
        html += `</optgroup>`;
      }
    }
    sel.innerHTML = html;
  }

  function switchSseChannel(channel) {
    selectedSseChannel = channel;
    document.querySelectorAll('[data-sse-channel]').forEach(btn => {
      btn.classList.toggle('active', btn.dataset.sseChannel === channel);
    });

    const badge = $('sseEndpointBadge');
    const hint = $('sseChannelHint');
    const compBlock = $('sseCompBlock');
    const srcBlock = $('sseSourceBlock');
    const idsBlock = $('sseIdsBlock');
    const waveCont = $('sseWaveContainer');
    const rawCard = $('sseRawCard');
    const trendCard = $('sseTrendCard');
    const ovCont = $('sseOverviewContainer');

    if (channel === 'points') {
      if (badge) badge.textContent = 'GET /api/v1/stream/points';
      if (hint) hint.textContent = 'PLC 实时点值流：持续接收按部件或 ID 订阅的 PLC 真实采样点值 (POINT_VALUES)';
      if (compBlock) compBlock.style.opacity = '1';
      if (srcBlock) srcBlock.style.opacity = '0.35';
      if (idsBlock) idsBlock.style.opacity = '1';
      if ($('sseComponent')) $('sseComponent').disabled = false;
      if ($('sseSourceType')) $('sseSourceType').disabled = true;
      if ($('sseIds')) $('sseIds').disabled = false;
      if (waveCont) { waveCont.hidden = false; waveCont.classList.add('single-pane'); }
      if (rawCard) rawCard.hidden = true;
      if (trendCard) trendCard.hidden = false;
      if (ovCont) ovCont.hidden = true;
      if ($('trendChannelLabel')) $('trendChannelLabel').textContent = 'PLC 点值趋势通道 (POINT_VALUES)';
    } else if (channel === 'hf/points') {
      if (badge) badge.textContent = 'GET /api/v1/stream/hf/points';
      if (hint) hint.textContent = '高频板卡波形流：在 ID 过滤栏填入同频 DAQ 测点 ID（≤10kHz 最多 6 个，>10kHz 超高频如 200kHz 仅限 1 个），持续接收原始波形 (RAW_DATA)';
      if (compBlock) compBlock.style.opacity = '0.35';
      if (srcBlock) srcBlock.style.opacity = '0.35';
      if (idsBlock) idsBlock.style.opacity = '1';
      if ($('sseComponent')) $('sseComponent').disabled = true;
      if ($('sseSourceType')) $('sseSourceType').disabled = true;
      if ($('sseIds')) {
        $('sseIds').disabled = false;
        if (!$('sseIds').value.trim()) $('sseIds').value = '1';
      }
      if (waveCont) { waveCont.hidden = false; waveCont.classList.add('single-pane'); }
      if (rawCard) rawCard.hidden = false;
      if (trendCard) trendCard.hidden = true;
      if (ovCont) ovCont.hidden = true;
      if ($('waveChannelLabel')) $('waveChannelLabel').textContent = '高频原始波形通道 (RAW_DATA · /hf/points)';
    } else if (channel === 'features') {
      if (badge) badge.textContent = 'GET /api/v1/stream/features';
      if (hint) hint.textContent = '算法特征流：持续接收各部件 1128 特征值、报警等级与来源类型 (FEATURE_VALUES)';
      if (compBlock) compBlock.style.opacity = '1';
      if (srcBlock) srcBlock.style.opacity = '1';
      if (idsBlock) idsBlock.style.opacity = '1';
      if ($('sseComponent')) $('sseComponent').disabled = false;
      if ($('sseSourceType')) $('sseSourceType').disabled = false;
      if ($('sseIds')) $('sseIds').disabled = false;
      if (waveCont) { waveCont.hidden = false; waveCont.classList.add('single-pane'); }
      if (rawCard) rawCard.hidden = true;
      if (trendCard) trendCard.hidden = false;
      if (ovCont) ovCont.hidden = true;
      if ($('trendChannelLabel')) $('trendChannelLabel').textContent = '算法特征时序趋势 (FEATURE_VALUES)';
    } else if (channel === 'overview') {
      if (badge) badge.textContent = 'GET /api/v1/stream/overview';
      if (hint) hint.textContent = '全厂总览快照：接收全厂 5 大系统 140 部件健康评分、资产统计、采集速率与异常变量快照 (OVERVIEW_SNAPSHOT)';
      if (compBlock) compBlock.style.opacity = '0.35';
      if (srcBlock) srcBlock.style.opacity = '0.35';
      if (idsBlock) idsBlock.style.opacity = '0.35';
      if ($('sseComponent')) $('sseComponent').disabled = true;
      if ($('sseSourceType')) $('sseSourceType').disabled = true;
      if ($('sseIds')) $('sseIds').disabled = true;
      if (waveCont) waveCont.hidden = true;
      if (ovCont) ovCont.hidden = false;
    }
    redrawCanvases();
  }

  document.querySelectorAll('[data-sse-channel]').forEach(btn => {
    btn.onclick = () => {
      switchSseChannel(btn.dataset.sseChannel);
      if (sseEnabled) {
        disconnectSse();
        toast('通道已切换，请重新点击“连接主系统 SSE”');
      }
    };
  });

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
    frameCounts = { RAW_DATA: 0, POINT_VALUES: 0, FEATURE_VALUES: 0, OVERVIEW_SNAPSHOT: 0 };
    featureTrends = new Map();
    pointTrends = new Map();
    lastRaw = null;
    lastSseFrame = null;
    for (const id of ['rawFrames', 'featureFrames', 'statusFrames']) $(id).textContent = '0';
    $('lastEventTime').textContent = '—';
    $('receivedPoint').innerHTML = '';
    $('receivedFeature').innerHTML = '';
    $('sseFrameBox').textContent = '等待订阅主系统 SSE (wd-process 18880)…';
    $('sseFrameTypeBadge').textContent = 'STANDBY';
    if ($('ovScore')) $('ovScore').textContent = '—';
    if ($('ovChange')) $('ovChange').textContent = '';
    if ($('ovAssets')) $('ovAssets').textContent = '—';
    if ($('ovCollection')) $('ovCollection').textContent = '—';
    if ($('ovControl')) $('ovControl').textContent = '—';
    if ($('ovAbnormalCodes')) {
      $('ovAbnormalCodes').textContent = '无异常';
      $('ovAbnormalCodes').style.color = 'var(--text-muted)';
    }
    if ($('ovAlarms')) $('ovAlarms').textContent = '—';
    plot('receivedWave', []);
    plot('featureWave', []);
  }

  $('clearSse').onclick = clearReception;
  $('stopSse').onclick = disconnectSse;

  if ($('freezeSseFrameBtn')) {
    $('freezeSseFrameBtn').onclick = () => {
      sseFrameFrozen = !sseFrameFrozen;
      const btn = $('freezeSseFrameBtn');
      btn.classList.toggle('active', sseFrameFrozen);
      const span = btn.querySelector('span');
      if (span) span.textContent = sseFrameFrozen ? '继续帧日志' : '暂停帧日志';
      if (!sseFrameFrozen && lastSseFrame && $('sseFrameBox')) {
        $('sseFrameBox').textContent = JSON.stringify(lastSseFrame, null, 2);
      }
    };
  }

  if ($('copySseFrameBtn')) {
    $('copySseFrameBtn').onclick = () => {
      if (lastSseFrame) {
        copyTextToClipboard(JSON.stringify(lastSseFrame, null, 2), '已复制 SSE 事件帧 JSON 至剪贴板');
      } else {
        toast('暂无接收到的 SSE 事件帧', true);
      }
    };
  }

  $('startSse').onclick = () => {
    try {
      const channel = selectedSseChannel;
      const compVal = $('sseComponent')?.value || (allComponents[0]?.id ? String(allComponents[0].id) : '1');
      const srcVal = $('sseSourceType')?.value;
      const idsVal = $('sseIds')?.value.trim();
      const rawTokens = idsVal ? idsVal.split(',').map(s => s.trim()).filter(Boolean) : [];
      const ids = rawTokens.length ? rawTokens.map(s => Number(s)) : null;
      if (ids && ids.some(n => !Number.isInteger(n) || n <= 0)) {
        throw Error('ID 过滤栏只能包含正整数测点/特征 ID（英文逗号分隔）');
      }
      if (channel === 'hf/points') {
        if (!ids || !ids.length || ids.length > 6 || new Set(ids).size !== ids.length) {
          throw Error('hf/points 通道需要填写 1～6 个不重复的有效 DAQ 测点 ID');
        }
        const freqs = new Set();
        for (const id of ids) {
          const meta = resolvePointMeta(id);
          if (meta) {
            if (meta.type === 'plc') {
              throw Error(`测点 #${id} (${meta.code}) 为 PLC 测点，请切换至 /points 通道或填写 DAQ 高频测点 ID`);
            }
            if (meta.frequencyHz) freqs.add(meta.frequencyHz);
          }
        }
        if (freqs.size > 1) {
          throw Error('订阅的高频测点采样频率必须一致（不能混订 10kHz 与 200kHz 测点）');
        }
        if (freqs.size === 1 && Array.from(freqs)[0] > 10000 && ids.length > 1) {
          throw Error('超过 10kHz 的超高频测点（200kHz）每次仅允许订阅 1 个');
        }
      }

      const req = {
        platform: platform(),
        clientId: $('sseClient')?.value.trim() || 'fieldlab-' + crypto.randomUUID().slice(0, 8),
        channel,
        componentId: (channel === 'points' || channel === 'features') && compVal ? Number(compVal) : null,
        sourceType: channel === 'features' && srcVal && srcVal !== 'all' ? srcVal : null,
        ids: channel !== 'overview' && ids && ids.length ? ids : null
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
        if (!response.ok) {
          let errDetail = 'HTTP ' + response.status;
          try {
            const errJson = await response.json();
            errDetail = errJson.message || errDetail;
          } catch (_) {
            try { errDetail = await response.text(); } catch (_) {}
          }
          throw Error(errDetail);
        }
        if (!response.headers.get('Content-Type')?.includes('text/event-stream')) {
          throw Error('返回数据类型不是 text/event-stream');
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
        sseStatus('已断开: ' + e.message, 'error');
        toast('主系统 SSE: ' + e.message, true);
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
    let name = 'message', dataLines = [];
    for (const line of frame.split('\n')) {
      if (line.startsWith('event:')) name = line.slice(6).trim();
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart());
    }
    if (!dataLines.length) return;
    const rawText = dataLines.join('\n');
    let parsed;
    try {
      parsed = JSON.parse(rawText);
    } catch (e) {
      console.warn('SSE JSON parse error:', e, rawText);
      return;
    }

    lastSseFrame = parsed;
    if (!sseFrameFrozen) {
      if ($('sseFrameTypeBadge')) $('sseFrameTypeBadge').textContent = name || parsed.event || parsed.type || 'DATA';
      if ($('sseFrameBox')) $('sseFrameBox').textContent = JSON.stringify(parsed, null, 2);
    }

    if (name === 'CONNECTED') {
      sseStatus('● 已连接主系统', 'success');
      return;
    }
    if (name === 'RELAY_ERROR') {
      sseStatus('主系统报错: ' + (parsed.message || rawText), 'error');
      toast('主系统 SSE: ' + (parsed.message || rawText), true);
      return;
    }

    const event = parsed.event || parsed.type || name;
    const payload = (parsed.data !== undefined) ? parsed.data : parsed;
    $('lastEventTime').textContent = new Date().toLocaleTimeString();

    if (event === 'RAW_DATA') {
      frameCounts.RAW_DATA = (frameCounts.RAW_DATA || 0) + 1;
      $('rawFrames').textContent = frameCounts.RAW_DATA;
      lastRaw = payload;
      if (payload.points && payload.points.length) {
        const pointSel = $('receivedPoint');
        const existingVals = new Set(Array.from(pointSel.options).map(o => o.value));
        for (const p of payload.points) {
          const valStr = String(p.id);
          const len = Array.isArray(p.values) ? p.values.length : 0;
          const label = `测点 #${valStr} (${len} 点波形)`;
          if (!existingVals.has(valStr)) {
            const opt = document.createElement('option');
            opt.value = valStr;
            opt.textContent = label;
            pointSel.appendChild(opt);
            existingVals.add(valStr);
          } else {
            const opt = Array.from(pointSel.options).find(o => o.value === valStr);
            if (opt) opt.textContent = label;
          }
        }
        if (!pointSel.value && pointSel.options.length) {
          pointSel.value = pointSel.options[0].value;
        }
        renderRaw();
      }
    } else if (event === 'POINT_VALUES') {
      const items = payload.items || [];
      frameCounts.POINT_VALUES = (frameCounts.POINT_VALUES || 0) + items.length;
      $('featureFrames').textContent = (frameCounts.POINT_VALUES || 0) + (frameCounts.FEATURE_VALUES || 0);
      const featSel = $('receivedFeature');
      const existingVals = new Set(Array.from(featSel.options).map(o => o.value));
      for (const item of items) {
        const key = String(item.id);
        const trend = pointTrends.get(key) || [];
        trend.push({ ts: item.ts, value: item.value });
        pointTrends.set(key, trend.slice(-60));
        const valText = item.value != null && Number.isFinite(Number(item.value)) ? Number(item.value).toFixed(2) : '--';
        const label = `测点 #${key} (当前值: ${valText})`;
        if (!existingVals.has(key)) {
          const opt = document.createElement('option');
          opt.value = key;
          opt.textContent = label;
          featSel.appendChild(opt);
          existingVals.add(key);
        } else {
          const opt = Array.from(featSel.options).find(o => o.value === key);
          if (opt) opt.textContent = label;
        }
      }
      if (!featSel.value && featSel.options.length) {
        featSel.value = featSel.options[0].value;
      }
      renderPointTrend();
    } else if (event === 'FEATURE_VALUES') {
      const items = payload.items || [];
      frameCounts.FEATURE_VALUES = (frameCounts.FEATURE_VALUES || 0) + items.length;
      $('featureFrames').textContent = (frameCounts.POINT_VALUES || 0) + (frameCounts.FEATURE_VALUES || 0);
      const featSel = $('receivedFeature');
      const existingVals = new Set(Array.from(featSel.options).map(o => o.value));
      for (const item of items) {
        const key = String(item.id);
        const trend = featureTrends.get(key) || [];
        trend.push({ ts: item.ts, value: item.value });
        featureTrends.set(key, trend.slice(-60));
        const valText = item.value != null && Number.isFinite(Number(item.value)) ? Number(item.value).toFixed(2) : '--';
        const srcText = String(item.sourceType || 'daq');
        const label = `特征 #${key} (${srcText}, 值: ${valText})`;
        if (!existingVals.has(key)) {
          const opt = document.createElement('option');
          opt.value = key;
          opt.textContent = label;
          featSel.appendChild(opt);
          existingVals.add(key);
        } else {
          const opt = Array.from(featSel.options).find(o => o.value === key);
          if (opt) opt.textContent = label;
        }
      }
      if (!featSel.value && featSel.options.length) {
        featSel.value = featSel.options[0].value;
      }
      renderFeature();
    } else if (event === 'OVERVIEW_SNAPSHOT') {
      frameCounts.OVERVIEW_SNAPSHOT = (frameCounts.OVERVIEW_SNAPSHOT || 0) + 1;
      $('statusFrames').textContent = frameCounts.OVERVIEW_SNAPSHOT;
      renderOverview(payload);
    }
  }

  function renderOverview(data) {
    if (!data) return;
    const s = data.summary;
    if (s) {
      if (s.health && $('ovScore')) {
        $('ovScore').textContent = s.health.score != null ? s.health.score.toFixed(1) + ' 分' : '—';
        if (s.health.change != null && $('ovChange')) {
          const sign = s.health.change >= 0 ? '↑+' : '↓';
          $('ovChange').textContent = sign + s.health.change.toFixed(1);
          $('ovChange').style.color = s.health.change >= 0 ? 'var(--success)' : 'var(--danger)';
        }
      }
      if (s.assets && $('ovAssets')) {
        $('ovAssets').textContent = `${s.assets.deviceCount || 5} 系统 · ${s.assets.componentCount || 140} 部件`;
      }
      if (s.collection && $('ovCollection')) {
        $('ovCollection').textContent = `${((s.collection.rate || 0) / 1000).toFixed(0)}k Sps · ${s.collection.pointCount || 507} 测点`;
      }
      if (s.control && $('ovControl')) {
        const eff = s.control.effectiveness != null ? (s.control.effectiveness * 100).toFixed(0) + '%' : '100%';
        $('ovControl').textContent = `${s.control.stateName || '自控正常'} (效能 ${eff})`;
      }
      if (s.variables && $('ovAbnormalCodes')) {
        const codes = s.variables.codes || [];
        $('ovAbnormalCodes').textContent = codes.length ? codes.join(', ') : '全系统受控正常 (0)';
        $('ovAbnormalCodes').style.color = codes.length ? 'var(--danger)' : 'var(--success)';
      }
      if (s.alarms && $('ovAlarms')) {
        $('ovAlarms').textContent = `活跃:${s.alarms.active || 0} · 预警:${s.alarms.warning || 0} · 报警:${s.alarms.alarm || 0} · 危险:${s.alarms.critical || 0}`;
      }
    }
  }

  function renderPointTrend() {
    const key = $('receivedFeature').value;
    const trend = pointTrends.get(key) || [];
    plot('featureWave', trend.map(p => p.value));
  }

  function renderRaw() {
    if (!lastRaw || !lastRaw.points) return;
    const point = lastRaw.points.find(p => String(p.id) === $('receivedPoint').value) || lastRaw.points[0];
    if (!point || !point.values) return;
    plot('receivedWave', point.values.slice(0, 500));
  }

  function renderFeature() {
    const trend = featureTrends.get($('receivedFeature').value) || [];
    plot('featureWave', trend.map(p => p.value));
  }

  $('receivedPoint').onchange = renderRaw;
  $('receivedFeature').onchange = () => {
    if (selectedSseChannel === 'points') renderPointTrend();
    else renderFeature();
  };

  function plot(id, values) {
    const c = $(id);
    if (!c) return;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = c.getBoundingClientRect();
    const w = Math.max(300, Math.round(rect.width || 500));
    const h = Math.max(150, Math.round(rect.height || 190));
    if (c.width !== Math.round(w * dpr) || c.height !== Math.round(h * dpr)) {
      c.width = Math.round(w * dpr);
      c.height = Math.round(h * dpr);
    }
    const ctx = c.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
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
    const numericValues = (values || []).filter(v => v != null && Number.isFinite(Number(v))).map(Number);
    if (!numericValues.length) {
      ctx.fillStyle = textMuted;
      ctx.font = '11px ui-monospace, monospace';
      ctx.fillText('STANDBY · 等待主系统 SSE 事件推送…', 15, h / 2 + 4);
      return;
    }
    let min = Math.min(...numericValues), max = Math.max(...numericValues);
    if (max === min) { min -= 1; max += 1; }
    ctx.shadowColor = glow;
    ctx.shadowBlur = isDark ? 6 : 3;
    ctx.strokeStyle = trace;
    ctx.lineWidth = 1.75;
    ctx.beginPath();
    numericValues.forEach((v, i) => {
      const x = 10 + i / Math.max(numericValues.length - 1, 1) * (w - 20);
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

  function redrawCanvases() {
    if (selectedSseChannel === 'hf/points') {
      if (lastRaw?.points?.length) renderRaw();
      else plot('receivedWave', []);
    } else if (selectedSseChannel === 'points') {
      renderPointTrend();
    } else if (selectedSseChannel === 'features') {
      renderFeature();
    }
  }

  async function jumpToSse(opts = {}) {
    await loadComponents();
    switchView('verificationPage');
    if (opts.channel) {
      switchSseChannel(opts.channel);
    } else if (opts.collector?.type === 'daq') {
      switchSseChannel('hf/points');
      const ps = (project.assets?.points || []).filter(p => p.collectorId === opts.collector.id || p.collectorCode === opts.collector.code);
      const matchPt = ps.find(p => p.code === opts.point) || ps[0];
      if (matchPt?.id && $('sseIds')) {
        $('sseIds').value = String(matchPt.id);
      }
    } else if (opts.collector?.type === 'plc') {
      switchSseChannel('points');
      const ps = (project.assets?.points || []).filter(p => p.collectorId === opts.collector.id || p.collectorCode === opts.collector.code);
      const matchPt = ps.find(p => p.code === opts.point);
      if (matchPt?.id && $('sseIds')) {
        $('sseIds').value = String(matchPt.id);
      }
    }
    toast('已跳转至 SSE 实时核验，点击“连接主系统 SSE”即可开始验证');
  }

  function updateFooter() {
    if (currentView === 'verificationPage') {
      $('footerStatus').textContent = 'SSE · ' + $('sseState').textContent;
    }
  }

  if ($('algoProducer')) {
    $('algoProducer').addEventListener('input', () => renderLiveBus());
  }
  if ($('algoLoopControl')) {
    $('algoLoopControl').addEventListener('change', () => renderLiveBus());
  }

  window.lab = { syncProject, updateFooter, syncRuntimeLoop, redrawCanvases, jumpToSse, switchView, linkedPlan: () => null };
  syncProject();
  switchSseChannel('points');
  clearReception();
  loadComponents();
  const savedUi = window.fieldlabUiState?.load?.() || {};
  if (savedUi.algoView) switchAlgoView(savedUi.algoView, false);
  if (savedUi.activeView && savedUi.activeView !== 'collectorPage') {
    switchView(savedUi.activeView, false);
  }
  renderLiveBus();
  pollCustomPacketLoopsStatus();
  setInterval(() => {
    if (currentView === 'algorithmPage') syncRuntimeLoop();
  }, 1500);
})();
