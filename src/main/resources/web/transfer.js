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
            const call = (t.host === 'peer')
                ? store.apiPeer(`/api/transfers/${encodeURIComponent(t.id)}/${kind}`, { method: 'POST' })
                : store.apiLocal(`/api/transfers/${encodeURIComponent(t.id)}/${kind}`, { method: 'POST' });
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
            const pct = (f.size && f.bytesDone)
                ? ` ${Math.round(f.bytesDone * 100 / f.size)}%` : '';
            return `${f.relPath}${pct}${more}`;
        },
    };
}
