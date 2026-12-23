'use strict';
(() => {
    const dialog = document.getElementById('clear-data-dialog');
    const confirmButton = document.getElementById('clear-data-confirm');
    const cancelButton = document.getElementById('clear-data-cancel');
    let clearing = false;
    document.getElementById('clear-data').addEventListener('click', () => {
        if (!state.busy && state.config) dialog.showModal();
    });
    cancelButton.addEventListener('click', () => { if (!clearing) dialog.close(); });
    dialog.addEventListener('cancel', event => { if (clearing) event.preventDefault(); });
    confirmButton.addEventListener('click', async () => {
        if (!dialog.open || state.busy || !state.config || clearing) return;
        clearing = true; confirmButton.disabled = cancelButton.disabled = true; setBusy(true);
        try {
            const response = await fetch('/api/data/clear', {
                method:'POST', headers:{'Content-Type':'application/json','X-Editor-Sid':editorSid,'X-CSRF-Token':state.csrf},
                body:JSON.stringify({confirmation:'CLEAR_ALL_DATA'}), signal:AbortSignal.timeout(30000)
            });
            const result = await response.json();
            if (!response.ok || result.cleared !== true) throw new Error(result.error || 'Не удалось подтвердить очистку данных.');
            state.previewAddress = null; state.previewService = null; state.previewAddressBusy = false; state.previewAddressManual = false;
            state.preview = steps()[0].Id;
            previewRequestVersion++; renderPreview(); dialog.close();
            notice('Все данные удалены. Настройки и сценарий сохранены. Новые диалоги начнутся с первого шага.','success');
        } catch (error) {
            notice(error.name === 'TimeoutError' ? 'Ответ службы не получен. Проверьте список заявок перед повторной очисткой.' : error.message || 'Не удалось очистить данные.','error');
        } finally {
            clearing = false; confirmButton.disabled = cancelButton.disabled = false; setBusy(false);
        }
    });
})();
