/* NetCopy - dual-pane file browser. Each panel is an independent
 * navigator that lists BOTH the host's shared roots (read-only export
 * surface, served by /api/browse) and its receive roots (writable
 * incoming surface, served by /api/browse-local). The Copy buttons
 * open the transfer modal, implemented as part of the same Alpine
 * component because it shares state (selection + roots) with the
 * panels.
 *
 * Root model
 * ----------
 * panel.roots is an array of { kind, idx, name } where:
 *   - kind: 'shared' | 'receive'
 *   - idx:  the original index in that kind's list on the host
 *           (this is what /api/browse and /api/browse-local accept)
 *   - name: human-readable path returned by the corresponding endpoint
 *
 * panel.rootIdx is the index in panel.roots[] (NOT the kind-specific
 * idx). To talk to the backend we look up roots[rootIdx] and dispatch
 * by .kind. shared roots are listed first so the dropdown groups them
 * visually before receive roots.
 *
 * Transfer constraints (this PR)
 * ------------------------------
 * The /api/manifest endpoint currently always resolves rootIdx through
 * the shared-roots table on the source side. So for a Copy operation
 * we require:
 *   - source root: kind === 'shared' (the read-only export)
 *   - target root: kind === 'receive' (the writable surface)
 * The Copy buttons stay disabled if the active root in the source
 * panel is a receive root, and the modal target dropdown only lists
 * receive roots from the destination side.
 */

function dualBrowser() {
    return {
        // --- panels ----------------------------------------------------
        local: makePanel('local'),
        peer:  makePanel('peer'),

        // --- modal -----------------------------------------------------
        modal: {
            open: false,
            direction: 'toPeer',     // 'toPeer' | 'toLocal'
            summary: '',
            sourceRootIdx: 0,        // backend-side shared idx (kind=shared)
            sourceBaseSubdir: '',    // user's source-side breadcrumb (panel.path) — sent as
                                     // manifest.baseSubdir so entry relPaths drop this prefix
            sourcePaths: [],         // file/dir names relative to sourceBaseSubdir
            targetRootIdx: 0,        // index inside modal.targetRoots[]
            targetRoots: [],         // [{ kind:'receive', idx, name }, ...]
            targetSubdir: '',
            protocol: 'tcp',
            conflictPolicy: 'skip',
            overwriteConfirm: false,
            fileParallelism: 4,
            chunksPerFile: 8,
            error: null,
            submitting: false,
            // v0.3.1+ pre-flight numbers populated when the modal opens:
            //   selectionBytes — sum from the source panel's selectedBytes
            //   selectionFiles — count from the source panel's selectedFiles
            //   targetFree     — { usable, total } for the currently-selected
            //                    targetRoot (refetched on root change). null
            //                    until first fetch returns.
            selectionBytes: 0,
            selectionFiles: 0,
            targetFree: null,
        },

        init() {
            // Wire panels to network helpers. Each panel uses a single
            // fetcher (apiLocal or apiPeer); the panel itself dispatches
            // between /api/browse (shared) and /api/browse-local
            // (receive) based on the selected root's kind. The optional
            // second arg lets POST endpoints (/api/browse/stats) reuse the
            // same fetcher as a GET, just with options.
            this.local.fetcher = (path, opts) => Alpine.store('app').apiLocal(path, opts);
            this.peer.fetcher  = (path, opts) => Alpine.store('app').apiPeer(path, opts);

            // Refresh on credentials becoming valid.
            document.addEventListener('netcopy:local-ready', () => {
                this.local.discoverRoots().then(() => this.local.refresh());
            });
            document.addEventListener('netcopy:peer-ready', () => {
                this.peer.discoverRoots().then(() => this.peer.refresh());
            });

            if (Alpine.store('app').localOk) {
                this.local.discoverRoots().then(() => this.local.refresh());
            }
            if (Alpine.store('app').peerOk) {
                this.peer.discoverRoots().then(() => this.peer.refresh());
            }
        },

        canCopyToPeer() {
            // Source = local panel. Must have a shared root selected
            // (manifest is built on the source via /api/manifest, which
            // resolves through sharedRoots).
            return Alpine.store('app').localOk &&
                   Alpine.store('app').peerOk &&
                   this.local.selection.length > 0 &&
                   this._activeKind(this.local) === 'shared' &&
                   this._hasReceiveRoot(this.peer);
        },
        canCopyToLocal() {
            // Source = peer panel. Same rule, mirrored.
            return Alpine.store('app').localOk &&
                   Alpine.store('app').peerOk &&
                   this.peer.selection.length > 0 &&
                   this._activeKind(this.peer) === 'shared' &&
                   this._hasReceiveRoot(this.local);
        },

        _activeKind(panel) {
            const r = panel.roots[panel.rootIdx];
            return r ? r.kind : null;
        },
        _hasReceiveRoot(panel) {
            return panel.roots.some(r => r.kind === 'receive');
        },

        openModal(direction) {
            const src = direction === 'toPeer' ? this.local : this.peer;
            const dst = direction === 'toPeer' ? this.peer  : this.local;

            // Source-side validation: must be a shared root for this PR
            // (see file header comment about manifest resolution).
            const srcRoot = src.roots[src.rootIdx];
            if (!srcRoot || srcRoot.kind !== 'shared') {
                this.modal.error = 'source must be a shared root (read-only export)';
                this.modal.direction = direction;
                this.modal.sourcePaths = [];
                this.modal.summary = '';
                this.modal.targetRoots = [];
                this.modal.targetRootIdx = 0;
                this.modal.open = true;
                this.modal.submitting = false;
                return;
            }

            this.modal.direction = direction;
            // Backend rootIdx is the shared-table index, not the
            // panel.roots[] index.
            this.modal.sourceRootIdx = srcRoot.idx;
            this.modal.sourceBaseSubdir = src.path || '';
            this.modal.sourcePaths = src.selectedRelPaths();
            this.modal.summary = `${this.modal.sourcePaths.length} item(s) from ` +
                                 (srcRoot.name || 'root#' + srcRoot.idx) +
                                 ' (shared)';

            // Target dropdown: receive roots only.
            this.modal.targetRoots = dst.roots.filter(r => r.kind === 'receive');
            this.modal.targetRootIdx = 0;

            // Default target = wherever the user has actually navigated to in
            // the destination panel. If they're at the root, leave the field
            // blank so files land directly in the receive root. They can edit
            // either way before submitting.
            this.modal.targetSubdir = dst.path || '';
            this.modal.overwriteConfirm = false;
            this.modal.error = null;
            this.modal.submitting = false;
            // Carry the source panel's already-aggregated stats into the modal so the
            // pre-flight panel ("about to transfer X bytes; free space on target = Y")
            // is populated immediately on open. recomputeSelectionStats fires on every
            // toggle, so the source numbers are always current.
            this.modal.selectionBytes = src.selectedBytes || 0;
            this.modal.selectionFiles = src.selectedFiles || 0;
            // Whichever destination panel is on the OTHER side already has rootFree for
            // its currently-shown root. If the modal lets the user pick a different
            // target root, refetchTargetFree() updates this on change.
            this.modal.targetFree = dst.rootFree || null;
            this.modal.open = true;
            this.refetchTargetFree();
        },

        /**
         * Re-fetches free space for the currently-selected target root (which may differ
         * from the destination panel's currently-displayed root). Hits /api/browse on the
         * destination side at root=targetRoots[idx].idx with no path, just to read the
         * rootFree field. Soft-fails — if the request bombs we leave the previous value
         * (or null) and the modal just doesn't show the pre-flight strip.
         */
        async refetchTargetFree() {
            const tgt = this.modal.targetRoots[this.modal.targetRootIdx];
            if (!tgt) { this.modal.targetFree = null; return; }
            const dst = this.modal.direction === 'toPeer' ? this.peer : this.local;
            try {
                const data = await dst.fetcher(`/api/browse-local?root=${tgt.idx}&path=`);
                this.modal.targetFree = (data && data.rootFree) ? data.rootFree : null;
            } catch (_) { /* swallow — pre-flight strip just won't show */ }
        },

        closeModal() {
            this.modal.open = false;
        },

        canSubmit() {
            const m = this.modal;
            if (m.submitting) return false;
            if (!m.sourcePaths.length) return false;
            if (!m.targetRoots.length) return false;
            if (m.targetRootIdx < 0 || m.targetRootIdx >= m.targetRoots.length) return false;
            if (m.conflictPolicy === 'overwrite' && !m.overwriteConfirm) return false;
            if (!m.fileParallelism || m.fileParallelism < 1) return false;
            if (!m.chunksPerFile || m.chunksPerFile < 1) return false;
            return true;
        },

        async submitTransfer() {
            const m = this.modal;
            const store = Alpine.store('app');
            m.submitting = true;
            m.error = null;
            try {
                // Resolve target backend idx (kind=receive guaranteed
                // because targetRoots is filtered).
                const targetEntry = m.targetRoots[m.targetRootIdx];
                if (!targetEntry || targetEntry.kind !== 'receive') {
                    throw new Error('target must be a receive root');
                }

                // 1. Build manifest on the source side.
                const manifestReq = {
                    rootIdx: m.sourceRootIdx,
                    baseSubdir: m.sourceBaseSubdir,
                    paths: m.sourcePaths,
                };
                const buildOnPeer = (m.direction === 'toLocal');
                const manifest = await (buildOnPeer
                    ? store.apiPeer('/api/manifest', { method: 'POST', body: JSON.stringify(manifestReq) })
                    : store.apiLocal('/api/manifest', { method: 'POST', body: JSON.stringify(manifestReq) }));

                if (!manifest || !manifest.manifestId) {
                    throw new Error('manifest response missing manifestId');
                }

                // 2. POST /api/transfers on the *target* (the host that
                //    receives bytes). The target host pulls from the
                //    source identified by sourcePeerUrl/sourcePeerToken.
                //
                // For protocol=tcp we also need to tell the target which
                // TCP port the source's BlobTcpServer is listening on
                // (the source's HTTP URL doesn't carry that). If direction
                // is toLocal, source is the peer, so we send peerTcpPort;
                // toPeer means source is us, so we send our localTcpPort.
                // For protocol=http the field is ignored on the backend.
                const sourceTcpPort = (m.direction === 'toLocal')
                    ? (store.peerTcpPort || 0)
                    : (store.localTcpPort || 0);

                if (m.protocol === 'tcp' && !sourceTcpPort) {
                    throw new Error('selected TCP protocol but the source-side '
                        + 'TCP port is not known (server has it disabled, or peer info '
                        + 'hasn\'t loaded). Pick HTTP, or restart the server with '
                        + '--tcp-port <port>.');
                }

                const transferReq = {
                    sourcePeerUrl: buildOnPeer ? store.normalisedPeerUrl()
                                               : window.location.origin,
                    sourcePeerToken: buildOnPeer ? store.peerToken : store.localToken,
                    sourcePeerTcpPort: sourceTcpPort,
                    // Inline the full manifest object — the target host has
                    // no copy of it. Sending only manifestId triggers the
                    // backend's id-only fallback which builds an EMPTY
                    // manifest with zero entries; the transfer then "starts"
                    // and immediately has nothing to do, leaving the job
                    // stuck visually-active forever.
                    manifest: manifest,
                    protocol: m.protocol,
                    targetRootIdx: targetEntry.idx,
                    targetSubdir: m.targetSubdir,
                    conflictPolicy: m.conflictPolicy,
                    parallelism: {
                        files: m.fileParallelism,
                        chunksPerFile: m.chunksPerFile,
                    },
                    // v0.4.0+ backend requires this flag echoed in the body when conflict
                    // policy is "overwrite" — UI checkbox alone is no longer enough. We send
                    // exactly what the user ticked; for any other policy the field is ignored.
                    acknowledgeOverwrite:
                        m.conflictPolicy === 'overwrite' && m.overwriteConfirm === true,
                };

                const targetCall = (m.direction === 'toPeer')
                    ? store.apiPeer('/api/transfers',  { method: 'POST', body: JSON.stringify(transferReq) })
                    : store.apiLocal('/api/transfers', { method: 'POST', body: JSON.stringify(transferReq) });

                const result = await targetCall;
                if (!result || !result.transferId) {
                    throw new Error('transfer response missing transferId');
                }

                // Seed a transfer card so the user sees activity even
                // before the first WS event lands.
                const t = store.findOrCreateTransfer(result.transferId);
                t.protocol = m.protocol;
                t.state = result.state || 'running';
                t.totalBytes = manifest.totalBytes || 0;
                t.totalFiles = manifest.totalFiles || 0;
                // toPeer creates the transfer on the peer (peer is the
                // puller); toLocal creates it locally. Tag accordingly so
                // pause/resume/cancel hit the right node.
                t.host = (m.direction === 'toPeer') ? 'peer' : 'local';

                store.drawerOpen = true;
                this.closeModal();
            } catch (e) {
                m.error = e.message || String(e);
            } finally {
                m.submitting = false;
            }
        },

        // Dropdown label helper (used from index.html).
        rootLabel(r) {
            if (!r) return '';
            const tag = r.kind === 'shared' ? '  (shared, r/o)' : '  (receive)';
            return (r.name || `root#${r.idx}`) + tag;
        },

        /**
         * Cross-panel match indicator for row highlighting. Returns one of:
         *   'match-same'       — file: same (name, size, mtime) exists on the OTHER
         *                        panel's current view → subtle green
         *   'match-mtime-diff' — file: same (name, size) but different mtime → subtle
         *                        yellow (might be the same content with drifted mtime)
         *                      — dir:  a directory with the same name exists on the
         *                        other side → subtle yellow (we can't compare recursive
         *                        size/mtime cheaply, so name-only is the strongest
         *                        signal we offer here; v0.3.3+)
         *   null               — no useful match
         *
         * Same-directory comparison only: navigate both panels into the matching folder
         * to see tints. Hash-based comparison stays out of scope.
         *
         * @param side  'local' | 'peer' — which panel the row belongs to
         * @param e     entry being rendered
         */
        matchClass(side, e) {
            if (!e) return null;
            const other = side === 'local' ? this.peer : this.local;
            if (!other) return null;
            if (e.type === 'dir') {
                // Dir mtime is non-recursive (only triggers on add/remove of immediate
                // children) and the listing has no recursive size, so any "deeper" check
                // would require a fs-walk we don't want to fire on every browse. Yellow
                // tint = "a folder with this name exists on the other side; open both
                // to compare contents."
                return other.dirMatch(e.name) ? 'match-mtime-diff' : null;
            }
            if (e.type !== 'file') return null;
            const m = other.fileMatch(e.name);
            if (!m) return null;
            if (m.size !== e.size) return null;
            return (m.mtime === e.mtime) ? 'match-same' : 'match-mtime-diff';
        },
    };
}

/** Deterministic type bucket: dirs first, files second, symlinks (and anything
 *  unknown) last. Mirrors the server's BrowseRoutes.typeOrder so the client view
 *  starts in the same grouping the server returned. */
function _typeOrder(t) {
    if (t === 'dir') return 0;
    if (t === 'file') return 1;
    return 2;
}

function makePanel(side) {
    return {
        side,
        fetcher: null,
        // roots: [{ kind:'shared'|'receive', idx:Number, name:String }, ...]
        // shared first, then receive.
        roots: [],
        // Index into roots[] (NOT the backend-side idx).
        rootIdx: 0,
        path: '',
        crumbs: [],
        entries: [],
        selection: [],          // [{ name, type, size, mtime, fullRel }]
        loading: false,
        error: null,

        // ----- Sort + filter state (v0.4.1+) -----
        // sortBy chooses the in-group ordering (within "dirs first, files second,
        // symlinks last" — that grouping is non-negotiable for the file-manager
        // UX). sortDir flips it. filterText is a substring match on entry name.
        // All three persist while the panel stays on the same path; filterText
        // resets on navigation, sort* persists across navigations within the
        // panel session.
        sortBy: 'name',         // 'name' | 'type' | 'size' | 'mtime'
        sortDir: 'asc',         // 'asc' | 'desc'
        filterText: '',

        get crumbsRecomputed() {
            return this.path ? this.path.split('/').filter(Boolean) : [];
        },

        /**
         * Computed view: entries filtered by `filterText` (case-insensitive
         * substring match on `name`) and ordered by `sortBy`/`sortDir` within
         * the type-grouping (dirs → files → symlinks). Recomputed every render
         * — fine at typical N=100-200 entries; would need memoisation only at
         * 10k+. Selection / select-all / match-highlight all key off entry
         * identity (name+type), so filtering doesn't lose them.
         */
        displayEntries() {
            let arr = this.entries;
            const q = (this.filterText || '').toLowerCase();
            if (q) {
                arr = arr.filter(e => e && e.name && e.name.toLowerCase().includes(q));
            }
            arr = arr.slice().sort((a, b) => this._compareEntries(a, b));
            return arr;
        },

        _compareEntries(a, b) {
            const aT = _typeOrder(a && a.type);
            const bT = _typeOrder(b && b.type);
            if (aT !== bT) return aT - bT;
            let cmp;
            switch (this.sortBy) {
                case 'type':
                    cmp = (a.type || '').localeCompare(b.type || '');
                    break;
                case 'size':
                    // Dirs / symlinks have no meaningful size; treat as 0 so
                    // they rank below the smallest real file in size-asc.
                    cmp = (a.size || 0) - (b.size || 0);
                    break;
                case 'mtime':
                    cmp = (a.mtime || 0) - (b.mtime || 0);
                    break;
                default:
                    cmp = (a.name || '').localeCompare(b.name || '');
            }
            // Stable tie-break by name so two entries with equal size/mtime
            // don't shuffle on every sort flip.
            if (cmp === 0 && this.sortBy !== 'name') {
                cmp = (a.name || '').localeCompare(b.name || '');
            }
            return this.sortDir === 'desc' ? -cmp : cmp;
        },

        /** Click on a column header. Same column → flip direction; different
         *  column → switch to that column ascending. */
        setSort(col) {
            if (this.sortBy === col) {
                this.sortDir = this.sortDir === 'asc' ? 'desc' : 'asc';
            } else {
                this.sortBy = col;
                this.sortDir = 'asc';
            }
        },

        /** Glyph for the column header. Empty string for inactive columns. */
        sortIndicator(col) {
            if (this.sortBy !== col) return '';
            return this.sortDir === 'asc' ? ' ▲' : ' ▼';
        },

        /** Clear the filter — wired to the × button and the Esc key. */
        clearFilter() {
            this.filterText = '';
        },

        async discoverRoots() {
            // We don't have a /api/peer/info contract yet, so probe
            // rootIdx=0..7 against both /api/browse (shared) and
            // /api/browse-local (receive) and keep what answers 200.
            // shared roots are emitted first so they group at the top
            // of the dropdown.
            const shared = await this._probeKind('shared', '/api/browse');
            const receive = await this._probeKind('receive', '/api/browse-local');

            // Try to keep the user's prior selection across re-discover
            // (e.g. token rotation). Match by (kind, idx) first.
            const prev = this.roots[this.rootIdx];
            const next = shared.concat(receive);
            this.roots = next.length ? next : [];

            if (prev) {
                const keep = this.roots.findIndex(r => r.kind === prev.kind && r.idx === prev.idx);
                this.rootIdx = keep >= 0 ? keep : 0;
            } else {
                this.rootIdx = 0;
            }
        },

        async _probeKind(kind, endpoint) {
            const out = [];
            for (let i = 0; i < 8; i++) {
                try {
                    const r = await this.fetcher(`${endpoint}?root=${i}&path=`);
                    // Endpoints respond with { root, entries, ... }.
                    // Treat any 2xx with a recognisable shape as "this
                    // root exists".
                    if (r && (r.root || r.rootIdx === i || Array.isArray(r.entries))) {
                        out.push({
                            kind,
                            idx: i,
                            name: r.root || `root#${i}`,
                        });
                    } else {
                        break;
                    }
                } catch (e) {
                    // First failure (typically 404 "no such root")
                    // terminates probing for this kind.
                    break;
                }
            }
            return out;
        },

        async refresh() {
            this.loading = true;
            this.error = null;
            try {
                const r = this.roots[this.rootIdx];
                if (!r) {
                    this.entries = [];
                    this.crumbs = [];
                    return;
                }
                const endpoint = r.kind === 'shared' ? '/api/browse' : '/api/browse-local';
                const url = `${endpoint}?root=${r.idx}&path=${encodeURIComponent(this.path)}`;
                const data = await this.fetcher(url);
                this.entries = (data && data.entries) ? data.entries.slice() : [];
                this.entries.sort((a, b) => {
                    if ((a.type === 'dir') !== (b.type === 'dir')) {
                        return a.type === 'dir' ? -1 : 1;
                    }
                    return a.name.localeCompare(b.name);
                });
                this.crumbs = this.path ? this.path.split('/').filter(Boolean) : [];
                // v0.3.1+: capture root free-space so the panel header can show "Free: X / Y"
                // without requiring the user to open the Performance modal.
                this.rootFree = (data && data.rootFree) ? data.rootFree : null;
                // Drop selection items that no longer exist in this view.
                const visible = new Set(this.entries.map(e => this._key(e)));
                this.selection = this.selection.filter(s => visible.has(this._keyByName(s.name, s.type)));
                // Refresh selection-stats display after navigation (selection may have shrunk).
                this.recomputeSelectionStats();
            } catch (e) {
                this.error = e.message || String(e);
                this.entries = [];
            } finally {
                this.loading = false;
            }
        },

        _key(e)               { return e.type + ':' + e.name; },
        _keyByName(name, t)   { return t + ':' + name; },

        // ---------- selection stats (v0.3.1+) -------------------------------
        // Cached per-path aggregate { files, bytes }. Populated lazily on selection
        // change via POST /api/browse/stats; key = (rootIdx + ':' + path + '/' + name).
        // The cache survives breadcrumb navigation but is invalidated on root change
        // (see onRootChange below) — different mountpoint, same name might mean a
        // different file.
        statsCache: {},
        // Aggregate of currently-selected items, recomputed by recomputeSelectionStats.
        selectedFiles: 0,
        selectedBytes: 0,
        // Free space on the filesystem hosting the current root, populated from
        // /api/browse's rootFree field. null until first refresh completes.
        rootFree: null,

        async recomputeSelectionStats() {
            if (!this.selection.length) {
                this.selectedFiles = 0;
                this.selectedBytes = 0;
                return;
            }
            // Build the list of relative-to-current-path names. Match the selectedRelPaths
            // contract — file names without the breadcrumb prefix.
            const items = this.selection.map(s => ({
                name: s.name,
                type: s.type,
                key:  this._cacheKey(s.name),
            }));
            const missing = items.filter(it => this.statsCache[it.key] === undefined);
            if (missing.length > 0) {
                // Fetch stats for the missing entries. The endpoint accepts a single
                // batch so we don't fan out N requests per click.
                try {
                    const resp = await this._fetchStats(missing.map(it => it.name));
                    if (resp && Array.isArray(resp.perPath)) {
                        for (const row of resp.perPath) {
                            const key = this._cacheKey(row.path);
                            // Files with a per-path "error" field are cached as zeros so
                            // we don't keep asking on every click.
                            this.statsCache[key] = {
                                files: row.files || 0,
                                bytes: row.bytes || 0,
                            };
                        }
                    }
                } catch (_) { /* swallow — display falls back to "selection counts" */ }
            }
            // Sum cached values.
            let f = 0, b = 0;
            for (const it of items) {
                const c = this.statsCache[it.key];
                if (c) { f += c.files; b += c.bytes; }
                else if (it.type === 'file') {
                    // File entry already has size from the directory listing — use it as a
                    // fallback if the stats fetch missed it.
                    const e = this.entries.find(x => x.type === 'file' && x.name === it.name);
                    if (e && typeof e.size === 'number') { f += 1; b += e.size; }
                }
            }
            this.selectedFiles = f;
            this.selectedBytes = b;
        },

        _cacheKey(name) {
            // Cache key includes root + breadcrumb so the same name in two different
            // directories doesn't collide, and a change of root invalidates everything.
            const r = (this.roots[this.rootIdx] || {});
            return (r.kind || '?') + '#' + (r.idx ?? '?') + ':' + (this.path || '') + '/' + name;
        },

        async _fetchStats(paths) {
            const r = (this.roots[this.rootIdx] || {});
            if (!r.kind || r.idx == null) return null;
            const body = {
                rootIdx: r.idx,
                kind: r.kind,
                baseSubdir: this.path || '',
                paths,
            };
            return this.fetcher('/api/browse/stats',
                { method: 'POST', body: JSON.stringify(body) });
        },

        // Called from the root <select> @change handler. Switching
        // roots resets path and selection (different mountpoint).
        onRootChange() {
            this.path = '';
            this.selection = [];
            // Different mountpoint → previously-cached file/byte counts may not apply.
            this.statsCache = {};
            this.selectedFiles = 0;
            this.selectedBytes = 0;
            this.rootFree = null;
            // Filter is per-directory ergonomically; clear it on root change.
            // Sort preference persists — user's chosen ordering applies to the
            // new root too.
            this.filterText = '';
            this.refresh();
        },

        goPath(p) {
            this.path = p || '';
            this.selection = [];
            // Stale filter from a different folder is rarely what the user wants
            // when they navigate; reset it.
            this.filterText = '';
            this.refresh();
        },
        goCrumb(idx) {
            const parts = this.crumbs.slice(0, idx + 1);
            this.goPath(parts.join('/'));
        },
        goUp() {
            if (!this.path) return;
            const parts = this.path.split('/').filter(Boolean);
            parts.pop();
            this.goPath(parts.join('/'));
        },

        onRowClick(ev, e) {
            // Plain click toggles selection (Total Commander style:
            // checkbox is the precise control, but the row should also
            // be clickable). Ignore clicks that originated on the
            // checkbox itself (handled there with @click.stop).
            if (ev.target && ev.target.tagName === 'INPUT') return;
            this.toggleOne(e, !this.isSelected(e));
        },
        onRowDblClick(e) {
            if (e.type === 'dir') {
                this.goPath(this.path ? this.path + '/' + e.name : e.name);
            }
        },

        isSelected(e) {
            return this.selection.some(s => s.name === e.name && s.type === e.type);
        },
        toggleOne(e, checked) {
            if (checked) {
                if (!this.isSelected(e)) {
                    this.selection.push({
                        name: e.name,
                        type: e.type,
                        size: e.size,
                        mtime: e.mtime,
                    });
                }
            } else {
                this.selection = this.selection.filter(s => !(s.name === e.name && s.type === e.type));
            }
            this.recomputeSelectionStats();
        },
        toggleAll(checked) {
            // Operate on the FILTERED view: "select all" with an active filter
            // should select what's visible, not silently include hidden entries.
            // Likewise unchecking removes only the visible ones — selections
            // made while the filter was off survive a temporary filter session.
            const visible = this.displayEntries();
            if (checked) {
                for (const e of visible) {
                    if (!this.isSelected(e)) {
                        this.selection.push({
                            name: e.name, type: e.type, size: e.size, mtime: e.mtime,
                        });
                    }
                }
            } else {
                const visKeys = new Set(visible.map(e => e.type + ':' + e.name));
                this.selection = this.selection.filter(
                    s => !visKeys.has(s.type + ':' + s.name));
            }
            this.recomputeSelectionStats();
        },
        allSelected() {
            // True iff every currently-visible entry is in the selection. Empty
            // view ⇒ checkbox is unchecked (nothing to select).
            const visible = this.displayEntries();
            if (visible.length === 0) return false;
            for (const e of visible) {
                if (!this.isSelected(e)) return false;
            }
            return true;
        },

        // Lazy by-type index over the panel's entries, used by dualBrowser.matchClass
        // to highlight cross-panel matches. Rebuilt on the first lookup after
        // this.entries is replaced — `_indexedEntries` is the identity guard.
        // O(N) build, O(1) lookups thereafter; a typical render with 200 files in
        // each panel does one rebuild per panel and 200 lookups per side, so
        // sub-millisecond. Files and dirs live in separate maps because the match
        // rules differ (dirs match by name only, files by name+size+mtime).
        _entryIndex: null,
        _indexedEntries: null,
        _ensureIndex() {
            if (this._entryIndex == null || this._indexedEntries !== this.entries) {
                const files = new Map();
                const dirs = new Map();
                for (const e of this.entries) {
                    if (!e) continue;
                    if (e.type === 'file') files.set(e.name, e);
                    else if (e.type === 'dir') dirs.set(e.name, e);
                }
                this._entryIndex = { files, dirs };
                this._indexedEntries = this.entries;
            }
            return this._entryIndex;
        },
        fileMatch(name) {
            return this._ensureIndex().files.get(name) || null;
        },
        dirMatch(name) {
            return this._ensureIndex().dirs.get(name) || null;
        },

        selectedRelPaths() {
            // Returns paths RELATIVE TO THE CURRENT PANEL BREADCRUMB (this.path), not to
            // the shared root. The baseSubdir field on the manifest request carries the
            // breadcrumb so the source side can re-glue the absolute path. The receiver
            // writes files relative to the same baseless paths — dropping
            // "Media/file.mkv" under /share/Media into /incoming/file.mkv instead of
            // /incoming/Media/file.mkv (which is what users expect when they've explicitly
            // navigated INTO Media before clicking Copy).
            return this.selection.map(s => {
                return s.type === 'dir' ? (s.name + '/') : s.name;
            });
        },
    };
}
