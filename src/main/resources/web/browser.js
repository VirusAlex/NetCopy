/* NetCopy - dual-pane file browser. Each panel is an independent
 * navigator over either the local /api/browse-local or the peer
 * /api/browse endpoint. The Copy buttons open the transfer modal,
 * implemented as part of the same Alpine component because it shares
 * state (selection + roots) with the panels.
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
            sourceRootIdx: 0,
            sourcePaths: [],         // relative paths inside source root
            targetRootIdx: 0,
            targetRoots: [],
            targetSubdir: '',
            protocol: 'tcp',
            conflictPolicy: 'skip',
            overwriteConfirm: false,
            fileParallelism: 4,
            chunksPerFile: 8,
            error: null,
            submitting: false,
        },

        init() {
            // Wire panels to network helpers.
            this.local.fetcher = (path) => Alpine.store('app').apiLocal(path);
            this.peer.fetcher  = (path) => Alpine.store('app').apiPeer(path);
            this.local.endpoint = '/api/browse-local';
            this.peer.endpoint  = '/api/browse';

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
            return Alpine.store('app').localOk &&
                   Alpine.store('app').peerOk &&
                   this.local.selection.length > 0;
        },
        canCopyToLocal() {
            return Alpine.store('app').localOk &&
                   Alpine.store('app').peerOk &&
                   this.peer.selection.length > 0;
        },

        openModal(direction) {
            const src = direction === 'toPeer' ? this.local : this.peer;
            const dst = direction === 'toPeer' ? this.peer  : this.local;
            this.modal.direction = direction;
            this.modal.sourceRootIdx = src.rootIdx;
            this.modal.sourcePaths = src.selectedRelPaths();
            this.modal.summary = `${this.modal.sourcePaths.length} item(s) from ` +
                                 (src.roots[src.rootIdx] || 'root#' + src.rootIdx);
            this.modal.targetRootIdx = dst.rootIdx;
            this.modal.targetRoots = dst.roots.slice();
            const today = new Date().toISOString().slice(0, 10);
            this.modal.targetSubdir = `from-${Alpine.store('app').hostname || 'host'}/${today}`;
            this.modal.overwriteConfirm = false;
            this.modal.error = null;
            this.modal.submitting = false;
            this.modal.open = true;
        },

        closeModal() {
            this.modal.open = false;
        },

        canSubmit() {
            const m = this.modal;
            if (m.submitting) return false;
            if (!m.sourcePaths.length) return false;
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
                // 1. Build manifest on the source side.
                const manifestReq = {
                    rootIdx: m.sourceRootIdx,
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
                const transferReq = {
                    sourcePeerUrl: buildOnPeer ? store.normalisedPeerUrl()
                                               : window.location.origin,
                    sourcePeerToken: buildOnPeer ? store.peerToken : store.localToken,
                    manifestId: manifest.manifestId,
                    protocol: m.protocol,
                    targetRootIdx: m.targetRootIdx,
                    targetSubdir: m.targetSubdir,
                    conflictPolicy: m.conflictPolicy,
                    parallelism: {
                        files: m.fileParallelism,
                        chunksPerFile: m.chunksPerFile,
                    },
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

                store.drawerOpen = true;
                this.closeModal();
            } catch (e) {
                m.error = e.message || String(e);
            } finally {
                m.submitting = false;
            }
        },
    };
}

function makePanel(side) {
    return {
        side,
        endpoint: '',
        fetcher: null,
        roots: [],
        rootIdx: 0,
        path: '',
        crumbs: [],
        entries: [],
        selection: [],          // [{ name, type, size, mtime, fullRel }]
        loading: false,
        error: null,

        get crumbsRecomputed() {
            return this.path ? this.path.split('/').filter(Boolean) : [];
        },

        async discoverRoots() {
            // We don't have a /api/peer/info contract guaranteed yet, so
            // probe rootIdx=0..7 and keep what answers 200. This avoids
            // hardcoding labels.
            const found = [];
            for (let i = 0; i < 8; i++) {
                try {
                    const r = await this.fetcher(`${this.endpoint}?root=${i}&path=`);
                    if (r && (r.root || r.rootIdx === i)) {
                        found.push(r.root || `root#${i}`);
                    } else {
                        break;
                    }
                } catch (e) {
                    // first failure terminates probing.
                    break;
                }
            }
            this.roots = found.length ? found : ['root#0'];
            if (this.rootIdx >= this.roots.length) this.rootIdx = 0;
        },

        async refresh() {
            this.loading = true;
            this.error = null;
            try {
                const url = `${this.endpoint}?root=${this.rootIdx}&path=${encodeURIComponent(this.path)}`;
                const data = await this.fetcher(url);
                this.entries = (data && data.entries) ? data.entries.slice() : [];
                this.entries.sort((a, b) => {
                    if ((a.type === 'dir') !== (b.type === 'dir')) {
                        return a.type === 'dir' ? -1 : 1;
                    }
                    return a.name.localeCompare(b.name);
                });
                this.crumbs = this.path ? this.path.split('/').filter(Boolean) : [];
                // Drop selection items that no longer exist in this view.
                const visible = new Set(this.entries.map(e => this._key(e)));
                this.selection = this.selection.filter(s => visible.has(this._keyByName(s.name, s.type)));
            } catch (e) {
                this.error = e.message || String(e);
                this.entries = [];
            } finally {
                this.loading = false;
            }
        },

        _key(e)               { return e.type + ':' + e.name; },
        _keyByName(name, t)   { return t + ':' + name; },

        goPath(p) {
            this.path = p || '';
            this.selection = [];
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
        },
        toggleAll(checked) {
            if (checked) {
                this.selection = this.entries.map(e => ({
                    name: e.name, type: e.type, size: e.size, mtime: e.mtime,
                }));
            } else {
                this.selection = [];
            }
        },
        allSelected() {
            return this.entries.length > 0 && this.selection.length === this.entries.length;
        },

        selectedRelPaths() {
            // Manifest API expects relative paths from root. For dirs we
            // append a trailing slash (T2 contract uses both
            // "movies/big.mkv" and "docs/").
            return this.selection.map(s => {
                const base = this.path ? (this.path + '/') : '';
                const rel = base + s.name;
                return s.type === 'dir' ? (rel.endsWith('/') ? rel : rel + '/') : rel;
            });
        },
    };
}
