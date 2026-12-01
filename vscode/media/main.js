// The Multi Server view: toolbar and table. The extension host talks to the daemon.
(function () {
    const vscode = acquireVsCodeApi();
    const body = document.getElementById('rows');
    const warning = document.getElementById('warning');
    let rows = [];
    let selectedId = null;

    const active = row => ['building', 'starting', 'running'].includes(row.state);
    const enabled = {
        start: row => !active(row),
        startBranch: () => true,
        restart: active,
        stop: active,
        browse: row => !!row.url,
        log: row => !!row.consoleLog,
        debug: row => !!row.debugPort,
    };

    const selected = () => rows.find(row => row.id === selectedId);

    function note(row) {
        if (row.error) return String(row.error).split(/\r?\n/)[0];
        return row.stale ? String(row.staleReason || 'stale') : '';
    }

    function updateButtons() {
        const row = selected();
        document.querySelectorAll('button[data-row]').forEach(button => {
            button.disabled = !row || !enabled[button.dataset.row](row);
        });
    }

    function render() {
        body.textContent = '';
        rows.forEach(row => {
            const tr = document.createElement('tr');
            if (row.id === selectedId) tr.classList.add('selected');
            tr.classList.add('state-' + row.state);
            if (row.stale) tr.classList.add('stale');
            const cells = [
                row.server,
                row.branch ? row.branch + (row.worktree ? '  (worktree)' : '') : '',
                row.state,
                row.url || '',
                row.debugPort || '',
                note(row),
            ];
            cells.forEach((text, c) => {
                const td = document.createElement('td');
                td.textContent = text;
                if (c === 2) td.classList.add('state');
                if (c === 5) {
                    td.classList.add('note');
                    td.title = row.error || text;
                }
                tr.appendChild(td);
            });
            tr.addEventListener('click', () => {
                selectedId = row.id;
                Array.from(body.children).forEach((other, i) => other.classList.toggle('selected', rows[i].id === selectedId));
                updateButtons();
            });
            tr.addEventListener('dblclick', () => {
                if (row.url) vscode.postMessage({ type: 'browse', row });
            });
            body.appendChild(tr);
        });
        document.getElementById('empty').hidden = rows.length > 0;
        updateButtons();
    }

    document.querySelectorAll('button[data-row]').forEach(button => button.addEventListener('click', () => {
        const row = selected();
        if (row) vscode.postMessage({ type: button.dataset.row, row });
    }));
    document.querySelectorAll('button[data-all]').forEach(button => button.addEventListener('click', () => {
        vscode.postMessage({ type: button.dataset.all });
    }));
    document.getElementById('emptyEdit').addEventListener('click', e => {
        e.preventDefault();
        vscode.postMessage({ type: 'edit' });
    });

    window.addEventListener('message', event => {
        const m = event.data;
        if (m.type !== 'rows') return;
        rows = m.rows;
        if (!selected()) selectedId = null;
        warning.hidden = !m.warning;
        warning.textContent = m.warning || '';
        render();
    });

    updateButtons();
    vscode.postMessage({ type: 'ready' });
})();
