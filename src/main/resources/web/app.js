/* NetCopy - root Alpine store, fetch wrappers, WebSocket lifecycle, formatters. */

document.addEventListener('alpine:init', () => {
    Alpine.store('app', {
        // ---- credentials & connectivity ---------------------------------
        localToken: null,
        localTokenInput: '',
        peerUrl: '',
        peerToken: '',
        localOk: false,
        peerOk: false,
        hostname: '',
        // TCP blob ports learned from /api/peer/info on each side. 0 means
        // "TCP server disabled or not yet known"; protocol=tcp transfers
        // need a non-zero source-side port.
        localTcpPort: 0,
        peerTcpPort: 0,
        peerHostname: null,

        // ---- transfers + ws ---------------------------------------------
        transfers: [],          // [{ id, state, protocol, bytesDone, totalBytes, ... }]
        ws: null,
        wsConnected: false,
        wsReconnectTimer: null,
        wsReconnectAttempts: 0,
        // Mirror connection to the peer's WS so this UI sees progress events
        // for transfers whose puller lives on the peer (i.e. "push" /
        // toPeer-direction transfers we initiated, or anything started from
        // the peer side that names us as source). Without this, viewing the
        // UI from the source-side host would silently miss every event.
        peerWs: null,
        peerWsConnected: false,
        peerWsReconnectTimer: null,
        peerWsReconnectAttempts: 0,
        drawerOpen: true,

        // ---- init -------------------------------------------------------
        init() {
            // Restore from localStorage where reasonable. Tokens are
            // intentionally NOT persisted to avoid leaving them on disk.
            const url = localStorage.getItem('netcopy.peerUrl');
            if (url) this.peerUrl = url;

            this.hostname = window.location.hostname || 'localhost';
            this.refreshLoop();
        },

        // ---- token management -------------------------------------------
        applyLocalToken() {
            const t = (this.localTokenInput || '').trim();
            if (!t) {
                this.localToken = null;
                this.localOk = false;
                this.closeWs();
                return;
            }
            this.localToken = t;
            this.checkLocal();
        },

        async checkLocal() {
            // /api/health returns ok regardless of token. /api/peer/info is
            // behind the auth filter and also returns the local TCP port,
            // which we need later for protocol=tcp transfers initiated from
            // this side.
            try {
                const r = await fetch('/api/peer/info', {
                    headers: { 'X-NetCopy-Token': this.localToken }
                });
                this.localOk = r.ok;
                if (r.ok) {
                    const info = await r.json();
                    this.localTcpPort = info.tcpPort || 0;
                    this.hostname = info.hostname || this.hostname;
                    this.openWs();
                    document.dispatchEvent(new CustomEvent('netcopy:local-ready'));
                }
            } catch (_) {
                this.localOk = false;
            }
        },

        async connectPeer() {
            if (!this.peerUrl || !this.peerToken) {
                this.peerOk = false;
                this.closePeerWs();
                return;
            }
            localStorage.setItem('netcopy.peerUrl', this.peerUrl);
            try {
                const r = await fetch(this.normalisedPeerUrl() + '/api/peer/info', {
                    headers: { 'X-NetCopy-Token': this.peerToken }
                });
                this.peerOk = r.ok;
                if (r.ok) {
                    const info = await r.json();
                    this.peerTcpPort = info.tcpPort || 0;
                    this.peerHostname = info.hostname || null;
                    this.openPeerWs();
                    document.dispatchEvent(new CustomEvent('netcopy:peer-ready'));
                } else {
                    this.closePeerWs();
                }
            } catch (_) {
                this.peerOk = false;
                this.closePeerWs();
            }
        },

        normalisedPeerUrl() {
            let u = (this.peerUrl || '').trim();
            if (u.endsWith('/')) u = u.slice(0, -1);
            return u;
        },

        // ---- fetch helpers ----------------------------------------------
        async apiLocal(path, options = {}) {
            return this._authedFetch('', path, this.localToken, options);
        },

        async apiPeer(path, options = {}) {
            return this._authedFetch(this.normalisedPeerUrl(), path, this.peerToken, options);
        },

        async _authedFetch(base, path, token, options) {
            const headers = Object.assign({}, options.headers || {});
            if (token) headers['X-NetCopy-Token'] = token;
            if (options.body && !headers['Content-Type']) {
                headers['Content-Type'] = 'application/json';
            }
            const r = await fetch(base + path, Object.assign({}, options, { headers }));
            if (!r.ok) {
                const text = await r.text().catch(() => '');
                const err = new Error(`${r.status} ${r.statusText}: ${text}`);
                err.status = r.status;
                throw err;
            }
            const ctype = r.headers.get('content-type') || '';
            if (ctype.includes('application/json')) return r.json();
            return r.text();
        },

        // ---- WebSocket --------------------------------------------------
        openWs() {
            if (!this.localToken) return;
            this.closeWs();
            const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
            const url = `${proto}//${window.location.host}/ws/progress?token=${encodeURIComponent(this.localToken)}`;
            try {
                this.ws = new WebSocket(url);
            } catch (e) {
                console.warn('[netcopy] ws ctor failed', e);
                this.scheduleReconnect();
                return;
            }
            this.ws.onopen = () => {
                this.wsConnected = true;
                this.wsReconnectAttempts = 0;
                // Subscribe to all currently-known transfers (they may have
                // been resumed from disk).
                this.transfers.forEach(t => this.wsSubscribe(t.id));
            };
            this.ws.onclose = () => {
                this.wsConnected = false;
                this.scheduleReconnect();
            };
            this.ws.onerror = () => {
                // close handler will run after this.
                this.wsConnected = false;
            };
            this.ws.onmessage = (ev) => this.handleWsMessage(ev.data);
        },

        closeWs() {
            if (this.wsReconnectTimer) {
                clearTimeout(this.wsReconnectTimer);
                this.wsReconnectTimer = null;
            }
            if (this.ws) {
                try { this.ws.onclose = null; this.ws.close(); } catch (_) {}
                this.ws = null;
            }
            this.wsConnected = false;
        },

        scheduleReconnect() {
            if (!this.localToken) return;
            if (this.wsReconnectTimer) return;
            // Exponential backoff capped at 15s.
            const n = Math.min(this.wsReconnectAttempts, 6);
            const delay = Math.min(15000, 500 * Math.pow(2, n));
            this.wsReconnectAttempts++;
            this.wsReconnectTimer = setTimeout(() => {
                this.wsReconnectTimer = null;
                this.openWs();
            }, delay);
        },

        wsSubscribe(transferId) {
            if (this.ws && this.ws.readyState === WebSocket.OPEN) {
                this.ws.send(JSON.stringify({ type: 'Subscribe', transferId }));
            }
            // Always also subscribe on the peer's WS — each side only knows
            // about its own transfers, so duplicate subscribes are harmless
            // (the side that doesn't own the id will simply never publish
            // any events for it).
            if (this.peerWs && this.peerWs.readyState === WebSocket.OPEN) {
                this.peerWs.send(JSON.stringify({ type: 'Subscribe', transferId }));
            }
        },

        // ---- peer WebSocket --------------------------------------------
        openPeerWs() {
            if (!this.peerToken) return;
            const peerBase = this.normalisedPeerUrl();
            if (!peerBase) return;
            this.closePeerWs();
            let peerHost;
            try {
                peerHost = new URL(peerBase).host;
            } catch (_) {
                return;
            }
            const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
            const url = `${proto}//${peerHost}/ws/progress?token=${encodeURIComponent(this.peerToken)}`;
            try {
                this.peerWs = new WebSocket(url);
            } catch (e) {
                console.warn('[netcopy] peer ws ctor failed', e);
                this.schedulePeerReconnect();
                return;
            }
            this.peerWs.onopen = () => {
                this.peerWsConnected = true;
                this.peerWsReconnectAttempts = 0;
                this.transfers.forEach(t => {
                    if (this.peerWs && this.peerWs.readyState === WebSocket.OPEN) {
                        this.peerWs.send(JSON.stringify({ type: 'Subscribe', transferId: t.id }));
                    }
                });
            };
            this.peerWs.onclose = () => {
                this.peerWsConnected = false;
                this.schedulePeerReconnect();
            };
            this.peerWs.onerror = () => {
                this.peerWsConnected = false;
            };
            this.peerWs.onmessage = (ev) => this.handleWsMessage(ev.data);
        },

        closePeerWs() {
            if (this.peerWsReconnectTimer) {
                clearTimeout(this.peerWsReconnectTimer);
                this.peerWsReconnectTimer = null;
            }
            if (this.peerWs) {
                try { this.peerWs.onclose = null; this.peerWs.close(); } catch (_) {}
                this.peerWs = null;
            }
            this.peerWsConnected = false;
        },

        schedulePeerReconnect() {
            if (!this.peerToken || !this.peerOk) return;
            if (this.peerWsReconnectTimer) return;
            const n = Math.min(this.peerWsReconnectAttempts, 6);
            const delay = Math.min(15000, 500 * Math.pow(2, n));
            this.peerWsReconnectAttempts++;
            this.peerWsReconnectTimer = setTimeout(() => {
                this.peerWsReconnectTimer = null;
                this.openPeerWs();
            }, delay);
        },

        handleWsMessage(raw) {
            let evt;
            try { evt = JSON.parse(raw); } catch (_) { return; }
            if (!evt || !evt.type) return;
            const id = evt.transferId;
            const t = this.findOrCreateTransfer(id);
            switch (evt.type) {
                case 'ManifestReady':
                    t.totalBytes = evt.totalBytes;
                    t.totalFiles = evt.totalFiles;
                    break;
                case 'TransferStarted':
                    t.protocol = evt.protocol || t.protocol;
                    t.state = 'running';
                    t.startedAt = evt.timestamp;
                    break;
                case 'TransferProgress':
                    t.bytesDone = evt.bytesDone;
                    t.totalBytes = evt.totalBytes;
                    t.filesDone = evt.filesDone;
                    t.totalFiles = evt.totalFiles;
                    t.currentThroughputBps = evt.currentThroughputBps;
                    t.avgThroughputBps = evt.avgThroughputBps;
                    t.currentFiles = evt.currentFiles || [];
                    if (t.state !== 'paused') t.state = 'running';
                    break;
                case 'ChunkCompleted':
                    // bytesDone is also reported via TransferProgress; we
                    // only use this to keep current-file feedback fresh.
                    break;
                case 'FileCompleted':
                    t.filesDone = (t.filesDone || 0) + 1;
                    break;
                case 'FileSkipped':
                    t.filesDone = (t.filesDone || 0) + 1;
                    break;
                case 'TransferPaused':
                    t.state = 'paused';
                    break;
                case 'TransferCompleted':
                    t.state = 'completed';
                    t.totalDurationMs = evt.totalDurationMs;
                    t.avgThroughputBps = evt.avgThroughputBps;
                    t.protocol = evt.protocol || t.protocol;
                    t.bytesDone = t.totalBytes;
                    t.filesDone = t.totalFiles;
                    break;
                case 'TransferFailed':
                    t.state = 'failed';
                    t.failureReason = evt.reason + (evt.detail ? ': ' + evt.detail : '');
                    break;
            }
        },

        findOrCreateTransfer(id) {
            let t = this.transfers.find(x => x.id === id);
            if (t) return t;
            t = {
                id,
                state: 'planned',
                protocol: 'http',
                // 'local' or 'peer' — which side owns this transfer's puller
                // (and so should receive pause/resume/cancel REST calls).
                // null means "not known yet"; the next mergeServerTransfers
                // tick will tag it once the owning side's poll list returns
                // this id.
                host: null,
                bytesDone: 0,
                totalBytes: 0,
                filesDone: 0,
                totalFiles: 0,
                currentThroughputBps: 0,
                avgThroughputBps: 0,
                currentFiles: [],
                createdAt: Date.now(),
                totalDurationMs: null,
                failureReason: null,
            };
            this.transfers.push(t);
            this.wsSubscribe(id);
            return t;
        },

        // ---- selectors --------------------------------------------------
        activeTransfers() {
            return this.transfers.filter(t =>
                t.state === 'running' || t.state === 'paused' || t.state === 'planned');
        },
        completedTransfers() {
            return this.transfers.filter(t =>
                t.state === 'completed' || t.state === 'failed' || t.state === 'cancelled');
        },

        async clearCompleted() {
            const terminals = this.transfers.filter(t =>
                t.state === 'completed' || t.state === 'failed' || t.state === 'cancelled');
            await Promise.all(terminals.map(t => this._deleteRemote(t).catch(() => {})));
            this.transfers = this.transfers.filter(t =>
                !(t.state === 'completed' || t.state === 'failed' || t.state === 'cancelled'));
        },
        async dismiss(id) {
            const t = this.transfers.find(x => x.id === id);
            // Optimistic removal so the card disappears immediately. The poll loop would
            // re-add it within 5 s if the backend still has the job json on disk, so we
            // also fire DELETE /api/transfers/{id} on the owning host. That endpoint
            // refuses non-terminal jobs (409) — for those we silently keep the card off
            // the UI for this session but accept that a refresh will bring it back.
            this.transfers = this.transfers.filter(x => x.id !== id);
            if (t) {
                try { await this._deleteRemote(t); } catch (_) { /* already optimistically removed */ }
            }
        },

        _deleteRemote(t) {
            // Route the DELETE to the node that owns this transfer's puller. Default to
            // local for legacy entries with no host tag.
            const path = `/api/transfers/${encodeURIComponent(t.id)}`;
            return (t.host === 'peer')
                ? this.apiPeer(path,  { method: 'DELETE' })
                : this.apiLocal(path, { method: 'DELETE' });
        },

        // ---- periodic poller -------------------------------------------
        // The WS feed is the primary source, but we poll /api/transfers
        // every 5s as a safety net (e.g. a transfer was started by another
        // browser tab, or we missed events while disconnected).
        // Polls BOTH local and peer so the UI is symmetric: a transfer
        // whose puller lives on the peer (because the user pushed FROM
        // here) shows up the same way as a local-pulled one.
        async refreshLoop() {
            const tick = async () => {
                if (this.localToken && this.localOk) {
                    try {
                        const list = await this.apiLocal('/api/transfers');
                        if (Array.isArray(list)) this.mergeServerTransfers(list, 'local');
                    } catch (_) { /* ignore */ }
                }
                if (this.peerToken && this.peerOk) {
                    try {
                        const list = await this.apiPeer('/api/transfers');
                        if (Array.isArray(list)) this.mergeServerTransfers(list, 'peer');
                    } catch (_) { /* ignore */ }
                }
                setTimeout(tick, 5000);
            };
            tick();
        },

        mergeServerTransfers(list, host) {
            for (const s of list) {
                const t = this.findOrCreateTransfer(s.id);
                // Tag the transfer with the host that owns it so pause /
                // resume / cancel know which API to call. The owner is the
                // node whose puller is running this job; the other side
                // never sees this id in its /api/transfers list.
                if (host) t.host = host;
                // Don't clobber WS-driven progress with stale data: only
                // adopt fields where the server's snapshot is newer or we
                // have nothing yet.
                // Lowercase the wire values defensively — older server
                // builds emitted enum-name casing ("RUNNING"/"TCP") which
                // the activeTransfers() filter ('running'/'tcp') silently
                // rejected, leaving every transfer stuck displayed as
                // "planned". @JsonValue on the enum fixes this server-side
                // for v0.1.6+; the lowercase here keeps mixed-version
                // setups sane during a rolling upgrade.
                if (s.state)    t.state    = String(s.state).toLowerCase();
                if (s.protocol) t.protocol = String(s.protocol).toLowerCase();
                t.totalBytes = s.totalBytes ?? t.totalBytes;
                t.totalFiles = s.totalFiles ?? t.totalFiles;
                if (s.bytesDone != null && s.bytesDone >= (t.bytesDone || 0)) {
                    t.bytesDone = s.bytesDone;
                }
                if (s.filesDone != null && s.filesDone >= (t.filesDone || 0)) {
                    t.filesDone = s.filesDone;
                }
                if (s.avgThroughputBps != null) t.avgThroughputBps = s.avgThroughputBps;
                if (s.currentThroughputBps != null) t.currentThroughputBps = s.currentThroughputBps;
                if (s.totalDurationMs != null) t.totalDurationMs = s.totalDurationMs;
                if (s.peerUrl) t.peerUrl = s.peerUrl;
            }
        },
    });
});

// ---------- formatters (used by templates) ------------------------------

function formatBytes(n) {
    if (n == null || isNaN(n)) return '';
    const u = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
    let i = 0; let v = Number(n);
    while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
    return v.toFixed(v >= 100 || i === 0 ? 0 : v >= 10 ? 1 : 2) + ' ' + u[i];
}

function formatBps(n) {
    if (n == null || isNaN(n) || n <= 0) return '0 B/s';
    return formatBytes(n) + '/s';
}

function formatMtime(ms) {
    if (!ms) return '';
    // Server emits seconds (epoch) for browse mtime; convert if needed.
    const t = ms < 1e12 ? ms * 1000 : ms;
    const d = new Date(t);
    if (isNaN(d.getTime())) return '';
    const yyyy = d.getFullYear();
    const mm = String(d.getMonth() + 1).padStart(2, '0');
    const dd = String(d.getDate()).padStart(2, '0');
    const hh = String(d.getHours()).padStart(2, '0');
    const mi = String(d.getMinutes()).padStart(2, '0');
    return `${yyyy}-${mm}-${dd} ${hh}:${mi}`;
}

function formatDuration(ms) {
    if (ms == null || ms < 0) return '-';
    const s = Math.round(ms / 1000);
    if (s < 60) return s + 's';
    const m = Math.floor(s / 60);
    const rs = s % 60;
    if (m < 60) return `${m}m ${rs}s`;
    const h = Math.floor(m / 60);
    const rm = m % 60;
    return `${h}h ${rm}m`;
}

function formatEta(t) {
    if (!t || !t.totalBytes || !t.bytesDone) return '-';
    const remaining = t.totalBytes - t.bytesDone;
    if (remaining <= 0) return '0s';
    const bps = t.currentThroughputBps || t.avgThroughputBps;
    if (!bps || bps <= 0) return '-';
    return formatDuration((remaining / bps) * 1000);
}

function shortId(id) {
    if (!id) return '';
    return id.length > 8 ? id.slice(0, 8) : id;
}
