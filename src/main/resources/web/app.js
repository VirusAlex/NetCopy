/* NetCopy - root Alpine store, fetch wrappers, WebSocket lifecycle, formatters.
 *
 * Architecture (v0.2.0+): the UI is driven entirely by WS events. Each side (local
 * + peer when connected) gets a wildcard Subscribe and pushes ALL events for ALL
 * transfers it owns. On (re)connect the UI does ONE GET /api/transfers per side
 * to bootstrap state — there's no periodic polling.
 */

document.addEventListener('alpine:init', () => {
    Alpine.store('app', {
        // ---- credentials & connectivity ---------------------------------
        localToken: null,
        localTokenInput: '',
        peerUrl: '',
        peerToken: '',
        localOk: false,
        peerOk: false,
        // Connection lifecycle states for the UI status pill: 'idle' = nothing
        // attempted yet, 'connecting' = request in flight, 'ok' = success,
        // 'error' = failed with `localError`/`peerError` populated. Pre-v0.4.1
        // we only had a boolean and silent failure; "disconnected" displayed
        // forever even when the token was just plain wrong.
        localStatus: 'idle',
        peerStatus: 'idle',
        localError: null,
        peerError: null,
        hostname: '',
        // TCP blob ports learned from /api/peer/info on each side. 0 means
        // "TCP server disabled or not yet known"; protocol=tcp transfers
        // need a non-zero source-side port.
        localTcpPort: 0,
        peerTcpPort: 0,
        peerHostname: null,
        // NetCopy version reported by each side's /api/peer/info. Populated
        // on successful Connect; null until then. Helpful for "is the peer
        // running the same build as me" sanity checks during a release.
        localVersion: null,
        peerVersion: null,

        // ---- transfers + ws ---------------------------------------------
        transfers: [],          // [{ id, host, state, protocol, bytesDone, totalBytes, ... }]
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

        // Detail dialog: id of the transfer whose card the user clicked, or null
        // when no dialog is open. Reactive so the modal appears/disappears.
        selectedTransferId: null,
        // Performance modal (separate from the detail dialog so it doesn't crowd the
        // per-file table). When showPerformance is true a 2 s polling loop refreshes
        // localMetrics + peerMetrics from /api/metrics on each side. Closing the detail
        // dialog also closes this modal — the perf data is always "for this transfer".
        showPerformance: false,
        localMetrics: null,
        peerMetrics: null,
        metricsPollTimer: null,

        // ---- init -------------------------------------------------------
        init() {
            // Restore from localStorage where reasonable. Tokens are
            // intentionally NOT persisted to avoid leaving them on disk.
            const url = localStorage.getItem('netcopy.peerUrl');
            if (url) this.peerUrl = url;

            this.hostname = window.location.hostname || 'localhost';
        },

        // ---- connect local ----------------------------------------------
        // Symmetric with connectPeer: takes whatever's in the input field,
        // tries /api/peer/info, surfaces success / failure to the status pill.
        // Wired to BOTH the "Connect" button and the Enter key in the input.
        async connectLocal() {
            const t = (this.localTokenInput || '').trim();
            if (!t) {
                this.localToken = null;
                this.localOk = false;
                this.localStatus = 'idle';
                this.localError = null;
                this.closeWs();
                return;
            }
            this.localToken = t;
            this.localStatus = 'connecting';
            this.localError = null;
            try {
                const r = await fetch('/api/peer/info', {
                    headers: { 'X-NetCopy-Token': this.localToken }
                });
                if (r.ok) {
                    const info = await r.json();
                    this.localTcpPort = info.tcpPort || 0;
                    this.hostname = info.hostname || this.hostname;
                    this.localVersion = info.version || null;
                    this.localOk = true;
                    this.localStatus = 'ok';
                    this.openWs();
                    document.dispatchEvent(new CustomEvent('netcopy:local-ready'));
                } else {
                    this.localOk = false;
                    this.localStatus = 'error';
                    this.localError = describeHttpFailure(r);
                    this.closeWs();
                }
            } catch (e) {
                this.localOk = false;
                this.localStatus = 'error';
                this.localError = describeNetworkFailure(e);
                this.closeWs();
            }
        },

        // Legacy alias — older code paths may still refer to applyLocalToken /
        // checkLocal. Both forward to the new combined entry point.
        applyLocalToken() { return this.connectLocal(); },
        checkLocal() { return this.connectLocal(); },

        async connectPeer() {
            const url = (this.peerUrl || '').trim();
            const tok = (this.peerToken || '').trim();
            if (!url || !tok) {
                this.peerOk = false;
                this.peerStatus = 'idle';
                this.peerError = (!url && !tok)
                    ? null
                    : (!url ? 'peer URL required' : 'peer token required');
                this.closePeerWs();
                return;
            }
            localStorage.setItem('netcopy.peerUrl', this.peerUrl);
            this.peerStatus = 'connecting';
            this.peerError = null;
            try {
                const r = await fetch(this.normalisedPeerUrl() + '/api/peer/info', {
                    headers: { 'X-NetCopy-Token': tok }
                });
                if (r.ok) {
                    const info = await r.json();
                    this.peerTcpPort = info.tcpPort || 0;
                    this.peerHostname = info.hostname || null;
                    this.peerVersion = info.version || null;
                    this.peerOk = true;
                    this.peerStatus = 'ok';
                    this.openPeerWs();
                    document.dispatchEvent(new CustomEvent('netcopy:peer-ready'));
                } else {
                    this.peerOk = false;
                    this.peerStatus = 'error';
                    this.peerError = describeHttpFailure(r);
                    this.closePeerWs();
                }
            } catch (e) {
                this.peerOk = false;
                this.peerStatus = 'error';
                this.peerError = describeNetworkFailure(e);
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
        // Local + peer WS each open one wildcard subscription, which makes
        // every event for every transfer flow without per-transfer Subscribe
        // chatter. handleWsMessage is told which side an event came from so
        // newly-discovered transfers get tagged with the right host.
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
                // Wildcard subscribe: receive every event for every transfer this
                // side owns, including TransferRegistered / TransferDismissed for
                // discovery (no polling needed).
                this.ws.send(JSON.stringify({ type: 'Subscribe' }));
                // One-shot snapshot covers events we missed while disconnected
                // and seeds the store on first connect. apiLocal returns the
                // full TransferStatus list with per-file details.
                this._bootstrapSnapshot('local').catch(() => {});
            };
            this.ws.onclose = () => {
                this.wsConnected = false;
                this.scheduleReconnect();
            };
            this.ws.onerror = () => {
                // close handler will run after this.
                this.wsConnected = false;
            };
            this.ws.onmessage = (ev) => this.handleWsMessage(ev.data, 'local');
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
                this.peerWs.send(JSON.stringify({ type: 'Subscribe' }));
                this._bootstrapSnapshot('peer').catch(() => {});
            };
            this.peerWs.onclose = () => {
                this.peerWsConnected = false;
                this.schedulePeerReconnect();
            };
            this.peerWs.onerror = () => {
                this.peerWsConnected = false;
            };
            this.peerWs.onmessage = (ev) => this.handleWsMessage(ev.data, 'peer');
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

        // ---- snapshot bootstrap (replaces the old 5 s poller) ----------
        // Pulls /api/transfers from the given side once and merges the results.
        // Triggered on every (re)connect of the matching WS so we recover from
        // missed events without periodic polling. Idempotent: re-running it
        // just refreshes fields with the latest server state.
        async _bootstrapSnapshot(host) {
            try {
                const list = (host === 'peer')
                    ? await this.apiPeer('/api/transfers')
                    : await this.apiLocal('/api/transfers');
                if (Array.isArray(list)) this.mergeServerTransfers(list, host);
            } catch (_) { /* swallow — WS will deliver events as state changes */ }
        },

        // ---- WS event dispatch -----------------------------------------
        handleWsMessage(raw, host) {
            let evt;
            try { evt = JSON.parse(raw); } catch (_) { return; }
            if (!evt || !evt.type) return;

            // TransferDismissed must be handled before findOrCreateTransfer because
            // we WANT it to disappear, not get re-created.
            if (evt.type === 'TransferDismissed') {
                this.transfers = this.transfers.filter(x => x.id !== evt.transferId);
                if (this.selectedTransferId === evt.transferId) {
                    this.selectedTransferId = null;
                }
                return;
            }

            const id = evt.transferId;
            const t = this.findOrCreateTransfer(id);
            if (host && !t.host) t.host = host;
            switch (evt.type) {
                case 'TransferRegistered':
                    if (host) t.host = host;
                    if (evt.state) t.state = String(evt.state).toLowerCase();
                    if (evt.protocol) t.protocol = String(evt.protocol).toLowerCase();
                    if (evt.peerUrl) t.peerUrl = evt.peerUrl;
                    if (evt.totalBytes != null) t.totalBytes = evt.totalBytes;
                    if (evt.totalFiles != null) t.totalFiles = evt.totalFiles;
                    break;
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
                    // Merge live FileSnapshot fields (bytesDone / verifyBytesDone / state)
                    // from currentFiles into the per-file table the detail dialog renders.
                    // Without this, the dialog's badges never see verifyBytesDone — that
                    // field is only carried in TransferProgress.currentFiles, never in the
                    // GET /api/transfers snapshot — so the badge progress bar would freeze
                    // at the download phase's value while SHA-256 streams the file.
                    if (t.files && Array.isArray(evt.currentFiles)) {
                        for (const cf of evt.currentFiles) {
                            if (!cf || !cf.id) continue;
                            const row = t.files.find(x => x.id === cf.id);
                            if (!row) continue;
                            if (cf.bytesDone != null) row.bytesDone = cf.bytesDone;
                            if (cf.verifyBytesDone != null) row.verifyBytesDone = cf.verifyBytesDone;
                            if (cf.state) row.state = cf.state;
                        }
                    }
                    if (t.state !== 'paused') t.state = 'running';
                    break;
                case 'ChunkCompleted':
                    // bytesDone is also reported via TransferProgress; we
                    // only use this to keep current-file feedback fresh.
                    break;
                case 'FileCompleted':
                    t.filesDone = (t.filesDone || 0) + 1;
                    // Update the per-file row in t.files (used by the detail
                    // dialog) so a finished file flips to state=done with hash.
                    if (t.files && evt.fileId) {
                        const f = t.files.find(x => x.id === evt.fileId);
                        if (f) {
                            f.state = 'done';
                            f.bytesDone = f.size;
                            if (evt.hashHex) f.hashHex = evt.hashHex;
                        }
                    }
                    break;
                case 'FileSkipped':
                    t.filesDone = (t.filesDone || 0) + 1;
                    if (t.files && evt.fileId) {
                        const f = t.files.find(x => x.id === evt.fileId);
                        if (f) f.state = 'skipped';
                    }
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
                // null means "not known yet"; the next WS event or snapshot
                // will tag it once the owning side claims it.
                host: null,
                bytesDone: 0,
                totalBytes: 0,
                filesDone: 0,
                totalFiles: 0,
                currentThroughputBps: 0,
                avgThroughputBps: 0,
                currentFiles: [],
                // Per-file table for the detail dialog. Populated lazily by
                // openDetail() via GET /api/transfers/{id}; WS events keep it
                // in sync once loaded.
                files: null,
                createdAt: Date.now(),
                totalDurationMs: null,
                failureReason: null,
            };
            this.transfers.push(t);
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
        selectedTransfer() {
            if (!this.selectedTransferId) return null;
            return this.transfers.find(x => x.id === this.selectedTransferId) || null;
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
            // Optimistic removal so the card disappears immediately. The owning
            // host's TransferDismissed event will fire shortly and confirm —
            // either side that listens via wildcard will see it.
            this.transfers = this.transfers.filter(x => x.id !== id);
            if (this.selectedTransferId === id) this.selectedTransferId = null;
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

        // ---- detail dialog ---------------------------------------------
        async openDetail(id) {
            this.selectedTransferId = id;
            // Detail dialog itself doesn't need /api/metrics polling — that lives in
            // the separate Performance modal. We only fetch the per-file snapshot once.
            const t = this.transfers.find(x => x.id === id);
            if (!t) return;
            // Fetch the full TransferStatus once: backend returns the full per-file
            // table, which the WS TransferProgress events don't (they only carry
            // currentFiles, the actively-downloading subset). After this, WS events
            // keep individual files in sync via FileCompleted / FileSkipped handlers
            // above and TransferProgress for the totals.
            try {
                const path = `/api/transfers/${encodeURIComponent(id)}`;
                const status = (t.host === 'peer')
                    ? await this.apiPeer(path)
                    : await this.apiLocal(path);
                if (status && Array.isArray(status.files)) {
                    t.files = status.files.map(f => ({
                        id: f.id,
                        relPath: f.relPath,
                        size: f.size,
                        bytesDone: f.bytesDone,
                        state: f.state,
                        hashHex: f.hashHex,
                    }));
                }
                // Also refresh totals in case we missed events while disconnected.
                if (status) {
                    if (status.bytesDone != null && status.bytesDone >= (t.bytesDone || 0)) {
                        t.bytesDone = status.bytesDone;
                    }
                    if (status.totalBytes != null) t.totalBytes = status.totalBytes;
                    if (status.filesDone != null && status.filesDone >= (t.filesDone || 0)) {
                        t.filesDone = status.filesDone;
                    }
                    if (status.totalFiles != null) t.totalFiles = status.totalFiles;
                    // Per-chunk timings — null for terminal/lost jobs, populated for live
                    // ones. Seeds the Performance modal's "This transfer (chunks)" tile
                    // so it renders without waiting for the 2-second poll.
                    t.metrics = status.metrics || null;
                }
            } catch (_) { /* swallow — WS keeps the dialog mostly fresh anyway */ }
        },
        closeDetail() {
            this.selectedTransferId = null;
            // Closing the detail dialog also closes the perf modal (and stops its polling)
            // because the perf modal is always rendered for the selected transfer.
            this.closePerformance();
        },

        // ---- performance modal ------------------------------------------
        openPerformance() {
            if (!this.selectedTransferId) return; // no transfer selected → nothing to show
            this.showPerformance = true;
            this._startMetricsPoll();
        },
        closePerformance() {
            this.showPerformance = false;
            this._stopMetricsPoll();
        },

        // ---- host + per-job metrics polling (only while the perf modal is open) -----
        // Pulls THREE things every 2 s while the Performance modal is up:
        //   /api/metrics on local      → localMetrics  (host-wide CPU/RAM/disk)
        //   /api/metrics on peer       → peerMetrics
        //   /api/transfers/{id} on the OWNING host → t.metrics  (per-chunk timings:
        //                              sourceLatency / wireTime / persistTime / etc)
        //
        // The third probe is what populates the "This transfer (chunks)" tile —
        // backend has filled TransferStatus.metrics on every status snapshot for a
        // running job, but the WS event stream doesn't carry it (would be too chatty),
        // so the modal needs an explicit pull. Routed to t.host because the puller
        // (and therefore the metrics) lives on whichever side owns the job.
        _startMetricsPoll() {
            this._stopMetricsPoll();
            const tick = async () => {
                // Bail if the perf modal closed (or the whole detail dialog).
                if (!this.showPerformance || !this.selectedTransferId) return;
                const probes = [];
                if (this.localToken && this.localOk) {
                    probes.push(this.apiLocal('/api/metrics')
                        .then(m => { this.localMetrics = m; })
                        .catch(() => {}));
                }
                if (this.peerToken && this.peerOk) {
                    probes.push(this.apiPeer('/api/metrics')
                        .then(m => { this.peerMetrics = m; })
                        .catch(() => {}));
                }
                // Per-transfer chunk metrics from the owning host. Only running jobs
                // produce them (terminal jobs return null and the tile shows the
                // "only available while the transfer is running" fallback).
                const t = this.selectedTransfer();
                if (t) {
                    const path = `/api/transfers/${encodeURIComponent(t.id)}`;
                    const fetcher = (t.host === 'peer') ? this.apiPeer : this.apiLocal;
                    probes.push(fetcher.call(this, path)
                        .then(status => {
                            if (status && status.metrics) t.metrics = status.metrics;
                            else t.metrics = null;
                        })
                        .catch(() => {}));
                }
                await Promise.all(probes);
                if (this.showPerformance && this.selectedTransferId) {
                    this.metricsPollTimer = setTimeout(tick, 2000);
                }
            };
            tick();
        },
        _stopMetricsPoll() {
            if (this.metricsPollTimer) {
                clearTimeout(this.metricsPollTimer);
                this.metricsPollTimer = null;
            }
            this.localMetrics = null;
            this.peerMetrics = null;
        },

        mergeServerTransfers(list, host) {
            for (const s of list) {
                const t = this.findOrCreateTransfer(s.id);
                if (host) t.host = host;
                // Don't clobber WS-driven progress with stale data: only adopt
                // monotonic-or-newer fields. Lowercase the wire enums defensively
                // (older server builds emitted UPPERCASE).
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
                // Per-chunk metrics if the snapshot carried them — bootstrap ingest
                // path; the perf modal's tick refreshes them every 2 s afterwards.
                if (s.metrics !== undefined) t.metrics = s.metrics;
                // Keep the per-file table in sync if the dialog already loaded it.
                if (Array.isArray(s.files) && t.files) {
                    t.files = s.files.map(f => ({
                        id: f.id,
                        relPath: f.relPath,
                        size: f.size,
                        bytesDone: f.bytesDone,
                        state: f.state,
                        hashHex: f.hashHex,
                    }));
                }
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

/**
 * Like {@link formatBps} but renders zero / missing as an em-dash. Used in places where a
 * "0 B/s" string would be misleading (e.g., the detail dialog's avg field on a completed
 * transfer that had no measurable bytes pulled in its last session).
 */
function formatBpsOrDash(n) {
    if (n == null || isNaN(n) || n <= 0) return '—';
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

/** Render a duration in ms with adaptive units. Used by the Performance section. */
function formatMs(ms) {
    if (ms == null || isNaN(ms)) return '—';
    if (ms < 1) return '<1 ms';
    if (ms < 1000) return Math.round(ms) + ' ms';
    if (ms < 60_000) return (ms / 1000).toFixed(1) + ' s';
    const m = Math.floor(ms / 60_000);
    const s = Math.round((ms % 60_000) / 1000);
    return m + 'm ' + s + 's';
}

/** Render a 0..1 fraction as a percentage string with 1 decimal. */
function formatPct(p) {
    if (p == null || isNaN(p)) return '—';
    return (p * 100).toFixed(1) + '%';
}

/** Render a DurationStats snapshot as "p50 / p95 / max". */
function fmtStats(s) {
    if (!s) return '—';
    return 'p50: ' + formatMs(s.p50Ms) +
           ' · p95: ' + formatMs(s.p95Ms) +
           ' · max: ' + formatMs(s.maxMs);
}

/**
 * Maps a non-2xx Response to a short, human-friendly message for the status
 * pill / error text. Tries to be specific where it matters (401 = token,
 * 404 = URL points at the wrong server, 5xx = peer broken).
 */
function describeHttpFailure(resp) {
    if (!resp) return 'request failed';
    const code = resp.status;
    if (code === 401) return '401 — invalid token';
    if (code === 403) return '403 — forbidden';
    if (code === 404) return '404 — endpoint not found (check URL points at NetCopy)';
    if (code >= 500) return code + ' — peer server error';
    return code + ' — ' + (resp.statusText || 'request failed');
}

/**
 * Maps a fetch-rejection error (TypeError, AbortError, etc.) to a short
 * message. Browsers don't surface concrete TCP-level reasons (security
 * boundary), so we have to be vague — the message merely tells the user
 * "something below the HTTP layer broke". Most often it's CORS, an
 * unreachable host, or a wrong protocol (http vs https).
 */
function describeNetworkFailure(e) {
    const msg = (e && e.message) ? e.message : String(e);
    // The browser-spec lie: every fetch failure surfaces as "Failed to fetch"
    // / "Load failed" / "NetworkError" without further detail, regardless of
    // whether the host is unreachable, refused, CORS-blocked, or used the
    // wrong scheme. Translate to a hint covering the common causes.
    if (/failed to fetch|load failed|networkerror/i.test(msg)) {
        return 'unreachable (host down, wrong port, or http/https mismatch)';
    }
    return msg;
}

/**
 * Per-file detail-dialog badge progress (0–100). The badge background is a hard-stop
 * gradient driven by --progress; this picks the right denominator for each lifecycle:
 *   downloading → bytesDone / size  (blue fills as bytes land)
 *   verifying   → verifyBytesDone / size (gold fills as SHA-256 streams the partial)
 *   done / skipped → 100  (badge fully colored)
 *   pending / failed → 0
 */
function fileBadgeProgress(f) {
    if (!f) return 0;
    const sz = f.size || 0;
    const state = f.state || 'pending';
    if (state === 'done' || state === 'skipped') return 100;
    if (!sz) return 0;
    if (state === 'downloading') {
        return Math.min(100, Math.round((f.bytesDone || 0) * 100 / sz));
    }
    if (state === 'verifying') {
        return Math.min(100, Math.round((f.verifyBytesDone || 0) * 100 / sz));
    }
    return 0;
}

/** Compute "wire bytes per second" from a wireTime stats snapshot + per-chunk byte count.
 *  Useful for the Performance section: if this number is well below the link speed,
 *  source/fsync is the bottleneck; if it's close to the link, the wire is. */
function fmtWireRate(stats, bytesPerChunk) {
    if (!stats || !stats.p50Ms || !bytesPerChunk) return '—';
    const seconds = stats.p50Ms / 1000;
    if (seconds <= 0) return '—';
    const bps = bytesPerChunk / seconds;
    return formatBytes(bps) + '/s';
}
