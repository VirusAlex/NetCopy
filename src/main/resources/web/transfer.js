/* NetCopy - drawer/transfer card actions. The drawer rendering itself is
 * driven by Alpine.store('app').transfers (populated by app.js). This
 * component owns only the user-action handlers (pause/resume/cancel)
 * plus a few card-local formatters.
 */

function transferDrawer() {
    return {
        async pause(t)  { await this._action(t, 'pause');  },
        async resume(t) { await this._action(t, 'resume'); },
        async cancel(t) {
            if (!confirm('Cancel this transfer? Partial files remain on disk for resume.')) return;
            await this._action(t, 'cancel');
        },

        async _action(t, kind) {
            const store = Alpine.store('app');
            // The transfer's puller lives on whichever node created it.
            // pause/resume/cancel must reach THAT node — calling the
            // wrong side returns 404 because the id only exists on the
            // owner. Default to local for legacy entries with no tag.
            const path = `/api/transfers/${encodeURIComponent(t.id)}/${kind}`;
            const opts = { method: 'POST' };
            if (kind === 'resume') {
                // On JVM restart the engine no longer has the source-side token in
                // memory (we never persist tokens). Hand it back so the puller can
                // re-authenticate to the source. The puller pulls FROM the side
                // that ISN'T t.host, so the token to send is the OTHER side's:
                //   t.host === 'local'  → puller=local, source=peer  → peerToken
                //   t.host === 'peer'   → puller=peer,  source=local → localToken
                const tokenForSource = (t.host === 'peer') ? store.localToken : store.peerToken;
                if (tokenForSource) {
                    opts.body = JSON.stringify({ peerToken: tokenForSource });
                }
            }
            const call = (t.host === 'peer')
                ? store.apiPeer(path,  opts)
                : store.apiLocal(path, opts);
            try {
                await call;
                // Optimistic state update; WS will overwrite shortly.
                if (kind === 'pause')  t.state = 'paused';
                if (kind === 'resume') t.state = 'running';
                if (kind === 'cancel') t.state = 'cancelled';
            } catch (e) {
                alert(`Failed to ${kind} transfer: ${e.message || e}`);
            }
        },

        percent(t) {
            if (!t.totalBytes) return 0;
            return Math.min(100, Math.round((t.bytesDone || 0) * 100 / t.totalBytes));
        },

        currentFileLabel(t) {
            if (!t.currentFiles || !t.currentFiles.length) return '';
            const f = t.currentFiles[0];
            const more = t.currentFiles.length > 1
                ? ` (+${t.currentFiles.length - 1} more)` : '';
            // While verifying, show how far through the SHA-256 pass we are (0..100 %)
            // so the user doesn't think the transfer hung — multi-GiB hashes can take
            // ~80–160 s on HDD and used to look static.
            if (f.state === 'verifying') {
                if (f.size && f.verifyBytesDone != null) {
                    const pct = Math.min(100, Math.round((f.verifyBytesDone || 0) * 100 / f.size));
                    return `verifying ${f.relPath} · ${pct}%${more}`;
                }
                return `verifying ${f.relPath}${more}`;
            }
            const pct = (f.size && f.bytesDone)
                ? ` ${Math.round(f.bytesDone * 100 / f.size)}%` : '';
            return `${f.relPath}${pct}${more}`;
        },

        // Convenience: any actively-downloading file is verifying when its
        // state is 'verifying'. Used by the active-card template to swap the
        // throughput line for a "verifying integrity..." indicator.
        isVerifying(t) {
            return Array.isArray(t.currentFiles)
                && t.currentFiles.some(f => f.state === 'verifying');
        },
    };
}
