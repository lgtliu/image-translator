/**
 * 图片翻译网站的前端交互脚本（原生 JavaScript，无框架依赖）。
 *
 * 职责划分：
 *   1. 页面加载时向 /api/config 拉取配置，动态生成语言下拉框和引擎徽标；
 *   2. 单一状态机（方案 3.8 / S13）驱动全部交互，杜绝「旧结果残留」类问题：
 *      State = IDLE → READY → RUNNING → DONE / EMPTY / ERROR；
 *   3. 组装 FormData 翻译：同步模式走 /api/translate，任务模式（jobs.enabled）
 *      走 POST /api/jobs + 轮询进度 + 可取消（P1-06）；
 *   4. 把结果 Data URL 转成 Blob 触发下载，文件名「原图名-目标语言.ext」（S12）。
 *
 * 状态含义：
 *   IDLE   未选择文件；
 *   READY  已选文件待翻译（或旧结果已失效）；
 *   RUNNING 翻译进行中（禁翻译、可取消）；
 *   DONE   有结果可下载；
 *   EMPTY  图片中没有识别到文字（禁下载，P1-04）；
 *   ERROR  本次尝试失败（保留文件可重试）。
 *
 * 整个脚本包在立即执行函数（IIFE）中，避免变量泄漏到全局命名空间。
 */
(function () {
    'use strict';

    /** 按 id 获取 DOM 元素的简写。 */
    const $ = (id) => document.getElementById(id);

    /** 状态机全部合法取值。 */
    const State = Object.freeze({
        IDLE: 'IDLE', READY: 'READY', RUNNING: 'RUNNING',
        DONE: 'DONE', EMPTY: 'EMPTY', ERROR: 'ERROR'
    });

    /**
     * 状态机迁移表：key = 当前状态，value = 允许迁移到的状态集合。
     * 所有 UI 变化必须先经 transition() 检查，防止非法路径（如 IDLE 直接 DONE）。
     */
    const TRANSITIONS = {
        IDLE:    [State.READY],
        READY:   [State.RUNNING, State.IDLE],
        RUNNING: [State.DONE, State.EMPTY, State.ERROR, State.IDLE],
        DONE:    [State.READY, State.RUNNING, State.IDLE],
        EMPTY:   [State.READY, State.RUNNING, State.IDLE],
        ERROR:   [State.READY, State.RUNNING, State.IDLE]
    };

    /**
     * 页面级共享状态。
     *   phase    —— 状态机当前状态；
     *   file     —— 当前选中的图片文件；
     *   result   —— 最近一次翻译响应（同步）或任务结果（任务模式）；
     *   jobId    —— 任务模式的任务 id（同步模式为 null）;
     *   pollTimer—— 轮询定时器句柄。
     */
    const state = {
        config: null, phase: State.IDLE,
        file: null, result: null,
        jobId: null, pollTimer: null,
        edit: null
    };

    /** 集中缓存所有需要操作的 DOM 节点，避免反复 querySelector。 */
    const els = {
        dropZone: $('dropZone'), fileInput: $('fileInput'),
        fileInfo: $('fileInfo'), fileName: $('fileName'), clearFile: $('clearFile'),
        sourceLang: $('sourceLang'), targetLang: $('targetLang'),
        translateBtn: $('translateBtn'), btnText: $('btnText'),
        progressBar: $('progressBar'), progressFill: $('progressFill'),
        cancelBtn: $('cancelBtn'),
        status: $('status'), engineNote: $('engineNote'),
        originalBox: $('originalBox'), resultBox: $('resultBox'),
        downloadBtn: $('downloadBtn'),
        textsSection: $('textsSection'), textList: $('textList'), lineCount: $('lineCount'),
        editorSection: $('editorSection'), editorList: $('editorList'),
        editorCount: $('editorCount'), applyEditBtn: $('applyEditBtn'),
        engineBadge: $('engineBadge'), engineText: $('engineText')
    };

    /** 阶段名 → 用户可读文案（任务模式进度展示）。 */
    const STAGE_LABELS = {
        DECODE: '解码图片', LAYOUT: '识别图片文字', TRANSLATE: '翻译文本',
        INPAINT: '擦除原文', RENDER: '排版绘制', ENCODE: '生成结果'
    };

    // DOM 就绪后再拉取配置，确保上面的节点都已存在
    document.addEventListener('DOMContentLoaded', loadConfig);

    // ---------- 状态机 ----------

    /**
     * 状态迁移的唯一入口：非法迁移直接拒绝并告警，合法迁移后刷新 UI。
     *
     * @param to 目标状态
     * @return 是否迁移成功
     */
    function transition(to) {
        const allowed = TRANSITIONS[state.phase] || [];
        if (!allowed.includes(to)) {
            console.warn('非法状态迁移：' + state.phase + ' → ' + to);
            return false;
        }
        state.phase = to;
        apply();
        return true;
    }

    /**
     * 按当前状态刷新所有控件，是 UI 的唯一真相来源。
     * 任何按钮/提示的显隐都由这里统一决定，避免多处代码各改各的。
     */
    function apply() {
        const p = state.phase;
        const hasFile = !!state.file;
        const busy = p === State.RUNNING;

        // 翻译按钮：IDLE/无文件时禁用，运行中禁用，其余（READY/DONE/EMPTY/ERROR 有文件）可用
        els.translateBtn.disabled = busy || !hasFile;
        els.btnText.textContent = busy ? '任务进行中…' : '开始翻译';

        // 进度条与取消按钮：仅运行中显示
        els.progressBar.classList.toggle('hidden', !busy);
        els.cancelBtn.classList.toggle('hidden', !busy);

        // 下载按钮：仅 DONE 且有结果时可用（EMPTY/ERROR 一律禁用，P1-03/P1-04）
        els.downloadBtn.disabled = !(p === State.DONE && state.result);
    }

    /**
     * 旧结果失效（P1-03：切换语言后旧结果不可再下载）。
     * 有结果的状态统一退回 READY，清空结果区。
     */
    function invalidate() {
        if (state.phase === State.RUNNING || state.phase === State.IDLE) {
            return;   // 运行中不存在「旧结果」，IDLE 本就无结果
        }
        resetResult();
        transition(State.READY);
    }

    /**
     * 拒绝新文件时连旧文件一并清空（P1-02：拒绝后不得残留旧文件与旧结果）。
     */
    function reject(message) {
        resetAll();
        showStatus(message, 'error');
    }

    /** 移除文件 / 全面重置（P1-05）：状态、预览、结果、提示一次清干净。 */
    function resetAll() {
        stopPolling();
        state.file = null;
        state.result = null;
        state.jobId = null;
        els.fileInput.value = '';
        els.fileInfo.classList.add('hidden');
        els.originalBox.innerHTML = '<p class="placeholder">尚未上传图片</p>';
        resetResult();
        els.engineNote.classList.add('hidden');
        hideStatus();
        transition(State.IDLE);
    }

    // ---------- 配置加载 ----------

    /**
     * 从后端拉取配置并初始化页面控件。
     *
     * 关键点：源语言列表来自 /api/config 而不是写死在 HTML 里；
     * jobsEnabled 决定翻译走任务模式还是同步模式。
     */
    async function loadConfig() {
        try {
            const res = await fetch('/api/config');
            if (!res.ok) throw new Error('配置接口返回 ' + res.status);
            const config = await res.json();
            state.config = config;

            // 源语言：由后端动态生成，第一项是「自动检测」，这里显式选中它作为默认
            els.sourceLang.innerHTML = '';
            (config.sourceLanguages || []).forEach(lang => {
                els.sourceLang.appendChild(option(lang.code, lang.label));
            });
            // 兜底：若后端没返回任何语言，至少提供「自动检测 + 英文」，避免空下拉框
            if (!els.sourceLang.options.length) {
                els.sourceLang.appendChild(option('auto', '自动检测'));
                els.sourceLang.appendChild(option('eng', 'English（英文）'));
            }
            els.sourceLang.value = 'auto';

            // 目标语言：固定列表，默认选中简体中文
            els.targetLang.innerHTML = '';
            (config.targetLanguages || []).forEach(lang => {
                els.targetLang.appendChild(option(lang.code, lang.label));
            });
            els.targetLang.value = 'zh-CN';

            // 引擎徽标：未配置模型时加 demo 样式（变橙色）以示提醒
            els.engineText.textContent = config.translationEngine || '未知引擎';
            els.engineBadge.classList.toggle('demo', !config.translationConfigured);
        } catch (e) {
            // 后端未启动时给出明确指引，而不是让页面静默空白
            showStatus('无法加载服务配置，请确认后端已启动：' + e.message, 'error');
            els.engineText.textContent = '服务不可用';
        }
    }

    /**
     * 创建一个 <option> 元素。
     */
    function option(value, label) {
        const el = document.createElement('option');
        el.value = value;
        el.textContent = label;
        return el;
    }

    // ---------- 文件选择 / 拖放 ----------

    // 点击上传区域等价于点击隐藏的 file input
    els.dropZone.addEventListener('click', () => els.fileInput.click());
    // 键盘可访问性：聚焦后按 Enter 或空格也能触发选择
    els.dropZone.addEventListener('keydown', (e) => {
        if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); els.fileInput.click(); }
    });
    els.fileInput.addEventListener('change', (e) => {
        if (e.target.files && e.target.files[0]) setFile(e.target.files[0]);
    });

    // dragenter/dragover 必须 preventDefault，否则浏览器会直接打开文件而不是触发 drop
    ['dragenter', 'dragover'].forEach(type => els.dropZone.addEventListener(type, (e) => {
        e.preventDefault(); els.dropZone.classList.add('dragover');
    }));
    ['dragleave', 'drop'].forEach(type => els.dropZone.addEventListener(type, (e) => {
        e.preventDefault(); els.dropZone.classList.remove('dragover');
    }));
    els.dropZone.addEventListener('drop', (e) => {
        const file = e.dataTransfer && e.dataTransfer.files[0];
        if (file) setFile(file);
    });

    // 移除已选文件：状态机统一重置（P1-05）
    els.clearFile.addEventListener('click', resetAll);

    // 语言切换：旧结果立即失效（P1-03）
    els.sourceLang.addEventListener('change', invalidate);
    els.targetLang.addEventListener('change', invalidate);

    /**
     * 接收用户选中的文件，做前端校验并生成原图预览。
     *
     * 校验的类型/大小必须与后端 application.properties 中的 multipart 限制保持一致。
     * 校验失败走 reject()：连旧文件一起清空并提示（P1-02）。
     */
    function setFile(file) {
        if (!file.type.startsWith('image/')) {
            reject('请选择图片文件（PNG / JPG / BMP / WebP）');
            return;
        }
        if (file.size > 10 * 1024 * 1024) {
            reject('图片超过 10MB，请压缩后再上传');
            return;
        }
        state.file = file;
        els.fileName.textContent = file.name + ' (' + formatSize(file.size) + ')';
        els.fileInfo.classList.remove('hidden');

        // 用 URL.createObjectURL 生成本地预览地址，不经过网络、不占用后端资源
        els.originalBox.innerHTML = '';
        const img = document.createElement('img');
        img.src = URL.createObjectURL(file);
        img.alt = '原图预览';
        els.originalBox.appendChild(img);

        // 换了新图 => 上一次的结果作废，无论此前处于什么状态统一进入 READY
        resetResult();
        els.engineNote.classList.add('hidden');
        hideStatus();
        transition(State.READY);
    }

    /** 清空结果区（译文图片、明细列表、引擎提示），回到初始占位状态。 */
    function resetResult() {
        state.result = null;
        state.jobId = null;
        state.edit = null;
        els.resultBox.innerHTML = '<p class="placeholder">翻译后显示在这里</p>';
        els.downloadBtn.disabled = true;
        els.textsSection.classList.add('hidden');
        els.textList.innerHTML = '';
        els.editorSection.classList.add('hidden');
        els.editorList.innerHTML = '';
        els.engineNote.classList.add('hidden');
        setProgress(0);
    }

    /**
     * 把字节数格式化成易读的大小字符串。
     */
    function formatSize(bytes) {
        return bytes > 1024 * 1024
            ? (bytes / 1024 / 1024).toFixed(1) + ' MB'
            : Math.max(1, Math.round(bytes / 1024)) + ' KB';
    }

    // ---------- 翻译 ----------

    els.translateBtn.addEventListener('click', translate);
    els.cancelBtn.addEventListener('click', cancelJob);

    /** 翻译入口：按配置选择任务模式（/api/jobs）或同步模式（/api/translate）。 */
    async function translate() {
        if (!state.file || state.phase === State.RUNNING) return;
        transition(State.RUNNING);
        showStatus('正在识别图片文字，请稍候…', 'info');
        if (state.config && state.config.jobsEnabled) {
            await startJob();
        } else {
            await translateSync();
        }
    }

    /** 组装公共的 multipart 表单。 */
    function buildForm() {
        const form = new FormData();
        form.append('image', state.file);
        form.append('sourceLang', els.sourceLang.value);
        form.append('targetLang', els.targetLang.value);
        return form;
    }

    /** 同步模式：一次 POST 拿全部结果。 */
    async function translateSync() {
        try {
            // 注意：fetch 上传 FormData 时不要手动设置 Content-Type，
            // 浏览器会自动补上带 boundary 的 multipart/form-data 头
            const res = await safeFetch('/api/translate', { method: 'POST', body: buildForm() });
            const data = await res.json();
            if (!res.ok) throw friendlyError(data, res.status);
            finishSuccess(data);
        } catch (e) {
            transition(State.ERROR);
            showStatus('翻译失败：' + e.message, 'error');
        }
    }

    /**
     * 任务模式（P1-06）：POST /api/jobs 提交，然后每秒轮询进度；
     * 运行期间可点「取消任务」，完成后拉取完整结果渲染。
     */
    async function startJob() {
        setProgress(2);
        try {
            const res = await safeFetch('/api/jobs', { method: 'POST', body: buildForm() });
            const data = await res.json();
            if (!res.ok) throw friendlyError(data, res.status);
            state.jobId = data.jobId;
            showStatus('任务已提交，正在排队处理…', 'info');
            state.pollTimer = setInterval(pollJob, 1000);
        } catch (e) {
            transition(State.ERROR);
            showStatus('提交任务失败：' + e.message, 'error');
        }
    }

    /** 轮询一次任务状态；终态时停止轮询并渲染结果。 */
    async function pollJob() {
        if (!state.jobId) return;
        try {
            const res = await safeFetch('/api/jobs/' + state.jobId);
            const data = await res.json();
            if (!res.ok) throw friendlyError(data, res.status);

            setProgress(data.progress || 0);
            const label = STAGE_LABELS[data.stage] || data.stage;
            showStatus('正在处理：' + label + '（' + (data.progress || 0) + '%）', 'info');

            if (data.status === 'DONE') {
                stopPolling();
                const r = await safeFetch('/api/jobs/' + state.jobId + '/result');
                const result = await r.json();
                if (!r.ok) throw friendlyError(result, r.status);
                finishSuccess(result);
            } else if (data.status === 'FAILED') {
                stopPolling();
                transition(State.ERROR);
                showStatus('翻译失败：' + (data.error || '服务异常，请稍后重试'), 'error');
            } else if (data.status === 'CANCELLED') {
                stopPolling();
                transition(State.ERROR);
                showStatus('任务已取消', 'error');
            }
        } catch (e) {
            stopPolling();
            transition(State.ERROR);
            showStatus('查询任务状态失败：' + e.message, 'error');
        }
    }

    /** 取消当前任务（DELETE /api/jobs/{id}），界面回到 ERROR 前的 READY。 */
    async function cancelJob() {
        if (!state.jobId) return;
        els.cancelBtn.disabled = true;
        try {
            await safeFetch('/api/jobs/' + state.jobId, { method: 'DELETE' });
            stopPolling();
            transition(State.READY);
            showStatus('已请求取消任务', 'info');
        } catch (e) {
            showStatus('取消失败：' + e.message, 'error');
        } finally {
            els.cancelBtn.disabled = false;
        }
    }

    /** 停止轮询定时器。 */
    function stopPolling() {
        if (state.pollTimer) {
            clearInterval(state.pollTimer);
            state.pollTimer = null;
        }
    }

    /** 设置进度条百分比。 */
    function setProgress(percent) {
        els.progressFill.style.width = Math.max(0, Math.min(100, percent)) + '%';
    }

    /**
     * 带中文网络错误提示的 fetch 包装（P2-05：不再直接显示英文 Failed to fetch）。
     * 浏览器把断网/拒绝连接统一报成 TypeError: Failed to fetch，这里转成中文。
     */
    async function safeFetch(url, opts) {
        try {
            return await fetch(url, opts);
        } catch (err) {
            throw new Error('网络连接失败，请确认服务已启动后重试');
        }
    }

    /**
     * 把后端错误响应转成友好中文（P2-05）。
     */
    function friendlyError(data, status) {
        return new Error(
            (data && data.error) ? data.error : '请求失败（HTTP ' + status + '）');
    }

    /**
     * 成功收尾（同步与任务模式共用）：渲染图片、明细、复核告警。
     *
     * 状态分流（P1-04）：0 行 → EMPTY（禁下载、不提示成功）；有行 → DONE。
     */
    function finishSuccess(data) {
        state.result = data;
        state.jobId = null;
        setProgress(100);

        const lines = data.lines || [];
        // 后端返回的是 Data URL，直接赋给 img.src 即可显示
        els.resultBox.innerHTML = '';
        const img = document.createElement('img');
        img.src = data.image;
        img.alt = '翻译结果';
        els.resultBox.appendChild(img);
        renderLines(lines);
        // 可编辑会话：底图 + 文本块；后端未产出块时（如全是同语种行）隐藏编辑区
        renderEditor(data.edit);

        // 检测语言提示
        const detected = data.detectedLanguage ? '（自动检测源语言：' + data.detectedLanguage + '）' : '';

        // 擦除复核告警 / 降级提示：进结果区上方的说明条（方案 3.2 / 3.9）
        const warnings = data.warnings || [];
        if (warnings.length > 0) {
            els.engineNote.textContent = warnings.join('；');
            els.engineNote.classList.remove('hidden');
        } else if (data.message && data.message !== '翻译完成') {
            els.engineNote.textContent = data.message;
            els.engineNote.classList.remove('hidden');
        } else {
            els.engineNote.classList.add('hidden');
        }

        if (lines.length === 0) {
            // 空图：不允许出现「翻译完成」，也不允许下载（P1-04）
            transition(State.EMPTY);
            showStatus('未识别到文字，请尝试更清晰的图片或调整语言设置', 'error');
            return;
        }
        transition(State.DONE);
        showStatus('翻译完成' + detected + '，共处理 ' + lines.length + ' 行文字'
            + (warnings.length ? '，' + warnings.length + ' 处需复核' : ''), 'success');
    }

    /**
     * 把逐行翻译明细渲染成列表。
     *
     * 使用 textContent 而不是 innerHTML 写入文本，防止识别结果中若含
     * 类似 HTML 标签的内容被当作标记执行（XSS 防护）。
     */
    function renderLines(lines) {
        els.textList.innerHTML = '';
        els.lineCount.textContent = '(' + lines.length + ' 行)';
        lines.forEach((line) => {
            const item = document.createElement('div');
            item.className = 'text-item';

            const original = document.createElement('div');
            original.className = 'text-original';
            original.textContent = line.original;

            const arrow = document.createElement('div');
            arrow.className = 'text-arrow';
            arrow.textContent = '→';

            const translated = document.createElement('div');
            translated.className = 'text-translated';
            translated.textContent = line.translated;

            item.append(original, arrow, translated);
            els.textList.appendChild(item);
        });
        // 没有识别到任何文字时整个明细区隐藏
        els.textsSection.classList.toggle('hidden', lines.length === 0);
    }

    // ---------- 译文编辑 ----------

    /**
     * 渲染译文编辑面板。
     *
     * 每块一行：原文（只读对照）+ 可改的译文 textarea + 字号 + 显示勾选。
     * 块 id 存在 data-block-id 上，提交补丁时据此回指；坐标不动——
     * 改坐标会让文字跑到别人的框里，属于另一件事。
     */
    function renderEditor(edit) {
        state.edit = edit || null;
        els.editorList.innerHTML = '';
        if (!edit || !edit.blocks || edit.blocks.length === 0) {
            els.editorSection.classList.add('hidden');
            return;
        }
        els.editorCount.textContent = '(' + edit.blocks.length + ' 块)';
        edit.blocks.forEach((block) => {
            const item = document.createElement('div');
            item.className = 'editor-item';
            item.dataset.blockId = block.id;

            const head = document.createElement('div');
            head.className = 'editor-head';
            head.textContent = block.original || '（未识别到原文）';

            const row = document.createElement('div');
            row.className = 'editor-row';

            const text = document.createElement('textarea');
            text.className = 'editor-text';
            text.rows = 2;
            text.value = block.text || '';

            const sizeWrap = document.createElement('label');
            sizeWrap.className = 'editor-size';
            sizeWrap.textContent = '字号';
            const size = document.createElement('input');
            size.type = 'number';
            size.className = 'editor-font';
            size.min = '6';
            size.max = '200';
            size.step = '1';
            size.value = Math.round(block.fontSize || 12);
            sizeWrap.appendChild(size);

            const visWrap = document.createElement('label');
            visWrap.className = 'editor-visible';
            const vis = document.createElement('input');
            vis.type = 'checkbox';
            vis.className = 'editor-check';
            vis.checked = block.visible !== false;
            visWrap.append(vis, document.createTextNode('显示'));

            row.append(text, sizeWrap, visWrap);
            item.append(head, row);
            els.editorList.appendChild(item);
        });
        els.editorSection.classList.remove('hidden');
    }

    /** 收集编辑面板上的全部修改，组装成后端要的补丁数组。 */
    function collectPatches() {
        const patches = [];
        els.editorList.querySelectorAll('.editor-item').forEach((item) => {
            const text = item.querySelector('.editor-text');
            const font = item.querySelector('.editor-font');
            const check = item.querySelector('.editor-check');
            const fontSize = parseFloat(font.value);
            patches.push({
                id: item.dataset.blockId,
                text: text.value,
                fontSize: Number.isFinite(fontSize) ? fontSize : null,
                visible: check.checked
            });
        });
        return patches;
    }

    /**
     * 提交修改并重绘。
     *
     * 服务端在「擦除后的底图」上整体重画，所以每次编辑都是一次干净的重新导出，
     * 不会像在成图上补画那样越描越粗；改回原译文等于撤销。
     */
    els.applyEditBtn.addEventListener('click', async () => {
        if (!state.edit || !state.edit.editId) return;
        els.applyEditBtn.disabled = true;
        try {
            const res = await safeFetch('/api/edits/' + state.edit.editId + '/render', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ blocks: collectPatches() })
            });
            const data = await res.json().catch(() => ({}));
            if (!res.ok) throw friendlyError(data, res.status);

            // 新图替换预览；state.result 同步更新，下载按钮拿到的是编辑后的版本
            state.result = Object.assign({}, state.result, { image: data.image });
            els.resultBox.innerHTML = '';
            const img = document.createElement('img');
            img.src = data.image;
            img.alt = '翻译结果（已编辑）';
            els.resultBox.appendChild(img);

            // 用服务端回写的实际字号刷新表单：超出框容量时字号会自动降下来
            renderEditor(Object.assign({}, state.edit, { blocks: data.blocks }));
            showStatus('已按修改重新生成，共 ' + (data.blocks || []).length + ' 块', 'success');
        } catch (e) {
            showStatus('重新生成失败：' + e.message, 'error');
        } finally {
            els.applyEditBtn.disabled = false;
        }
    });

    // ---------- 下载 ----------

    /**
     * 下载翻译结果图片（S12：文件名 = 原图名-目标语言.ext）。
     *
     * 任务模式直接请求 /download 端点（按原图格式编码）；
     * 同步模式把 Data URL 转成 Blob（PNG），文件名本地拼装。
     */
    els.downloadBtn.addEventListener('click', async () => {
        if (state.phase !== State.DONE || !state.result) return;
        try {
            if (state.config && state.config.jobsEnabled) {
                // 任务模式：走导出接口，格式沿用原图
                const res = await safeFetch('/api/jobs/' + state.jobId + '/download');
                if (!res.ok) {
                    const data = await res.json().catch(() => ({}));
                    throw friendlyError(data, res.status);
                }
                const blob = await res.blob();
                triggerDownload(blob, decodeFilename(res) || defaultName('png'));
            } else {
                // 同步模式：结果固定 PNG
                const blob = await (await fetch(state.result.image)).blob();
                triggerDownload(blob, defaultName('png'));
            }
        } catch (e) {
            showStatus('下载失败：' + e.message, 'error');
        }
    });

    /** 用临时 <a> 触发浏览器下载，1 秒后回收 ObjectURL。 */
    function triggerDownload(blob, filename) {
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = filename;
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
    }

    /** 本地拼装默认文件名：原图去扩展名-目标语言.ext。 */
    function defaultName(ext) {
        const lang = els.targetLang.value;
        const base = state.file ? state.file.name.replace(/\.[^.]+$/, '') : 'translated';
        return (base + '-' + lang + '.' + ext).replace(/[\\/:*?"<>|]/g, '_');
    }

    /** 从 Content-Disposition 解析 filename*（RFC 5987），失败返回空串。 */
    function decodeFilename(res) {
        const header = res.headers.get('Content-Disposition') || '';
        const utf8 = header.match(/filename\*=UTF-8''([^;]+)/i);
        if (utf8) {
            try { return decodeURIComponent(utf8[1]); } catch (e) { /* 忽略，走兜底 */ }
        }
        const plain = header.match(/filename="?([^";]+)"?/i);
        return plain ? plain[1] : '';
    }

    /**
     * 显示状态提示条。
     *
     * @param text 提示文字
     * @param type 类型：error（红）/ success（绿）/ 其他（蓝）
     */
    function showStatus(text, type) {
        els.status.textContent = text;
        els.status.className = 'status ' + (type === 'error' ? 'error' : type === 'success' ? 'success' : '');
        els.status.classList.remove('hidden');
    }

    /** 隐藏状态提示条。 */
    function hideStatus() {
        els.status.classList.add('hidden');
    }
})();
