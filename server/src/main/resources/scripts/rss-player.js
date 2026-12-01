(() => {
    let hlsUrl = '';
    const fetchPage = window.fetch.bind(window);
    const request = async (method, url, body, headers = '{}') => {
        const target = new URL(url, location.href);
        if (target.origin !== location.origin) throw new TypeError('Cross-origin requests are not supported');
        const response = await fetchPage(target, { method, body, headers: JSON.parse(headers),
            credentials: 'omit', redirect: 'error', signal: AbortSignal.timeout(6000) });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        return response.text();
    };
    window.getAwait = (url, headers) => request('GET', url, undefined, headers);
    window.ajaxAwait = url => window.getAwait(url);
    window.postAwait = (url, body, headers) => request('POST', url, body, headers);
    window.__rssBridge = Object.freeze({ getAwait: window.getAwait, ajaxAwait: window.ajaxAwait, postAwait: window.postAwait });
    window.Hls = class Hls {
        static Events = { MANIFEST_PARSED: 'manifestParsed', ERROR: 'error' };
        static isSupported() { return true; }
        loadSource(url) { hlsUrl = String(url); }
        attachMedia() {}
        on() {}
        destroy() { hlsUrl = ''; }
    };
    const mediaAddress = () => [hlsUrl, ...Array.from(document.querySelectorAll('video[src], video source[src]'), el => el.getAttribute('src'))]
        .find(url => url && /\.(m3u8|mp4)(?:[?#]|$)/i.test(url));
    const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
    const playControl = () => Array.from(document.querySelectorAll('button, [role="button"], a')).find(el =>
        /^(?:[▶►]\uFE0F?\s*)?(?:播放|点击播放|play)(?:\s*[▶►]\uFE0F?)?$/i.test((el.getAttribute('aria-label') || el.textContent || '').trim()));
    window.__rssResolve = async episode => {
        const select = Array.from(document.querySelectorAll('select')).find(el => el.options.length &&
            Array.from(el.options).every(option => /^(?:第\s*)?\d+\s*(?:集\s*)?(?:[·:.-].*)?$/.test(option.text.trim())));
        const buttons = new Map();
        for (const el of document.querySelectorAll('[data-episode], [data-ep]')) {
            const index = Number(el.getAttribute('data-episode') ?? el.getAttribute('data-ep'));
            if (Number.isInteger(index) && index > 0 && index <= 500 && !buttons.has(index)) buttons.set(index, el);
        }
        let contiguous = 0;
        while (buttons.has(contiguous + 1)) contiguous++;
        const count = Math.min(500, select?.options.length || contiguous || 1);
        const button = buttons.get(episode);
        if (episode > count) return `${count}\n`;
        if (select && select.selectedIndex !== episode - 1) {
            // Let the initial selection finish before triggering another; never return its captured media for a different episode.
            for (let i = 0; i < 50 && !mediaAddress(); i++) await delay(100);
            const previous = mediaAddress();
            if (!previous) return `${count}\n`;
            hlsUrl = '';
            select.selectedIndex = episode - 1;
            select.dispatchEvent(new Event('change', { bubbles: true }));
            for (let i = 0; i < 70; i++) {
                const url = mediaAddress();
                if (url && url !== previous) return `${count}\n${url}`;
                await delay(100);
            }
            return `${count}\n`;
        }
        if (!select && button && (episode !== 1 || !mediaAddress())) {
            const previous = mediaAddress();
            hlsUrl = '';
            button.click();
            for (let i = 0; i < 70; i++) {
                const url = mediaAddress();
                if (url && url !== previous) return `${count}\n${url}`;
                await delay(100);
            }
            return `${count}\n`;
        } else if (!mediaAddress()) {
            playControl()?.click();
        }
        for (let i = 0; i < 70; i++) {
            const url = mediaAddress();
            if (url) return `${count}\n${url}`;
            await delay(100);
        }
        return `${count}\n`;
    };
})();
