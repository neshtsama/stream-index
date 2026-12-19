/* streamindex-core.js
- Native Handoff Engine for StreamIndex.
- Synchronized with MainActivity.kt, DownloadService.kt, and multi-download queueing.
 */
(function () {
    'use strict';

    const DOWNLOAD_DIR = 'StreamIndex';
    const MIGRATION_FLAG = 'streamindex_migrated_v3';
    const JOB_KEY = 'streamindex_active_job';
    const LOCK_KEY = 'streamindex_job_lock';
    const PAUSE_KEY = 'streamindex_job_paused';
    const QUEUE_KEY = 'streamindex_download_queue';

    const cfg = {
        lockStaleMs: 10000,
        lockWaitMaxMs: 30000,
        lockSettleMs: 150,
        heartbeatMs: 3000
    };

    let activeRunnerOwnerId = null;
    let queuePromise = null;

    function isNative() {
        return typeof Capacitor !== 'undefined' &&
            typeof Capacitor.isNativePlatform === 'function' &&
            Capacitor.isNativePlatform();
    }

    // Explicitly register DownloadServicePlugin so native events bind properly
    const DownloadServicePlugin = (isNative() && window.Capacitor && window.Capacitor.registerPlugin)
        ? window.Capacitor.registerPlugin('DownloadServicePlugin')
        : (window.Capacitor && window.Capacitor.Plugins && window.Capacitor.Plugins.DownloadServicePlugin);

    if (DownloadServicePlugin && typeof DownloadServicePlugin.addListener === 'function') {
        DownloadServicePlugin.addListener('onProgress', function (data) {
            broadcast('streamindex:native_progress', data);
        });
    }

    /* ---------- Auto-Release Lock On Page Navigation ---------- */
    function releaseMyLock() {
        if (activeRunnerOwnerId) {
            try {
                const l = readJson(LOCK_KEY);
                if (l && l.owner === activeRunnerOwnerId) localStorage.removeItem(LOCK_KEY);
            } catch (e) { }
        }
    }
    window.addEventListener('beforeunload', releaseMyLock);
    window.addEventListener('pagehide', releaseMyLock);

    /* ---------- Global Event Broadcaster ---------- */
    function broadcast(eventName, detail) {
        try { window.dispatchEvent(new CustomEvent(eventName, { detail: detail })); } catch (e) { }
    }

    function extractReferer(headers, fallbackUrl) {
        if (headers && typeof headers === 'object') {
            if (headers.Referer) return headers.Referer;
            if (headers.referer) return headers.referer;
        }
        try { return new URL(unwrapInterceptorUrl(fallbackUrl)).origin + '/'; } catch (e) { return ''; }
    }

    /* ---------- Native Foreground Service Hooks ---------- */
    function startForegroundService(title, fileName, chunkUrls, referer, headers) {
        siTrace('startService', fileName);
        if (DownloadServicePlugin && typeof DownloadServicePlugin.startService === 'function') {
            const wifiOnly = (localStorage.getItem('streamindex_wifi_only') === '1');
            const cleanHeaders = (headers && typeof headers === 'object') ? headers : {};
            DownloadServicePlugin.startService({
                title: title || 'Downloading Video',
                fileName: fileName || '',
                chunkUrls: chunkUrls || [],
                referer: referer || extractReferer(cleanHeaders, ''),
                headersJson: JSON.stringify(cleanHeaders),
                wifiOnly: wifiOnly
            }).catch(err => console.warn('Failed to start DownloadService:', err));
        }
    }

    // Pause: stops the service but keeps the partial file + resume state on disk.
    function stopForegroundService() {
        if (DownloadServicePlugin && typeof DownloadServicePlugin.stopService === 'function') {
            DownloadServicePlugin.stopService().catch(err => console.warn('Failed to stop:', err));
        }
    }

    // Cancel: stops the service and deletes the partial file + resume state natively.
    async function cancelForegroundService(fileName) {
        if (DownloadServicePlugin && typeof DownloadServicePlugin.cancelService === 'function') {
            try { await DownloadServicePlugin.cancelService({ fileName: fileName || '' }); }
            catch (err) { console.warn('Failed to cancel:', err); }
        }
    }

    // Hands a queued item's segment list to the native service so it can start it by itself when
    // the current download finishes (works with the screen off, while the WebView is throttled).
    function enqueueNative(meta, parsed, fileName) {
        if (!DownloadServicePlugin || typeof DownloadServicePlugin.enqueueService !== 'function') return;
        const links = parsed && parsed.links;
        if (!links || links.length === 0) return;
        const cleanHeaders = (meta && meta.headers && typeof meta.headers === 'object') ? meta.headers : {};
        const referer = extractReferer(cleanHeaders, meta.playlistUrl);
        DownloadServicePlugin.enqueueService({
            title: meta.title || 'Video',
            fileName: fileName,
            referer: referer,
            headersJson: JSON.stringify(cleanHeaders),
            chunkUrls: links
        }).then(function () {
            const q = getQueue();
            const item = q.find(function (i) { return i.fileName === fileName; });
            if (item) { item.native = true; saveQueue(q); }
        }).catch(function (err) { console.warn('Native queue failed, JS will start it later:', err); });
    }

    /* ---------- Input Hygiene ---------- */
    function escapeHtml(v) {
        return String(v == null ? '' : v).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    }

    function sanitizeToken(v, fallback) {
        const s = String(v == null ? '' : v).replace(/[^a-z0-9]/gi, '').slice(0, 24);
        return s || fallback || 'Auto';
    }

    function safeLabel(v) {
        const s = String(v == null ? '' : v).replace(/[^\w .+\-]/g, '').trim().slice(0, 24);
        return s || 'Auto';
    }

    function isDirectMp4Url(u) {
        try { return String(unwrapInterceptorUrl(u) || '').split('?')[0].toLowerCase().endsWith('.mp4'); } catch (e) { return false; }
    }

    function buildFileName(title, type, season, episode, qualityLabel, ext) {
        const cleanTitle = String(title || 'Video').replace(/[^a-z0-9]/gi, '_').slice(0, 80) || 'Video';
        const epStr = type === 'tv' ? '_S' + (Number(season) || 1) + 'E' + (Number(episode) || 1) : '';
        return cleanTitle + epStr + '_' + sanitizeToken(qualityLabel) + (ext === 'mp4' ? '.mp4' : '.ts');
    }

    function el(tag, props, children) {
        const node = document.createElement(tag);
        Object.keys(props || {}).forEach(function (k) {
            const v = props[k];
            if (k === 'class') node.className = v;
            else if (k === 'text') node.textContent = v;
            else if (k.indexOf('on') === 0 && typeof v === 'function') node.addEventListener(k.slice(2), v);
            else node.setAttribute(k, v);
        });
        (children || []).forEach(function (c) { node.append(c); });
        return node;
    }

    /* ---------- Robust URL Resolution ---------- */
    function unwrapInterceptorUrl(u) {
        try {
            const x = new URL(u);
            if (x.pathname === '/_capacitor_http_interceptor_') {
                const real = x.searchParams.get('u');
                if (real && /^https?:\/\//i.test(real)) return real;
            }
        } catch (e) { }
        return u;
    }

    function resolveUrl(relativeUrl, baseUrl) {
        if (!relativeUrl) return '';
        relativeUrl = relativeUrl.trim();
        if (/^https?:\/\//i.test(relativeUrl)) return relativeUrl;
        if (relativeUrl.startsWith('//')) return 'https:' + relativeUrl;

        try {
            baseUrl = unwrapInterceptorUrl(baseUrl);
            const baseObj = new URL(baseUrl);
            const targetUrlParam = baseObj.searchParams.get('url');
            if (targetUrlParam) {
                const innerBaseObj = new URL(targetUrlParam);
                const resolvedInner = new URL(relativeUrl, innerBaseObj).href;
                baseObj.searchParams.set('url', resolvedInner);
                return baseObj.href;
            }
            const resolved = new URL(relativeUrl, baseUrl); if (!resolved.search && /[?&]token=/.test(baseObj.search)) resolved.search = baseObj.search; return resolved.href;
        } catch (e) {
            const baseDir = baseUrl.substring(0, baseUrl.lastIndexOf('/') + 1);
            return baseDir + relativeUrl.replace(/^\//, '');
        }
    }

    async function httpFetch(url, options = {}) {
        const targetUrl = unwrapInterceptorUrl(url);
        const rawHeaders = options.headers || {};
        const headers = {};
        const skipHeaders = new Set(['host', 'connection', 'content-length', 'accept-encoding', 'range']);

        Object.keys(rawHeaders).forEach(function (k) {
            const val = rawHeaders[k];
            if (val != null && String(val).trim() !== '' && !skipHeaders.has(k.toLowerCase())) {
                headers[k] = String(val);
            }
        });

        const lowerKeys = Object.keys(headers).map(k => k.toLowerCase());
        const refKey = Object.keys(headers).find(k => k.toLowerCase() === 'referer');
        if (refKey && !lowerKeys.includes('origin')) {
            try {
                headers['Origin'] = new URL(headers[refKey]).origin;
            } catch (e) { }
        }
        if (!lowerKeys.includes('accept')) {
            headers['Accept'] = '*/*';
        }

        if (isNative() && Capacitor.Plugins && Capacitor.Plugins.CapacitorHttp) {
            const capRes = await Capacitor.Plugins.CapacitorHttp.request({
                method: options.method || 'GET',
                url: targetUrl,
                headers: headers
            });
            const status = capRes.status;
            return {
                ok: status >= 200 && status < 300,
                status: status,
                text: async () => typeof capRes.data === 'string' ? capRes.data : JSON.stringify(capRes.data)
            };
        } else {
            return await fetch(targetUrl, Object.assign({}, options, { headers }));
        }
    }

    /* ---------- Local Storage & Downloads Store ---------- */
    function getDownloads() {
        try {
            const v = JSON.parse(localStorage.getItem('streamindex_downloads') || '[]');
            return Array.isArray(v) ? v : [];
        } catch (e) { return []; }
    }

    function saveDownloads(list) { localStorage.setItem('streamindex_downloads', JSON.stringify(list)); }

    function downloadGroupKey(item) {
        if (!item) return 'unknown';
        const id = item.showId || item.id;
        if (id != null && id !== '') return 'show_' + id;
        return 'title_' + String(item.title || 'untitled').toLowerCase().replace(/\s+/g, '_');
    }

    function healDownloads() {
        try {
            const list = getDownloads();
            let changed = false;
            list.forEach(function (item) {
                if (!item.showId && item.id) { item.showId = item.id; changed = true; }
                if (!item.id && item.showId) { item.id = item.showId; changed = true; }
            });
            if (changed) saveDownloads(list);
        } catch (e) { }
    }

    // Disk Sync Engine: reads completed.json written by DownloadService.kt even if JS was dead when finished.
    async function syncCompletedFromNative() {
        if (!isNative() || !Capacitor.Plugins.Filesystem) return;
        try {
            const path = DOWNLOAD_DIR + '/completed.json';
            const res = await Capacitor.Plugins.Filesystem.readFile({
                path: path,
                directory: 'DATA',
                encoding: 'utf8'
            });
            if (res && res.data) {
                const list = JSON.parse(res.data);
                if (Array.isArray(list) && list.length > 0) {
                    const activeJob = getActiveJob();
                    const downloads = getDownloads();
                    const queue = getQueue();

                    for (const item of list) {
                        const fileName = item.fileName;
                        const qItem = queue.find(function (q) { return q.fileName === fileName; });
                        const meta = (activeJob && activeJob.fileName === fileName) ? (activeJob.meta || {}) : ((qItem && qItem.meta) || {});
                        const showId = meta.showId || meta.id || fileName;

                        if (!downloads.some(d => d.fileName === fileName)) {
                            const bytes = (await fileSizeOrNull(fileName)) || 0;
                            downloads.unshift({
                                id: showId,
                                showId: showId,
                                title: item.title || meta.title || 'Video',
                                type: meta.type || 'movie',
                                season: meta.season || null,
                                episode: meta.episode || null,
                                quality: meta.quality || 'Auto',
                                fileName: fileName,
                                hasSubtitle: !!meta.hasSubtitle,
                                totalBytes: bytes,
                                poster: meta.poster || '',
                                completedAt: item.completedAt || Date.now()
                            });
                        }
                        if (activeJob && activeJob.fileName === fileName) {
                            localStorage.removeItem(JOB_KEY);
                        }
                    }

                    const doneNames = list.map(function (i) { return i.fileName; });
                    const remaining = queue.filter(function (q) { return doneNames.indexOf(q.fileName) === -1; });
                    if (remaining.length !== queue.length) saveQueue(remaining);

                    saveDownloads(downloads);
                    try {
                        await Capacitor.Plugins.Filesystem.deleteFile({ path: path, directory: 'DATA' });
                    } catch (e) { }
                    broadcast('streamindex:done', null);
                    broadcast('streamindex:statechange', null);
                }
            }
        } catch (e) { }
    }

    async function ensureMigrated() { return { status: 'done', moved: 0, failed: 0 }; }

    /* ---------- Multi-Download Queue Management ---------- */
    function getQueue() {
        try {
            const q = JSON.parse(localStorage.getItem(QUEUE_KEY) || '[]');
            return Array.isArray(q) ? q : [];
        } catch (e) { return []; }
    }

    function saveQueue(queue) { localStorage.setItem(QUEUE_KEY, JSON.stringify(queue)); }

    async function moveToFront(fileName) {
        const q = getQueue();
        const idx = q.findIndex(function (i) { return i.fileName === fileName; });
        if (idx <= 0) return false;
        const [item] = q.splice(idx, 1);
        q.unshift(item);
        saveQueue(q);
        if (DownloadServicePlugin && typeof DownloadServicePlugin.promoteQueued === 'function') {
            try { await DownloadServicePlugin.promoteQueued({ fileName: fileName }); } catch (e) { }
        }
        broadcast('streamindex:statechange', getActiveJob());
        return true;
    }

    function addToQueue(meta, parsed) {
        const queue = getQueue();
        const ext = isDirectMp4Url(meta && meta.playlistUrl) ? 'mp4' : 'ts';
        const fileName = meta.fileName || buildFileName(meta.title, meta.type, meta.season, meta.episode, meta.quality, ext);

        let activeJob = getActiveJob();

        // An expired/errored job is dead: it must never block a fresh download. If the user picked a
        // different quality for the same title, the old partial file is useless, so discard it.
        if (activeJob && activeJob.fileName !== fileName &&
            (activeJob.status === 'expired' || activeJob.status === 'error') &&
            String(activeJob.showId) === String(meta.showId) &&
            Number(activeJob.season || 0) === Number(meta.season || 0) &&
            Number(activeJob.episode || 0) === Number(meta.episode || 0)) {
            deleteDownloadFiles(activeJob.fileName);
            localStorage.removeItem(JOB_KEY);
            localStorage.removeItem(LOCK_KEY);
            activeJob = null;
        }
        if (activeJob && activeJob.fileName === fileName) {
            const fresh = (parsed && parsed.links) || [];
            if (!isJobRunning() && fresh.length > 0) {
                activeJob.links = fresh;
                activeJob.headers = (meta && meta.headers) || activeJob.headers || {};
                activeJob.meta = meta;
                activeJob.status = 'downloading';
                saveJob(activeJob);
                localStorage.removeItem(PAUSE_KEY);
                broadcast('streamindex:statechange', activeJob);
                return true;
            }
            return false;
        }
        if (queue.some(item => item.fileName === fileName)) return false;

        const startsNow = !activeJob && queue.length === 0;
        if (startsNow) {
            const extNow = isDirectMp4Url(meta && meta.playlistUrl) ? 'mp4' : 'ts';
            const fnNow = meta.fileName || buildFileName(meta.title, meta.type, meta.season, meta.episode, meta.quality, extNow);
            const seedJob = {
                meta: meta, showId: meta.showId || meta.id, title: meta.title || 'Video', type: meta.type || 'movie',
                season: meta.season || null, episode: meta.episode || null, poster: meta.poster || '',
                quality: meta.quality || 'Auto', fileName: fnNow, playlistUrl: meta.playlistUrl || '',
                headers: (meta && meta.headers) || {},
                links: (parsed && parsed.links) ? parsed.links : [], totalChunks: (parsed && parsed.links) ? parsed.links.length : 0,
                downloadedBytes: 0, pct: 0, status: 'starting', startedAt: Date.now(), nativeQueued: false
            };
            saveJob(seedJob);
            localStorage.removeItem(PAUSE_KEY);
            broadcast('streamindex:statechange', seedJob);
            return true;
        }
        queue.push({ meta: meta, parsed: null, fileName: fileName, addedAt: Date.now() });
        saveQueue(queue);
        enqueueNative(meta, parsed, fileName);
        broadcast('streamindex:statechange', getActiveJob());
        return true;
    }

    /* ---------- M3U8 Playlist Parsing & Engine Locks ---------- */
    function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
    function readJson(key) { try { return JSON.parse(localStorage.getItem(key) || 'null'); } catch (e) { return null; } }
    function siTrace(tag, extra) {
        try { console.warn('[SI] ' + tag, extra || '', (new Error().stack || '').split('\n').slice(2, 6).map(function (l) { return l.trim().replace(/^at /, ''); }).join(' | ')); } catch (e) { }
    }
    function saveJob(job) {
        if (!localStorage.getItem(JOB_KEY)) siTrace('job record CREATED', job && job.fileName);
        localStorage.setItem(JOB_KEY, JSON.stringify(job));
    }
    function getActiveJob() { return readJson(JOB_KEY); }
    function writeLock(owner) { localStorage.setItem(LOCK_KEY, JSON.stringify({ owner: owner, ts: Date.now() })); }
    function ownsLock(owner) { const l = readJson(LOCK_KEY); return !!(l && l.owner === owner); }
    function isJobRunning() { const l = readJson(LOCK_KEY); return !!(l && Date.now() - l.ts < cfg.lockStaleMs); }
    function isPaused() { return localStorage.getItem(PAUSE_KEY) === '1'; }
    function pauseActiveJob() { localStorage.setItem(PAUSE_KEY, '1'); stopForegroundService(); broadcast('streamindex:statechange', getActiveJob()); }
    async function resumeActiveJob() {
        // The service may have finished this file while the screen was off; sync from disk first.
        await syncCompletedFromNative();
        const active = getActiveJob();
        if (active && getDownloads().some(d => d.fileName === active.fileName)) {
            localStorage.removeItem(JOB_KEY);
            localStorage.removeItem(LOCK_KEY);
            localStorage.removeItem(PAUSE_KEY);
            broadcast('streamindex:statechange', null);
            return;
        }
        localStorage.removeItem(PAUSE_KEY);
        broadcast('streamindex:statechange', getActiveJob());
    }

    async function acquireLock(owner, notify) {
        const started = Date.now();
        for (;;) {
            const l = readJson(LOCK_KEY);
            if (!l || l.owner === owner || Date.now() - l.ts >= cfg.lockStaleMs) {
                writeLock(owner);
                await sleep(cfg.lockSettleMs);
                if (ownsLock(owner)) return true;
            }
            if (Date.now() - started > cfg.lockWaitMaxMs) return false;
            notify('Waiting for previous step...');
            await sleep(500);
        }
    }

    function parsePlaylist(text, playlistUrl) {
    const links = [], durations = [];
    let pending = null;
    let initUrl = null;
    String(text).split(/\r?\n/).forEach(function (raw) {
        const l = raw.trim();
        if (!l) return;
        if (l.indexOf('#EXT-X-MAP:') === 0) {
            const m = l.match(/URI="([^"]+)"/);
            if (m && !initUrl) initUrl = resolveUrl(m[1], playlistUrl);
            return;
        }
        if (l.indexOf('#EXTINF:') === 0) {
            const d = parseFloat(l.slice(8));
            pending = isFinite(d) && d > 0 ? d : null;
            return;
        }
        if (l.charAt(0) === '#') return;
        links.push(resolveUrl(l, playlistUrl));
        durations.push(pending);
        pending = null;
    });
    if (initUrl) { links.unshift(initUrl); durations.unshift(null); }
    return { links: links, durations: durations };
}

    async function resolveAndParseM3U8(playlistUrl, headers = {}) {
        const res = await httpFetch(playlistUrl, { headers });
        if (!res.ok) throw new Error(`Playlist HTTP ${res.status}`);
        const text = await res.text();

        if (text.includes('#EXT-X-STREAM-INF')) {
            const lines = text.split(/\r?\n/);
            let bestUrl = '', maxBw = 0;
            for (let i = 0; i < lines.length; i++) {
                if (lines[i].includes('#EXT-X-STREAM-INF')) {
                    const bwMatch = lines[i].match(/BANDWIDTH=(\d+)/);
                    const bw = bwMatch ? parseInt(bwMatch[1], 10) : 0;
                    const nextLine = lines[i + 1] ? lines[i + 1].trim() : '';
                    if (nextLine && !nextLine.startsWith('#') && bw >= maxBw) {
                        maxBw = bw;
                        bestUrl = resolveUrl(nextLine, playlistUrl);
                    }
                }
            }
            if (bestUrl) return resolveAndParseM3U8(bestUrl, headers);
        }
        return parsePlaylist(text, playlistUrl);
    }

    async function fileSizeOrNull(fileName) {
        if (!isNative() || !Capacitor.Plugins.Filesystem) return null;
        try {
            const st = await Capacitor.Plugins.Filesystem.stat({ path: DOWNLOAD_DIR + '/' + fileName, directory: 'DATA' });
            return st.size;
        } catch (e) { return null; }
    }

    async function deleteDownloadFiles(fileName) {
        if (!fileName || !isNative() || !Capacitor.Plugins.Filesystem) return;
        const FS = Capacitor.Plugins.Filesystem;
        const p = DOWNLOAD_DIR + '/' + fileName;
        try { await FS.deleteFile({ path: p, directory: 'DATA' }); } catch (e) { }
        try { await FS.deleteFile({ path: p + '.vtt', directory: 'DATA' }); } catch (e) { }
        try { await FS.deleteFile({ path: p.replace(/\.ts$/i, '.vtt'), directory: 'DATA' }); } catch (e) { }
        try { await FS.deleteFile({ path: p + '.state', directory: 'DATA' }); } catch (e) { }
        try { await FS.deleteFile({ path: p + '.state.tmp', directory: 'DATA' }); } catch (e) { }
        try { await FS.deleteFile({ path: p + '.chunks', directory: 'DATA' }); } catch (e) { }
    }

    async function startJob(meta, parsed, nativeQueued) {
        const ext = isDirectMp4Url(meta && meta.playlistUrl) ? 'mp4' : 'ts';
        const fileName = meta.fileName || buildFileName(meta.title, meta.type, meta.season, meta.episode, meta.quality, ext);
        const job = {
            meta: meta, showId: meta.showId || meta.id, title: meta.title || 'Video', type: meta.type || 'movie',
            season: meta.season || null, episode: meta.episode || null, poster: meta.poster || '',
            quality: meta.quality || 'Auto', fileName: fileName, playlistUrl: meta.playlistUrl || '',
            headers: (meta && meta.headers) || {},
            links: (parsed && parsed.links) ? parsed.links : [], totalChunks: (parsed && parsed.links) ? parsed.links.length : 0,
            downloadedBytes: 0, pct: 0, status: 'downloading', startedAt: Date.now(),
            nativeQueued: !!nativeQueued
        };
        saveJob(job);
        localStorage.removeItem(PAUSE_KEY);
        broadcast('streamindex:statechange', job);
        return job;
    }

    async function runJob(callbacks) {
        await syncCompletedFromNative();

        const cb = callbacks || {};
        const notifyStatus = typeof cb.status === 'function' ? cb.status : function () {};
        const notifyProgress = typeof cb.progress === 'function' ? cb.progress : function () {};
        const notifyDone = typeof cb.done === 'function' ? cb.done : function () {};
        const notifyError = typeof cb.error === 'function' ? cb.error : function () {};

        let job = getActiveJob();
        if (!job) return { status: 'none' };
        if (isPaused()) { notifyStatus('Paused'); return { status: 'paused' }; }
        if (job.status === 'expired') {
            notifyStatus('Link expired. Open this title and tap Download to resume.');
            return { status: 'expired' };
        }

        const ownerId = 'runner_' + Math.random().toString(36).substring(2, 9);
        activeRunnerOwnerId = ownerId;

        const lockAcquired = await acquireLock(ownerId, notifyStatus);
        if (!lockAcquired) { activeRunnerOwnerId = null; return { status: 'busy' }; } if (isPaused() || !getActiveJob() || getActiveJob().fileName !== job.fileName) { activeRunnerOwnerId = null; if (ownsLock(ownerId)) localStorage.removeItem(LOCK_KEY); return { status: isPaused() ? 'paused' : 'none' }; }

        let heartbeatTimer = setInterval(() => { if (ownsLock(ownerId)) writeLock(ownerId); }, cfg.heartbeatMs);

        try {
            const jobHeaders = (job.headers && Object.keys(job.headers).length > 0)
                ? job.headers
                : ((job.meta && job.meta.headers) || {});
            const targetPlaylistUrl = job.playlistUrl || (job.meta && job.meta.playlistUrl) || '';
            const referer = extractReferer(jobHeaders, targetPlaylistUrl);

            // If the segment list is already on the native side (queued natively), use it as is:
            // re-resolving a playlist queued long ago could hit an expired token.
            let startedFromNativeQueue = false;
            if (job.nativeQueued && (!job.links || job.links.length === 0)) {
                try {
                    const wifiOnly = (localStorage.getItem('streamindex_wifi_only') === '1');
                    await DownloadServicePlugin.startService({
                        title: job.title || 'Downloading Video',
                        fileName: job.fileName,
                        referer: referer,
                        headersJson: JSON.stringify(jobHeaders),
                        chunkUrls: [],
                        wifiOnly: wifiOnly
                    });
                    startedFromNativeQueue = true;
                } catch (err) {
                    job.nativeQueued = false; // native has no list for it: fall back to resolving here
                }
            }

            if (!startedFromNativeQueue) {
                if (!job.links || job.links.length === 0) {
                    if (isDirectMp4Url(targetPlaylistUrl)) {
                        job.links = [targetPlaylistUrl];
                        job.totalChunks = 1;
                        saveJob(job);
                    } else {
                        notifyStatus('Resolving stream…');
                        const parsed = await resolveAndParseM3U8(targetPlaylistUrl, jobHeaders);
                        if (!parsed.links || parsed.links.length === 0) throw new Error('No video segments found');
                        job.links = parsed.links;
                        job.totalChunks = parsed.links.length;
                        saveJob(job);
                    }
                }
                if (isPaused() || !getActiveJob()) { return { status: isPaused() ? 'paused' : 'none' }; } startForegroundService(job.title, job.fileName, job.links, referer, jobHeaders);
            }
            notifyStatus('Downloading in Background…');

            return await new Promise((resolve) => {
                let finished = false;
                let safetyPoll = null;

                const cleanup = () => {
                    window.removeEventListener('streamindex:native_progress', onProgress);
                    if (safetyPoll) { clearInterval(safetyPoll); safetyPoll = null; }
                };
                // First terminal event wins; later duplicates are ignored.
                const claim = () => { if (finished) return false; finished = true; cleanup(); return true; };

                const onProgress = async (e) => {
                    const msg = e.detail;
                    if (!msg || msg.fileName !== job.fileName || finished) return;

                    const status = msg.status || ((msg.done || msg.pct >= 100) ? 'complete' : 'progress');

                    if (status === 'progress') {
                        // A trailing progress event after Pause must not flip the UI back to Downloading.
                        if (isPaused()) return;
                        if (!getActiveJob()) return;   // job was cancelled or finished: a late message must not recreate it
                        job.pct = msg.pct || 0;
                        job.waiting = /^Waiting for (Wi-Fi|network)/.test(msg.message || '');
                        job.waitingText = msg.message || '';
                        saveJob(job);
                        notifyProgress(job.pct, job);
                        broadcast('streamindex:progress', job);
                        return;
                    }

                    if (!claim()) return;

                    if (status === 'complete') {
                        job.status = 'completed';
                        job.pct = 100;
                        job.downloadedBytes = (await fileSizeOrNull(job.fileName)) || 0;

                        const downloads = getDownloads();
                        const showId = job.showId || (job.meta && (job.meta.showId || job.meta.id));
                        const filtered = downloads.filter(item => item.fileName !== job.fileName);

                        filtered.unshift({
                            id: showId, showId: showId, title: job.title || (job.meta && job.meta.title) || 'Video',
                            type: job.type || (job.meta && job.meta.type) || 'movie',
                            season: job.season || (job.meta && job.meta.season) || null,
                            episode: job.episode || (job.meta && job.meta.episode) || null,
                            quality: job.quality || (job.meta && job.meta.quality) || 'Auto',
                            fileName: job.fileName, hasSubtitle: !!(job.meta && job.meta.hasSubtitle),
                            totalBytes: job.downloadedBytes, poster: job.poster || (job.meta && job.meta.poster) || '',
                            completedAt: Date.now()
                        });

                        saveDownloads(filtered);
                        localStorage.removeItem(JOB_KEY);
                        localStorage.removeItem(LOCK_KEY);
                        localStorage.removeItem(PAUSE_KEY);

                        notifyProgress(100, job);
                        notifyDone(job);
                        broadcast('streamindex:done', job);

                        // Do not call stopForegroundService() here: DownloadService.kt automatically
                        // posts the detached completion notification or starts the next queued item.
                        resolve({ status: 'done' });
                        return;
                    }

                    if (status === 'expired') {
                        // Partial file + resume point stay on disk. The user reopens the title,
                        // addToQueue() swaps in fresh links, and native continues from the saved segment.
                        job.status = 'expired';
                        job.pct = msg.pct || job.pct || 0;
                        saveJob(job);
                        broadcast('streamindex:statechange', job);
                        notifyError({
                            refused: true,
                            expired: true,
                            message: msg.message || 'Download link expired. Open this title and tap Download to resume.'
                        });
                        resolve({ status: 'expired' });
                        return;
                    }

                    if (status === 'error') {
                        job.status = 'error';
                        job.pct = msg.pct || job.pct || 0;
                        saveJob(job);
                        broadcast('streamindex:statechange', job);
                        notifyError(new Error(msg.message || 'Network error'));
                        resolve({ status: 'error' });
                        return;
                    }

                    // paused | cancelled | superseded | interrupted
                    resolve({ status: status });
                };

                window.addEventListener('streamindex:native_progress', onProgress);

                safetyPoll = setInterval(async () => {
                    await syncCompletedFromNative();
                    if (finished) return;
                    if (!getActiveJob()) {
                        // Finished natively while the WebView slept: report it so processQueue adopts the next item.
                        const completedNatively = getDownloads().some(function (d) { return d.fileName === job.fileName; });
                        if (claim()) {
                            if (completedNatively) notifyDone(job);
                            resolve({ status: 'done' });
                        }
                    } else if (!ownsLock(ownerId) || isPaused()) {
                        const paused = isPaused();
                        if (claim()) resolve({ status: paused ? 'paused' : 'busy' });
                    }
                }, 3000);
            });

        } catch (err) {
            console.error('runJob error:', err);
            job.status = 'error';
            saveJob(job);
            notifyError(err);
            broadcast('streamindex:statechange', job);
            stopForegroundService();
            return { status: 'error', error: err };
        } finally {
            clearInterval(heartbeatTimer);
            if (ownsLock(ownerId)) localStorage.removeItem(LOCK_KEY);
            activeRunnerOwnerId = null;
        }
    }

    async function processQueue(callbacks) {
        if (queuePromise) return queuePromise;
        queuePromise = (async () => {
            try {
                await syncCompletedFromNative();
                if (isPaused()) return;
                let activeJob = getActiveJob();
                if (!activeJob) {
                    const queue = getQueue();
                    if (queue.length === 0) return;
                    const nextItem = queue.shift();
                    saveQueue(queue);
                    activeJob = await startJob(nextItem.meta, nextItem.parsed, nextItem.native);
                }
                const res = await runJob({
                    status: callbacks?.status, progress: callbacks?.progress, error: callbacks?.error,
                    done: (finishedJob) => {
                        if (typeof callbacks?.done === 'function') callbacks.done(finishedJob);
                    }
                });
                if (res && res.status === 'done' && !isPaused() && (getActiveJob() || getQueue().length > 0)) {
                    queuePromise = null;
                    return processQueue(callbacks);
                }
                if (res && res.status === 'busy' && !isPaused()) {
                    await sleep(1200);
                    if (!isJobRunning() && !isPaused() && getActiveJob()) {
                        localStorage.removeItem(LOCK_KEY);
                        queuePromise = null;
                        return processQueue(callbacks);
                    }
                }
            } finally {
                queuePromise = null;
            }
        })();
        return queuePromise;
    }

    async function cancelJob() {
        siTrace('cancelJob', (getActiveJob() || {}).fileName);
        localStorage.setItem(PAUSE_KEY, '1');
        broadcast('streamindex:statechange', getActiveJob());
        const job = getActiveJob();
        if (job && job.fileName) {
            await cancelForegroundService(job.fileName);   // native removes partial file + resume state
            await deleteDownloadFiles(job.fileName);       // and the .vtt subtitle
        } else {
            stopForegroundService();
        }
        localStorage.removeItem(JOB_KEY);
        localStorage.removeItem(LOCK_KEY);
        localStorage.removeItem(PAUSE_KEY);
        broadcast('streamindex:statechange', null);
    }

    /* ---------- Playback Helpers ---------- */
    async function playOffline(fileName, notify, siblingFileNames) {
        const say = typeof notify === 'function' ? notify : function () {};
        if (!fileName) return say('File not found.');
        const NP = (isNative() && Capacitor.Plugins) ? Capacitor.Plugins.NativePlayer : null;
        if (!NP || typeof NP.playOfflineVideo !== 'function') return say('Offline playback requires the native Android app.');
        try {
            const opts = { relativePath: DOWNLOAD_DIR + '/' + fileName };
            if (Array.isArray(siblingFileNames) && siblingFileNames.length > 1) {
                opts.relativePaths = siblingFileNames.map(n => DOWNLOAD_DIR + '/' + n);
            }
            await NP.playOfflineVideo(opts);
        } catch (e) { say('Could not play offline file: ' + e.message); }
    }

    function playEpisodeFromList(epList, targetEp, notify) {
        if (!targetEp || !targetEp.fileName) return (typeof notify === 'function' && notify('Episode file not found.'));
        const names = (Array.isArray(epList) ? epList : []).map(e => e && e.fileName).filter(Boolean);
        playOffline(targetEp.fileName, notify, names);
    }

    function watchOfflineProgress() {
        window.addEventListener('message', function (event) {
            try {
                let msg = event.data;
                if (typeof msg === 'string') msg = JSON.parse(msg);
                if (msg && msg.type === 'OFFLINE_PLAYER_PROGRESS') {
                    const key = msg.key || msg.fileName;
                    if (!key) return;
                    const all = JSON.parse(localStorage.getItem('streamindex_progress') || '{}');
                    all[key] = { pct: msg.pct || 0, currentTime: msg.currentTime || 0, duration: msg.duration || 0, updatedAt: Date.now() };
                    localStorage.setItem('streamindex_progress', JSON.stringify(all));
                }
            } catch (e) { }
        });
    }

    const API = {
        isNative, isDirectMp4Url, httpFetch, escapeHtml, sanitizeToken, safeLabel, buildFileName, resolveUrl, resolveAndParseM3U8, el,
        getDownloads, saveDownloads, getQueue, saveQueue, addToQueue, processQueue, downloadGroupKey, healDownloads, ensureMigrated,
        isJobRunning, getActiveJob, loadJob: getActiveJob, isPaused, pauseActiveJob, pauseDownload: pauseActiveJob,
        resumeActiveJob, resumeDownload: resumeActiveJob, startJob, runJob, downloadHlsStream: runJob, cancelJob, cancelDownload: cancelJob,
        playOffline, playEpisodeFromList, deleteDownloadFiles, watchOfflineProgress, moveToFront, cancelActiveJob: cancelJob, parsePlaylist,
        syncCompletedFromNative, cancelForegroundService, DOWNLOAD_DIR, engineConfig: cfg
    };
    window.SI = API;
    window.StreamIndexCore = API;
})();