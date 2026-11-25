'use strict';
(() => {
  let catalog = null, currentProfile = '', sseController = null, sseEnabled = false, sseVersion = 0, lastRaw = null;
  let frameCounts = { RAW_DATA: 0, POINT_VALUES: 0, FEATURE_VALUES: 0, OVERVIEW_SNAPSHOT: 0 };
  let featureTrends = new Map();
  let currentView = 'collectorPage';
  let matrixFilter = 'all'; // 'all', 'mechanical', 'process'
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
    try {
      if (typeof project !== 'undefined' && project && project.platform && project.platform.baseUrl) {
        base = project.platform.baseUrl;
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
      collectorsPath: '/api/v1/collectors/list',
      pointsPath: '/api/v1/points/list',
      bearerToken: token,
      mapping: {}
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

  function switchView(view) {
    currentView = view;
    for (const id of ['collectorPage', 'algorithmPage', 'verificationPage']) $(id).hidden = id !== view;
    document.querySelectorAll('[data-view]').forEach(b => b.classList.toggle('active', b.dataset.view === view));
    if (view === 'algorithmPage') {
      if (!catalog) loadAlgorithmBaseline();
      else renderMatrix();
    } else if (view === 'verificationPage') {
      loadComponents();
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

    // 动态同步分类触发按钮的组数
    const jxCount = catalog.groups.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS')).length;
    const gyCount = catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).length;
    const jxBtnSpan = $('pushJxBtn')?.querySelector('span');
    if (jxBtnSpan) jxBtnSpan.textContent = `仅推机械 (${jxCount} 组)`;
    const gyBtnSpan = $('pushGyBtn')?.querySelector('span');
    if (gyBtnSpan) gyBtnSpan.textContent = `仅推工艺 (${gyCount} 组)`;

    // 动态同步筛选胶囊的组数
    const allPill = document.querySelector('[data-algo-filter="all"]');
    if (allPill) allPill.textContent = `全部 (${catalog.groups.length})`;
    const jxPill = document.querySelector('[data-algo-filter="mechanical"]');
    if (jxPill) jxPill.textContent = `机械 (${jxCount})`;
    const gyPill = document.querySelector('[data-algo-filter="process"]');
    if (gyPill) gyPill.textContent = `工艺 (${gyCount})`;

    // 填充按设备推送下拉选框
    const devFilter = $('algoDeviceFilter');
    if (devFilter) {
      devFilter.innerHTML = [
        `<option value="all">全厂全部设备 (${catalog.groups.length} 组 · ${catalog.devices.length}大系统)</option>`,
        ...catalog.devices.map(d => {
          const count = catalog.groups.filter(g => g.deviceCode === d.code).length;
          return `<option value="${escapeHtml(d.code)}">${escapeHtml(d.name || d.code)} (${escapeHtml(d.code)} · ${count}组)</option>`;
        })
      ].join('');

      devFilter.onchange = () => {
        const dev = devFilter.value;
        matrixFilter = dev;
        updateMatrixFilterPills();
        renderMatrix();
      };
    }

    renderMatrix();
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

      return `<tr class="${rowClass}">
        <td style="text-align:center;">
          <input type="checkbox" class="algo-row-cb" data-key="${escapeHtml(g.key)}" ${isChecked ? 'checked' : ''} style="cursor:pointer; width:13px; height:13px; accent-color:var(--accent);">
        </td>
        <td class="mono" style="color:var(--text-faint); font-size:10px;">${idx + 1}</td>
        <td><strong>${escapeHtml(g.deviceName || g.deviceCode)}</strong><br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.deviceCode)}</small></td>
        <td><strong>${escapeHtml(g.componentName || '设备级')}</strong> ${anomalyNote}<br><small class="mono" style="color:var(--text-muted);">${escapeHtml(g.componentCode || '—')}</small></td>
        <td><span class="badge-tag ${isPlc ? 'plc' : 'daq'}">${isPlc ? '工艺 GY' : '机械 JX'}</span></td>
        <td class="mono" style="font-size:10px; color:var(--text-muted);">${escapeHtml(g.algorithmCode)}</td>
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

    syncSelectAllCheckbox(list);
  }

  function updateSelectedUI(list) {
    const selCount = selectedKeys.size;
    const btn = $('pushSelectedBtn');
    const cntEl = $('algoSelectedCount');
    if (cntEl) cntEl.textContent = selCount;
    if (btn) btn.style.display = selCount > 0 ? 'inline-flex' : 'none';
    syncSelectAllCheckbox(list);
    document.querySelectorAll('#algoMatrixTbody tr').forEach(tr => {
      const cb = tr.querySelector('.algo-row-cb');
      if (cb) {
        tr.classList.toggle('row-selected', cb.checked);
      }
    });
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
      let list = catalog ? catalog.groups : [];
      if (matrixFilter === 'mechanical') {
        list = list.filter(g => g.sourceType !== 'plc' && !g.algorithmCode.includes('PROCESS'));
      } else if (matrixFilter === 'process') {
        list = list.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS'));
      } else if (matrixFilter && matrixFilter !== 'all') {
        list = list.filter(g => g.deviceCode === matrixFilter);
      }
      if (masterSelectAll.checked) {
        list.forEach(g => selectedKeys.add(g.key));
      } else {
        list.forEach(g => selectedKeys.delete(g.key));
      }
      renderMatrix();
      updateSelectedUI(list);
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
        componentFaults.clear();
        toast('已应用: 全系统平稳健康基线 (所有部件已复位正常)');
      } else if (currentScenario === 'pump_cavitation' || currentScenario === 'bearing_warn') {
        $('jxScoreRange').value = 42.0; $('jxScoreVal').textContent = '42.0 分';
        setHealthState(2);
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FEED') || g.key.includes('P221')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 1, healthState: 2, delaySeconds: 0, durationSeconds: 0, score: 42.0 });
          }
        });
        toast('已注入: 供料草酸计量泵气蚀预警 (FEED P221: healthState=2, faultAlarmFlag=1)');
      } else if (currentScenario === 'vacuum_anomaly' || currentScenario === 'preheater_plug') {
        $('gyScoreRange').value = 52.0; $('gyScoreVal').textContent = '52.0 分';
        setHealthState(0);
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FILT') || g.key.includes('V116')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 0, healthState: 0, delaySeconds: 0, durationSeconds: 0, score: 52.0 });
          }
        });
        toast('已注入: 过滤系统真空缓冲罐压差异常 (FILT V116: gy效能评分 52.0)');
      } else if (currentScenario === 'exhaust_alarm' || currentScenario === 'cooler_alarm') {
        $('jxScoreRange').value = 28.0; $('jxScoreVal').textContent = '28.0 分';
        setHealthState(3);
        catalog?.groups?.forEach(g => {
          if (g.deviceCode.includes('FTGT') || g.key.includes('W406')) {
            componentFaults.set(g.key, { enabled: true, faultAlarmFlag: 1, healthState: 3, delaySeconds: 0, durationSeconds: 0, score: 28.0 });
          }
        });
        toast('已注入: 炉尾气处理引风机过载报警 (FTGT W406: healthState=3, faultAlarmFlag=1)');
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
      groupKey: extra.groupKey || null,
      groupKeys: extra.groupKeys || null,
      healthState: Number($('algorithmHealth')?.value || 0),
      faultAlarmFlag: Number($('algorithmFault')?.value || 0),
      jxScore: Number($('jxScoreRange')?.value || 94.5),
      gyScore: Number($('gyScoreRange')?.value || 91.0),
      scenario: currentScenario,
      addNoise: !!$('algoAddNoise')?.checked,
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

  function updateCategoryPushButtons(activeMode) {
    const jxBtn = $('pushJxBtn');
    const gyBtn = $('pushGyBtn');
    const devBtn = $('pushDeviceBtn');
    const selBtn = $('pushSelectedBtn');
    if (jxBtn) jxBtn.classList.toggle('active', activeMode === 'jx');
    if (gyBtn) gyBtn.classList.toggle('active', activeMode === 'gy');
    if (devBtn) devBtn.classList.toggle('active', activeMode === 'device');
    if (selBtn) selBtn.classList.toggle('active', activeMode === 'selected');
  }

  function updateMatrixFilterPills() {
    document.querySelectorAll('[data-algo-filter]').forEach(b => {
      b.classList.toggle('active', b.dataset.algoFilter === matrixFilter);
    });
    const devFilter = $('algoDeviceFilter');
    if (devFilter) {
      if (['FEED', 'FILT', 'FTGT', 'CAS', 'NPCS'].includes(matrixFilter)) {
        devFilter.value = matrixFilter;
      } else if (matrixFilter === 'all') {
        devFilter.value = 'all';
      }
    }
    if (matrixFilter === 'mechanical') {
      updateCategoryPushButtons('jx');
    } else if (matrixFilter === 'process') {
      updateCategoryPushButtons('gy');
    } else if (['FEED', 'FILT', 'FTGT', 'CAS', 'NPCS'].includes(matrixFilter)) {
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
      content.innerHTML = '<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:180px;">点击“⚡ 推送所选”或“🔍 预览工业报文”，在此实时查看符合主系统 18880 最新契约的统一 JSON 报文与确认回执。</pre>';
      if (meta) meta.textContent = '等待推送';
      return;
    }

    if (activeInspectorTab === 'receipt') {
      if (meta) meta.textContent = `已向 Broker 确认推送 ${lastReceipt.totalGroups} 组部件算法 · ${new Date(lastReceipt.ts / 1000).toLocaleTimeString()}`;
      const sysNames = {
        FEED: '供料系统 (FEED)',
        FILT: '过滤系统 (FILT)',
        FTGT: '炉尾气处理系统 (FTGT)',
        CAS: '压空系统 (CAS)',
        NPCS: '负压控制系统 (NPCS)'
      };
      const devSet = new Set();
      if (lastReceipt.packets) {
        for (const p of lastReceipt.packets) {
          if (Array.isArray(p.payload)) {
            for (const d of p.payload) {
              if (d && d.deviceCode) devSet.add(d.deviceCode);
            }
          }
        }
      }
      const coveredText = devSet.size
        ? Array.from(devSet).map(c => sysNames[c] || c).join(' · ')
        : (lastReceipt.devicesCount ? `覆盖 ${lastReceipt.devicesCount} 个系统` : '设备级推送');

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
          <div><strong>覆盖设备系统:</strong> ${escapeHtml(coveredText)}</div>
          <div><strong>状态响应断言:</strong> <span class="badge success">${lastReceipt.status}</span> · 报文负载量 ${lastReceipt.totalGroups} 组部件</div>
        </div>
      `;
    } else if (activeInspectorTab === 'jx') {
      const packet = lastReceipt.packets?.find(p => p.topic.includes('/jx/'));
      if (packet) {
        content.innerHTML = `<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:220px;">${escapeHtml(JSON.stringify(packet, null, 2))}</pre>`;
      } else {
        content.innerHTML = `<div style="padding:20px; text-align:center; color:var(--text-muted); font-size:12px; background:var(--surface); border:1px dashed var(--border); border-radius:var(--radius-sm);">
          本次仅推送了【工艺算法 (${lastReceipt.processGroups || 0} 组)】，当前无机械算法报文。
          <div style="margin-top:8px;"><button type="button" class="ghost-btn sm" id="switchTabGyBtn">👉 点击切换查看工艺算法报文</button></div>
        </div>`;
        const btn = $('switchTabGyBtn');
        if (btn) btn.onclick = () => switchInspectorTab('gy');
      }
    } else if (activeInspectorTab === 'gy') {
      const packet = lastReceipt.packets?.find(p => p.topic.includes('/gy/'));
      if (packet) {
        content.innerHTML = `<pre id="algorithmPacket" class="json-pre-box" style="margin:0; max-height:220px;">${escapeHtml(JSON.stringify(packet, null, 2))}</pre>`;
      } else {
        content.innerHTML = `<div style="padding:20px; text-align:center; color:var(--text-muted); font-size:12px; background:var(--surface); border:1px dashed var(--border); border-radius:var(--radius-sm);">
          本次仅推送了【机械算法 (${lastReceipt.mechanicalGroups || 0} 组)】，当前无工艺算法报文。
          <div style="margin-top:8px;"><button type="button" class="ghost-btn sm" id="switchTabJxBtn">👉 点击切换查看机械算法报文</button></div>
        </div>`;
        const btn = $('switchTabJxBtn');
        if (btn) btn.onclick = () => switchInspectorTab('jx');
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
      desc = `机械算法 (${pushedKeys.length}组)`;
    } else if (params.mode === 'gy') {
      pushedKeys = catalog.groups.filter(g => g.sourceType === 'plc' || g.algorithmCode.includes('PROCESS')).map(g => g.key);
      desc = `工艺算法 (${pushedKeys.length}组)`;
    } else if (params.mode === 'all') {
      pushedKeys = catalog.groups.map(g => g.key);
      desc = `全厂全部设备 (${pushedKeys.length}组)`;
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

    // 更新矩阵上方的最近推送摘要徽标
    const badge = $('algoPushedSummaryBadge');
    if (badge) {
      badge.style.display = 'inline-flex';
      badge.className = 'badge-tag success mono';
      badge.textContent = `● 已推送: ${desc} · ${new Date().toLocaleTimeString()}`;
    }

    renderMatrix();
    renderInspector();

    if (params.mode === 'jx') {
      toast(`⚡ 成功向平台发布 ${pushedKeys.length} 组机械算法结果！已切换至机械报文与矩阵筛选`);
    } else if (params.mode === 'gy') {
      toast(`⚡ 成功向平台发布 ${pushedKeys.length} 组工艺算法结果！已切换至工艺报文与矩阵筛选`);
    } else if (params.mode === 'all') {
      toast(`⚡ 成功向平台发布全厂全部设备 ${pushedKeys.length} 组算法结果！`);
    } else if (params.mode === 'device') {
      toast(`⚡ 成功发布系统 [${params.deviceCode}] 下的 ${receipt.totalGroups} 组算法结果！`);
    } else if (params.mode === 'selected') {
      toast(`⚡ 成功发布自定义勾选的 ${pushedKeys.length} 组算法结果！`);
    } else if (params.mode === 'single') {
      toast(`⚡ 成功发布单组算法 [${params.groupKey}] 结果！`);
    } else {
      toast(`⚡ 成功发布 ${receipt.totalGroups} 组算法结果！`);
    }
  }

  $('pushJxBtn').onclick = () => action(async () => {
    updateCategoryPushButtons('jx');
    switchInspectorTab('jx');
    matrixFilter = 'mechanical';
    updateMatrixFilterPills();
    renderMatrix();
    await pushAlgorithms({ mode: 'jx' });
  }, $('pushJxBtn'));

  $('pushGyBtn').onclick = () => action(async () => {
    updateCategoryPushButtons('gy');
    switchInspectorTab('gy');
    matrixFilter = 'process';
    updateMatrixFilterPills();
    renderMatrix();
    await pushAlgorithms({ mode: 'gy' });
  }, $('pushGyBtn'));

  const pushDevBtn = $('pushDeviceBtn');
  if (pushDevBtn) {
    pushDevBtn.onclick = () => action(async () => {
      const dev = $('algoDeviceFilter').value;
      if (dev !== 'all') {
        matrixFilter = dev;
      } else {
        matrixFilter = 'all';
      }
      updateMatrixFilterPills();
      renderMatrix();
      await pushAlgorithms(dev === 'all' ? { mode: 'all' } : { mode: 'device', deviceCode: dev });
      updateCategoryPushButtons('device');
    }, pushDevBtn);
  }

  const pushSelBtn = $('pushSelectedBtn');
  if (pushSelBtn) {
    pushSelBtn.onclick = () => action(async () => {
      if (!selectedKeys.size) return;
      const keys = Array.from(selectedKeys);
      await pushAlgorithms({ mode: 'selected', groupKeys: keys });
      updateCategoryPushButtons('selected');
    }, pushSelBtn);
  }

  $('previewAllBtn').onclick = () => action(async () => {
    updateCategoryPushButtons(null);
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
      addNoise: !!$('algoAddNoise')?.checked,
      faults: getFaultsPayload()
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
  // 部件算法故障注入设置面板 (Fault Injection Modal)
  // ==========================================
  function setDialogHealthState(h) {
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
    // 联动设置故障标记
    if (val >= 2) {
      setDialogFaultFlag(1);
    } else if (val === 0) {
      setDialogFaultFlag(0);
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
    setDialogFaultFlag(existing ? (existing.faultAlarmFlag ?? 1) : 1);
    setDialogHealthState(existing ? (existing.healthState ?? 3) : 3);
    $('faultDelayInput').value = existing ? String(existing.delaySeconds ?? 0) : '0';
    $('faultDurationInput').value = existing ? String(existing.durationSeconds ?? 0) : '0';
    setDialogScore(existing ? (existing.score ?? (isPlc ? 52.0 : 28.0)) : (isPlc ? 52.0 : 28.0));

    $('faultDialog').showModal();
  }

  $('closeFaultDialog').onclick = () => $('faultDialog').close();
  $('cancelFaultDialog').onclick = () => $('faultDialog').close();
  $('faultDialog').onclick = (e) => {
    // 点击遮罩外部关闭
    const rect = $('faultDialog').getBoundingClientRect();
    const isInDialog = (rect.top <= e.clientY && e.clientY <= rect.top + rect.height
      && rect.left <= e.clientX && e.clientX <= rect.left + rect.width);
    if (!isInDialog) {
      $('faultDialog').close();
    }
  };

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
  // TAB 3: SSE 实时核验 (深度对齐 wd-process 18880 最新三大流接口)
  // ==========================================
  let selectedSseChannel = 'points'; // 'points', 'features', 'overview'
  let allComponents = [];
  let lastSseFrame = null;
  let pointTrends = new Map();

  async function loadComponents() {
    if (allComponents.length) return allComponents;
    try {
      const res = await fetch('/baseline_assets.json');
      if (res.ok) {
        const data = await res.json();
        allComponents = data.components || [];
        renderComponentOptions();
      }
    } catch (e) {
      console.warn('载入部件基线失败:', e);
    }
    return allComponents;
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
        html += `<optgroup label="${label}">`;
        for (const c of comps) {
          html += `<option value="${c.id}" ${first ? 'selected' : ''}>[${c.deviceCode}] ${escapeHtml(c.name || c.code)} (${c.code}, ID:${c.id})</option>`;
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
    const ovCont = $('sseOverviewContainer');

    if (channel === 'points') {
      if (badge) badge.textContent = 'GET /api/v1/stream/points';
      if (hint) hint.textContent = '测点原始流：持续接收高频振动板卡 (10kHz/200kHz) 原始波形 (RAW_DATA) 与 PLC 实时点值 (POINT_VALUES)';
      if (compBlock) compBlock.style.opacity = '1';
      if (srcBlock) srcBlock.style.opacity = '1';
      if (idsBlock) idsBlock.style.opacity = '1';
      if ($('sseComponent')) $('sseComponent').disabled = false;
      if ($('sseSourceType')) $('sseSourceType').disabled = false;
      if ($('sseIds')) $('sseIds').disabled = false;
      if (waveCont) waveCont.hidden = false;
      if (ovCont) ovCont.hidden = true;
      if ($('waveChannelLabel')) $('waveChannelLabel').textContent = '波形通道 (RAW_DATA)';
      if ($('trendChannelLabel')) $('trendChannelLabel').textContent = '点值通道 (POINT_VALUES)';
    } else if (channel === 'features') {
      if (badge) badge.textContent = 'GET /api/v1/stream/features';
      if (hint) hint.textContent = '算法特征流：持续接收各部件计算后特征均方根、峰值、偏度、指标值与报警等级 (FEATURE_VALUES)';
      if (compBlock) compBlock.style.opacity = '1';
      if (srcBlock) srcBlock.style.opacity = '1';
      if (idsBlock) idsBlock.style.opacity = '1';
      if ($('sseComponent')) $('sseComponent').disabled = false;
      if ($('sseSourceType')) $('sseSourceType').disabled = false;
      if ($('sseIds')) $('sseIds').disabled = false;
      if (waveCont) waveCont.hidden = false;
      if (ovCont) ovCont.hidden = true;
      if ($('waveChannelLabel')) $('waveChannelLabel').textContent = '特征统计曲线';
      if ($('trendChannelLabel')) $('trendChannelLabel').textContent = '特征时序趋势 (FEATURE_VALUES)';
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
    plot('receivedWave', []);
    plot('featureWave', []);
  }

  $('clearSse').onclick = clearReception;
  $('stopSse').onclick = disconnectSse;

  if ($('copySseFrameBtn')) {
    $('copySseFrameBtn').onclick = () => {
      if (lastSseFrame) {
        navigator.clipboard.writeText(JSON.stringify(lastSseFrame, null, 2));
        toast('已复制 SSE 事件帧 JSON 至剪贴板');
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
      const ids = idsVal ? idsVal.split(',').map(s => Number(s.trim())).filter(n => !isNaN(n) && n > 0) : null;

      const req = {
        platform: platform(),
        clientId: $('sseClient')?.value.trim() || 'fieldlab-' + crypto.randomUUID().slice(0, 8),
        channel,
        componentId: channel !== 'overview' && compVal ? Number(compVal) : null,
        sourceType: channel !== 'overview' && srcVal && srcVal !== 'all' ? srcVal : null,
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
    if ($('sseFrameTypeBadge')) $('sseFrameTypeBadge').textContent = name || parsed.event || parsed.type || 'DATA';
    if ($('sseFrameBox')) $('sseFrameBox').textContent = JSON.stringify(parsed, null, 2);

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
        const currVal = pointSel.value;
        const exists = payload.points.some(p => String(p.id) === currVal);
        if (!exists) {
          pointSel.innerHTML = payload.points.map(p => `<option value="${p.id}">测点 #${p.id} (${p.values.length} 点波形)</option>`).join('');
        }
        renderRaw();
      }
    } else if (event === 'POINT_VALUES') {
      const items = payload.items || [];
      frameCounts.POINT_VALUES = (frameCounts.POINT_VALUES || 0) + items.length;
      $('featureFrames').textContent = (frameCounts.POINT_VALUES || 0) + (frameCounts.FEATURE_VALUES || 0);
      for (const item of items) {
        const key = String(item.id);
        const trend = pointTrends.get(key) || [];
        trend.push({ ts: item.ts, value: item.value });
        pointTrends.set(key, trend.slice(-60));
      }
      const featSel = $('receivedFeature');
      if (items.length && (!featSel.value || !items.some(i => String(i.id) === featSel.value))) {
        featSel.innerHTML = items.map(i => `<option value="${i.id}">测点 #${i.id} (当前值: ${i.value.toFixed(2)})</option>`).join('');
      }
      renderPointTrend();
    } else if (event === 'FEATURE_VALUES') {
      const items = payload.items || [];
      frameCounts.FEATURE_VALUES = (frameCounts.FEATURE_VALUES || 0) + items.length;
      $('featureFrames').textContent = (frameCounts.POINT_VALUES || 0) + (frameCounts.FEATURE_VALUES || 0);
      for (const item of items) {
        const key = String(item.id);
        const trend = featureTrends.get(key) || [];
        trend.push({ ts: item.ts, value: item.value });
        featureTrends.set(key, trend.slice(-60));
      }
      const featSel = $('receivedFeature');
      if (items.length && (!featSel.value || !items.some(i => String(i.id) === featSel.value))) {
        featSel.innerHTML = items.map(i => `<option value="${i.id}">特征 #${i.id} (${i.sourceType || 'daq'}, 值: ${i.value != null ? i.value.toFixed(2) : '—'})</option>`).join('');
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
        $('ovCollection').textContent = `${((s.collection.rate || 0) / 1000).toFixed(0)}k Sps · ${s.collection.pointCount || 560} 测点`;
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
  loadComponents();
  setInterval(() => {
    if (currentView === 'algorithmPage') syncRuntimeLoop();
  }, 1500);
})();
