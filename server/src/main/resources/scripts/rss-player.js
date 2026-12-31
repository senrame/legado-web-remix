(() => {
    let capturedUrl = '';
    let capturedHls = false;
    const captureMedia = (raw, isHls) => {
        const text = String(raw ?? '').trim();
        if (!text) return;
        capturedUrl = text;
        capturedHls = Boolean(isHls) || /\.m3u8(?:[?#&]|$)/i.test(text);
    };
    const clearCaptured = () => {
        capturedUrl = '';
        capturedHls = false;
    };

    const fetchPage = window.fetch.bind(window);
    const parseHeaders = raw => {
        if (!raw) return {};
        if (typeof raw === 'string') {
            try { return JSON.parse(raw) || {}; } catch { return {}; }
        }
        if (typeof raw === 'object') return raw;
        return {};
    };
    const clampTimeout = raw => {
        const n = Number(raw);
        return Number.isFinite(n) && n > 0 ? Math.max(1000, Math.min(12000, Math.round(n))) : 8000;
    };
    const request = async (method, url, body, headers, timeoutMs) => {
        const target = new URL(String(url), location.href);
        if (target.origin !== location.origin) throw new TypeError('Cross-origin requests are not supported');
        const response = await fetchPage(target, {
            method,
            body,
            headers: parseHeaders(headers),
            credentials: 'same-origin',
            redirect: 'error',
            signal: AbortSignal.timeout(clampTimeout(timeoutMs)),
        });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.text();
    };
    window.getAwait = (url, headers, timeoutMs) => {
        if (typeof headers === 'number') return request('GET', url, undefined, undefined, headers);
        return request('GET', url, undefined, headers, timeoutMs);
    };
    window.ajaxAwait = (url, headersOrTimeout, timeoutMs) => {
        if (typeof headersOrTimeout === 'number') return request('GET', url, undefined, undefined, headersOrTimeout);
        return request('GET', url, undefined, headersOrTimeout, timeoutMs);
    };
    window.postAwait = (url, body, headers, timeoutMs) => request('POST', url, body, headers, timeoutMs);

    const safeDecodeB64 = s => {
        try { return decodeURIComponent(escape(atob(String(s ?? '')))); } catch { try { return atob(String(s ?? '')); } catch { return ''; } }
    };
    const safeEncodeB64 = s => {
        try { return btoa(unescape(encodeURIComponent(String(s ?? '')))); } catch { try { return btoa(String(s ?? '')); } catch { return ''; } }
    };
    window.__rssBridge = Object.freeze({
        getAwait: window.getAwait,
        ajaxAwait: window.ajaxAwait,
        postAwait: window.postAwait,
        ajax: window.ajaxAwait,
        get: window.getAwait,
        post: window.postAwait,
        toast: () => {},
        log: () => {},
        base64Decode: safeDecodeB64,
        base64Encode: safeEncodeB64,
    });
    const localVars = new Map();
    const localCache = new Map();
    window.__rssSource = Object.freeze({
        get: key => localVars.get(String(key)) ?? '',
        put: (key, val) => { const s = String(val ?? ''); localVars.set(String(key), s); return s; },
        getVariable: () => localVars.get('__variable__') ?? '',
        putVariable: val => { localVars.set('__variable__', String(val ?? '')); },
    });
    window.__rssCache = Object.freeze({
        get: key => localCache.get(String(key)) ?? null,
        put: (key, val) => { localCache.set(String(key), String(val ?? '')); },
        delete: key => { localCache.delete(String(key)); },
    });

    // Shim common client-side video libraries blocked in offline sandbox mode.
    window.Hls = class Hls {
        static Events = {
            MEDIA_ATTACHED: 'hlsMediaAttached',
            MEDIA_DETACHED: 'hlsMediaDetached',
            MANIFEST_LOADING: 'hlsManifestLoading',
            MANIFEST_LOADED: 'hlsManifestLoaded',
            MANIFEST_PARSED: 'hlsManifestParsed',
            LEVEL_LOADED: 'hlsLevelLoaded',
            FRAG_LOADED: 'hlsFragLoaded',
            ERROR: 'hlsError',
        };
        static ErrorTypes = {
            NETWORK_ERROR: 'networkError',
            MEDIA_ERROR: 'mediaError',
            KEY_SYSTEM_ERROR: 'keySystemError',
            MUX_ERROR: 'muxError',
            OTHER_ERROR: 'otherError',
        };
        static ErrorDetails = {
            MANIFEST_LOAD_ERROR: 'manifestLoadError',
            MANIFEST_LOAD_TIMEOUT: 'manifestLoadTimeOut',
            LEVEL_LOAD_ERROR: 'levelLoadError',
            FRAG_LOAD_ERROR: 'fragLoadError',
        };
        static isSupported() { return true; }
        constructor(config) {
            this._config = config && typeof config === 'object' ? config : {};
            this._listeners = new Map();
            this._attached = false;
            this._destroyed = false;
        }
        on(event, fn) {
            if (!event || typeof fn !== 'function') return;
            const list = this._listeners.get(event) || [];
            list.push(fn);
            this._listeners.set(event, list);
            if (event === Hls.Events.MEDIA_ATTACHED && this._attached && !this._destroyed) {
                Promise.resolve().then(() => { if (!this._destroyed) try { fn(event, {}); } catch {} });
            }
        }
        once(event, fn) {
            if (!event || typeof fn !== 'function') return;
            const wrapped = (...args) => { this.off(event, wrapped); fn(...args); };
            this.on(event, wrapped);
        }
        off(event, fn) {
            const list = this._listeners.get(event);
            if (!list) return;
            this._listeners.set(event, list.filter(item => item !== fn));
        }
        _emit(event, data = {}) {
            if (this._destroyed) return;
            const list = (this._listeners.get(event) || []).slice();
            for (const fn of list) {
                try { fn(event, data); } catch {}
            }
        }
        loadSource(url) {
            let resolved = String(url ?? '').trim();
            if (resolved && typeof this._config.xhrSetup === 'function') {
                let rewritten = '';
                const fakeXhr = {
                    open(_method, nextUrl) { if (nextUrl) rewritten = String(nextUrl).trim(); },
                    setRequestHeader() {},
                };
                try { this._config.xhrSetup(fakeXhr, resolved); } catch {}
                if (rewritten) resolved = rewritten;
            }
            captureMedia(resolved, true);
            Promise.resolve().then(() => this._emit(Hls.Events.MANIFEST_PARSED, { levels: [] }));
        }
        attachMedia() {
            this._attached = true;
            Promise.resolve().then(() => this._emit(Hls.Events.MEDIA_ATTACHED, {}));
        }
        detachMedia() { this._attached = false; }
        startLoad() {}
        stopLoad() {}
        recoverMediaError() {}
        destroy() {
            this._destroyed = true;
            this._listeners.clear();
            clearCaptured();
        }
    };

    window.Artplayer = class Artplayer {
        static FAST_FORWARD_VALUE = 3;
        constructor(opts = {}) {
            this._opts = opts || {};
            this._url = String(opts?.url ?? '').trim();
            this._type = String(opts?.type ?? '').toLowerCase();
            this.video = document.createElement('video');
            if (this._url) captureMedia(this._url, this._type === 'm3u8' || this._type === 'hls');
            if (opts?.customType && this._type && typeof opts.customType[this._type] === 'function' && this._url) {
                try { opts.customType[this._type](this.video, this._url, this); } catch {}
            }
        }
        get url() { return this._url; }
        set url(next) { this.switchUrl(next); }
        switchUrl(next) {
            this._url = String(next ?? '').trim();
            if (this._url) captureMedia(this._url, this._type === 'm3u8' || this._type === 'hls');
            return Promise.resolve();
        }
        on() { return this; }
        once() { return this; }
        off() { return this; }
        play() { return Promise.resolve(); }
        pause() {}
        destroy() { clearCaptured(); }
    };

    window.DPlayer = class DPlayer {
        constructor(opts = {}) {
            this.video = document.createElement('video');
            const v = opts?.video || {};
            if (v.url) captureMedia(v.url, /hls|m3u8/i.test(String(v.type || '')) || /\.m3u8(?:[?#&]|$)/i.test(String(v.url)));
        }
        switchVideo(v = {}) {
            if (v.url) captureMedia(v.url, /hls|m3u8/i.test(String(v.type || '')) || /\.m3u8(?:[?#&]|$)/i.test(String(v.url)));
        }
        on() {}
        play() { return Promise.resolve(); }
        pause() {}
        destroy() { clearCaptured(); }
    };

    const streamShim = Object.freeze({
        isSupported: () => true,
        Events: { ERROR: 'error' },
        createPlayer: (cfg = {}) => {
            const u = cfg?.url || '';
            return {
                attachMediaElement() {},
                load() { if (u) captureMedia(u, /\.m3u8(?:[?#&]|$)/i.test(String(u))); },
                play() { return Promise.resolve(); },
                pause() {},
                unload() {},
                detachMediaElement() {},
                destroy() { clearCaptured(); },
                on() {},
            };
        },
    });
    window.flvjs = streamShim;
    window.mpegts = streamShim;

    // Intercept dynamic <script src="...hls.min.js|artplayer.js|..."> injections so onload fires cleanly under strict offline CSP.
    const shimmedScriptRe = /(?:^|\/)(?:hls|artplayer|dplayer|flv|mpegts)(?:[.-][^/?#]*)?\.js(?:[?#]|$)/i;
    const stubShimmedScript = node => {
        if (!node || node.tagName !== 'SCRIPT') return false;
        const src = String(node.getAttribute?.('src') || node.src || '').trim();
        if (!src || !shimmedScriptRe.test(src)) return false;
        Promise.resolve().then(() => {
            try { node.onload?.(new Event('load')); } catch {}
            try { node.dispatchEvent?.(new Event('load')); } catch {}
        });
        return true;
    };
    const origAppendChild = Node.prototype.appendChild;
    Node.prototype.appendChild = function (node) {
        if (stubShimmedScript(node)) return node;
        return origAppendChild.call(this, node);
    };
    const origInsertBefore = Node.prototype.insertBefore;
    Node.prototype.insertBefore = function (node, ref) {
        if (stubShimmedScript(node)) return node;
        return origInsertBefore.call(this, node, ref);
    };

    const normalizeUrl = raw => {
        if (!raw) return '';
        const text = String(raw).trim();
        if (!text || /^(?:blob|data|javascript|about):/i.test(text)) return '';
        try {
            const parsed = new URL(text, location.href);
            return parsed.protocol === 'https:' || parsed.protocol === 'http:' ? parsed.href : '';
        } catch {
            return '';
        }
    };
    const mediaInfo = () => {
        const directCaptured = normalizeUrl(capturedUrl);
        if (directCaptured) return { url: directCaptured, hls: capturedHls || /\.m3u8(?:[?#&]|$)/i.test(directCaptured) };
        for (const el of document.querySelectorAll('video, video source')) {
            const raw = el.getAttribute('src') || el.src;
            const resolved = normalizeUrl(raw);
            if (resolved) return { url: resolved, hls: /\.m3u8(?:[?#&]|$)/i.test(resolved) };
        }
        return null;
    };

    const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
    const cleanLabel = (raw, fallback) => {
        const s = String(raw ?? '').replace(/\s+/g, ' ').trim();
        return (s || fallback).slice(0, 48);
    };
    const isHidden = el => {
        if (!el) return true;
        if (el.hidden) return true;
        const style = el.style;
        if (style && style.display === 'none') return true;
        return false;
    };
    const isActiveItem = el => {
        if (!el) return false;
        if (el.getAttribute('aria-pressed') === 'true' || el.getAttribute('aria-current') === 'true' || el.getAttribute('aria-selected') === 'true') return true;
        const cls = String(el.className || '');
        return /(?:^|\s)(?:on|active|cur|current|selected|is-active)(?:\s|$)/i.test(cls);
    };
    const clickableChildren = box => {
        if (!box || isHidden(box)) return [];
        const direct = Array.from(box.querySelectorAll('button, a, [role="button"]')).filter(el => !isHidden(el));
        if (direct.length) return direct;
        return Array.from(box.children).filter(el => !isHidden(el) && /^(?:DIV|SPAN|LI|A|BUTTON)$/i.test(el.tagName) &&
            (el.onclick != null || el.hasAttribute('onclick') || el.hasAttribute('data-ep') || el.hasAttribute('data-episode') ||
             el.hasAttribute('data-s') || el.hasAttribute('data-season') || el.hasAttribute('data-i') ||
             /^(?:k|x|chip|btn|ep|item|line|route|season)(?:\s|$)/i.test(String(el.className || '').trim()) ||
             box.children.length >= 1 && (el.textContent || '').trim().length > 0 && (el.textContent || '').trim().length <= 40 &&
             !/^(?:点「|请选择|暂无|加载中|选集|线路|季数)/i.test((el.textContent || '').trim())));
    };

    const nonEpisodeText = /^(?:上一集|下一集|倍速|播放|暂停|全屏|静音|线路|路线|清晰度|选集|刷新|重试|原站|取消|关闭|\d+(?:\.\d+)?x?)$/i;
    const episodeText = /^(?:第\s*\d+\s*[集话期部]|EP\s*\d+|E\d+|正片|全集|预告|花絮|番外|SP\d*|OVA\d*|\d+)(?:[\s·:._-].*)?$/i;
    const routeText = /(?:线路|路线|节点|主线|备线|直连|H264|HEVC|高清|标清|默认|m3u8|cdn|source|line|route)/i;
    const seasonText = /^(?:第\s*\d+\s*季|Season\s*\d+|S\d+)(?:[\s（(·:._-].*)?$/i;
    const speedText = /^\d+(?:\.\d+)?\s*[x×]$/i;

    const discoverGroup = (selectMatcher, containerSelectors, itemFilter, limit, fallbackPrefix) => {
        for (const sel of document.querySelectorAll('select')) {
            if (isHidden(sel) || !sel.options.length) continue;
            const opts = Array.from(sel.options);
            if (selectMatcher(sel, opts)) {
                const count = Math.min(limit, opts.length);
                return {
                    kind: 'select',
                    el: sel,
                    count,
                    active: Math.max(1, Math.min(count, sel.selectedIndex + 1)),
                    labels: opts.slice(0, count).map((o, i) => cleanLabel(o.text, `${fallbackPrefix}${i + 1}`)),
                };
            }
        }
        for (const selector of containerSelectors) {
            for (const box of document.querySelectorAll(selector)) {
                if (isHidden(box) || (box.parentElement && isHidden(box.parentElement))) continue;
                const rawItems = clickableChildren(box);
                const items = rawItems.filter(el => {
                    const t = (el.textContent || '').trim();
                    if (!t || t.length > 48 || speedText.test(t)) return false;
                    return itemFilter(el, t);
                });
                if (items.length >= 1) {
                    const capped = items.slice(0, limit);
                    const activeIdx = capped.findIndex(isActiveItem);
                    return {
                        kind: 'buttons',
                        items: capped,
                        count: capped.length,
                        active: activeIdx >= 0 ? activeIdx + 1 : 1,
                        labels: capped.map((el, i) => cleanLabel(el.textContent, `${fallbackPrefix}${i + 1}`)),
                    };
                }
            }
        }
        return null;
    };

    const discoverSeasons = () => discoverGroup(
        (_sel, opts) => opts.length > 1 && opts.every(o => seasonText.test(o.text.trim())),
        ['#seasons', '.seasons', '[id*="season" i]', '[class*="season" i]'],
        (el, text) => !/^(?:点「|季数切换|季\s*\/\s*系列|暂无)/.test(text) &&
            (el.hasAttribute('data-s') || el.hasAttribute('data-season') || seasonText.test(text) || el.tagName === 'BUTTON' || el.tagName === 'A'),
        50,
        '第',
    );

    const discoverRoutes = () => discoverGroup(
        (_sel, opts) => opts.length > 1 && opts.some(o => routeText.test(o.text.trim())),
        ['#lines', '#routes', '#ts', '#routeRow', '#mv-route-row', '#k8-lines', '#lineList',
         '.lines', '.routes', '[id*="route" i]', '[id*="line" i]:not(#lineRow):not(#line):not(#epbar)'],
        (_el, text) => !/^(?:线路|路线|播放路线|播放线路|刷新|重试|切换|点一条|取消|原站|站点线路)/.test(text) &&
            !nonEpisodeText.test(text),
        50,
        '线路',
    );

    const discoverEpisodes = () => {
        const bySelect = discoverGroup(
            (sel, opts) => opts.length >= 1 && (
                /ep/i.test(sel.id) ||
                opts.every(o => /^(?:第\s*)?(?:EP\s*)?\d+\s*(?:集\s*)?(?:[·:._-].*)?$/i.test(o.text.trim()))
            ),
            [],
            () => true,
            500,
            '第',
        );
        if (bySelect) return bySelect;

        const dataItems = [];
        for (const el of document.querySelectorAll('[data-episode], [data-ep], [data-ep-id]')) {
            if (isHidden(el)) continue;
            const rawIdx = el.getAttribute('data-episode') ?? el.getAttribute('data-ep') ?? el.getAttribute('data-ep-id');
            const index = Number(rawIdx);
            if (Number.isInteger(index) && index > 0 && dataItems.length < 500) {
                dataItems.push({ index, el });
            }
        }
        if (dataItems.length >= 1) {
            const items = dataItems.map(x => x.el);
            const activeIdx = items.findIndex(isActiveItem);
            return {
                kind: 'buttons',
                items,
                count: items.length,
                active: activeIdx >= 0 ? activeIdx + 1 : 1,
                labels: items.map((el, i) => cleanLabel(el.textContent, `第 ${i + 1} 集`)),
            };
        }

        const byBox = discoverGroup(
            () => false,
            ['#eps', '#es', '#episodes', '#epGrid', '#mv-eps-grid', '#k8-eps', '#grid',
             '.episodes', '.ep-list', '.episode-list', '.epgrid', '.stui-content__playlist',
             '[id*="episode" i]', '[class*="episode" i]', '[id*="playlist" i]', '[class*="playlist" i]'],
            (_el, text) => !/^(?:上一集|下一集|倍速|播放|暂停|全屏|静音|选集[:：]?|剧集[:：]?|取消|关闭)$/.test(text),
            500,
            '第',
        );
        if (byBox) return byBox;

        for (const parent of document.querySelectorAll('div, section, ul, nav')) {
            if (isHidden(parent)) continue;
            const children = Array.from(parent.children).filter(el => !isHidden(el) && el.matches('button, a, [role="button"], li'));
            if (children.length < 2 || children.length > 500) continue;
            const clickables = children.map(el => el.matches('li') ? el.querySelector('button, a, [role="button"]') || el : el);
            const labels = clickables.map(el => (el.textContent || '').trim());
            const hasDecimal = labels.some(t => /^\d+\.\d+x?$/i.test(t));
            if (!hasDecimal && labels.every(t => t && episodeText.test(t) && !nonEpisodeText.test(t))) {
                const activeIdx = clickables.findIndex(isActiveItem);
                return {
                    kind: 'buttons',
                    items: clickables,
                    count: clickables.length,
                    active: activeIdx >= 0 ? activeIdx + 1 : 1,
                    labels: labels.map((t, i) => cleanLabel(t, `第 ${i + 1} 集`)),
                };
            }
        }
        return null;
    };

    const activateGroupItem = (group, oneBasedIndex) => {
        if (!group || oneBasedIndex < 1 || oneBasedIndex > group.count) return false;
        if (group.kind === 'select') {
            group.el.selectedIndex = oneBasedIndex - 1;
            group.el.dispatchEvent(new Event('change', { bubbles: true }));
            return true;
        }
        const target = group.items[oneBasedIndex - 1];
        if (!target) return false;
        target.click();
        return true;
    };

    const playControl = () => Array.from(document.querySelectorAll('button, [role="button"], a')).find(el =>
        !isHidden(el) && /^(?:[▶►]\uFE0F?\s*)?(?:播放|点击播放|play)(?:\s*[▶►]\uFE0F?)?$/i.test((el.getAttribute('aria-label') || el.textContent || '').trim()));

    const statusReasonRe = /(?:暂无|没有|无可用|未找到|下架|不可用|无播放|无选集|无线路|未开播|已失效|加载失败|播放失败|解析失败|empty|unavailable|not found)/i;
    const readStatusMessage = () => {
        for (const sel of ['#st', '#msg', '#tip', '#ovt', '#mv-empty', '#status', '.empty', '.mv-empty']) {
            for (const el of document.querySelectorAll(sel)) {
                if (isHidden(el)) continue;
                const text = (el.textContent || '').replace(/\s+/g, ' ').trim();
                if (text.length >= 2 && text.length <= 100 && statusReasonRe.test(text)) {
                    return text;
                }
            }
        }
        return '';
    };

    const buildReply = (info, epGroup, routeGroup, seasonGroup, reqRoute, reqSeason) => {
        const episodes = Math.max(1, Math.min(500, epGroup?.count || 1));
        const episodeLabels = epGroup && epGroup.count > 1 ? epGroup.labels.slice(0, episodes) : [];
        const routes = routeGroup && routeGroup.count > 1 ? routeGroup.labels : [];
        const route = routes.length ? Math.max(1, Math.min(routes.length, routeGroup?.active || reqRoute || 1)) : 1;
        const seasons = seasonGroup && seasonGroup.count > 1 ? seasonGroup.labels : [];
        const season = seasons.length ? Math.max(1, Math.min(seasons.length, seasonGroup?.active || reqSeason || 1)) : 1;
        const message = info?.url ? '' : readStatusMessage();
        return JSON.stringify({
            url: info?.url || '',
            hls: Boolean(info?.hls),
            episodes,
            episodeLabels,
            routes,
            route,
            seasons,
            season,
            message,
        });
    };

    window.__rssResolve = async (episode = 1, route = 1, season = 1) => {
        const targetEp = Math.max(1, Math.min(500, Number(episode) || 1));
        const targetRoute = Math.max(1, Math.min(50, Number(route) || 1));
        const targetSeason = Math.max(1, Math.min(50, Number(season) || 1));

        // Wait briefly for async initialization (e.g. ajaxAwait / fetch populating routes, seasons, episodes, or initial stream).
        for (let i = 0; i < 40; i++) {
            const hasMedia = !!mediaInfo();
            const hasEps = (discoverEpisodes()?.count || 0) > 0;
            const hasRoutes = (discoverRoutes()?.count || 0) > 1;
            const hasSeasons = (discoverSeasons()?.count || 0) > 1;
            if (hasMedia || (i >= 3 && (hasEps || hasRoutes || hasSeasons))) break;
            await delay(100);
        }

        let seasonGroup = discoverSeasons();
        if (seasonGroup && targetSeason > seasonGroup.count) {
            return buildReply(null, discoverEpisodes(), discoverRoutes(), seasonGroup, targetRoute, targetSeason);
        }
        if (seasonGroup && seasonGroup.count > 1 && targetSeason !== seasonGroup.active) {
            const previous = mediaInfo()?.url || '';
            const prevEpLabels = (discoverEpisodes()?.labels || []).join('|');
            clearCaptured();
            activateGroupItem(seasonGroup, targetSeason);
            for (let i = 0; i < 50; i++) {
                const nowEps = (discoverEpisodes()?.labels || []).join('|');
                const info = mediaInfo();
                if ((nowEps && nowEps !== prevEpLabels) || (info && info.url !== previous)) break;
                await delay(100);
            }
            seasonGroup = discoverSeasons();
        }

        let routeGroup = discoverRoutes();
        if (routeGroup && targetRoute > routeGroup.count) {
            return buildReply(null, discoverEpisodes(), routeGroup, seasonGroup, targetRoute, targetSeason);
        }
        if (routeGroup && routeGroup.count > 1 && targetRoute !== routeGroup.active) {
            const previous = mediaInfo()?.url || '';
            const prevEpLabels = (discoverEpisodes()?.labels || []).join('|');
            clearCaptured();
            activateGroupItem(routeGroup, targetRoute);
            for (let i = 0; i < 60; i++) {
                const nowEps = (discoverEpisodes()?.labels || []).join('|');
                const info = mediaInfo();
                if ((info && info.url !== previous) || (nowEps && nowEps !== prevEpLabels && i >= 4)) break;
                await delay(100);
            }
            routeGroup = discoverRoutes();
        }

        let epGroup = discoverEpisodes();
        // If route switch cleared episodes while loading asynchronously, wait for new episodes to appear.
        if (!epGroup || epGroup.count === 0) {
            for (let i = 0; i < 40; i++) {
                epGroup = discoverEpisodes();
                if ((epGroup?.count || 0) > 0 || mediaInfo()) break;
                await delay(100);
            }
        }

        const count = Math.min(500, epGroup?.count || 1);
        if (targetEp > count) {
            return buildReply(null, epGroup, routeGroup, seasonGroup, targetRoute, targetSeason);
        }

        const needEpSwitch = epGroup && (
            targetEp !== epGroup.active ||
            (!mediaInfo() && epGroup.kind === 'buttons')
        );
        if (needEpSwitch) {
            if (epGroup.kind === 'select' && targetEp !== epGroup.active) {
                for (let i = 0; i < 40 && !mediaInfo(); i++) await delay(100);
                const previous = mediaInfo()?.url || '';
                clearCaptured();
                activateGroupItem(epGroup, targetEp);
                for (let i = 0; i < 70; i++) {
                    const info = mediaInfo();
                    if (info && info.url !== previous) {
                        return buildReply(info, discoverEpisodes() || epGroup, discoverRoutes() || routeGroup, discoverSeasons() || seasonGroup, targetRoute, targetSeason);
                    }
                    await delay(100);
                }
                return buildReply(null, discoverEpisodes() || epGroup, discoverRoutes() || routeGroup, discoverSeasons() || seasonGroup, targetRoute, targetSeason);
            }
            const previous = mediaInfo()?.url || '';
            const changingEp = targetEp !== epGroup.active;
            clearCaptured();
            activateGroupItem(epGroup, targetEp);
            for (let i = 0; i < 70; i++) {
                const info = mediaInfo();
                if (info && (!changingEp || info.url !== previous)) {
                    return buildReply(info, discoverEpisodes() || epGroup, discoverRoutes() || routeGroup, discoverSeasons() || seasonGroup, targetRoute, targetSeason);
                }
                await delay(100);
            }
            // Fall through to playControl click if selecting episode only queued it and awaits Play tap.
        }

        if (!mediaInfo()) {
            playControl()?.click();
        }
        for (let i = 0; i < 70; i++) {
            const info = mediaInfo();
            if (info) {
                return buildReply(info, discoverEpisodes() || epGroup, discoverRoutes() || routeGroup, discoverSeasons() || seasonGroup, targetRoute, targetSeason);
            }
            await delay(100);
        }
        return buildReply(null, discoverEpisodes() || epGroup, discoverRoutes() || routeGroup, discoverSeasons() || seasonGroup, targetRoute, targetSeason);
    };
})();
