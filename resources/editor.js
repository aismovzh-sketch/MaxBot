'use strict';

const $ = id => document.getElementById(id);
const state = { config: null, selected: null, preview: null, version: null, csrf: null, dirty: false, busy: false };
const names = { Text: 'Текст сообщения', Button: 'Кнопка с переходом', Link: 'Кнопка-ссылка' };
const icons = { Text: 'T', Button: '↳', Link: '↗' };

// User content is always inserted as text, never interpreted as HTML.
function node(tag, attributes = {}, ...children) {
    const element = document.createElement(tag);
    for (const [key, value] of Object.entries(attributes)) {
        if (key.startsWith('on')) element.addEventListener(key.slice(2), value);
        else if (value !== null && value !== undefined) element.setAttribute(key, value);
    }
    children.flat().forEach(child => {
        if (child !== null && child !== undefined) element.append(child instanceof Node ? child : document.createTextNode(String(child)));
    });
    return element;
}

function button(text, action, className = 'button secondary', attributes = {}) {
    return node('button', { type: 'button', class: className, onclick: action, ...attributes }, text);
}

function notice(text, kind = '') {
    const element = $('notice');
    element.className = `notice ${kind}`;
    element.textContent = text;
    element.hidden = !text;
}

function setBusy(busy) {
    state.busy = busy;
    $('bot-token').disabled = busy || !state.config;
    $('toggle-token').disabled = busy || !state.config;
    $('workspace').classList.toggle('busy', busy);
    $('workspace').setAttribute('aria-busy', String(busy));
    $('workspace').inert = busy;
    updateSaveState();
}

function updateSaveState() {
    $('save').disabled = state.busy || !state.config || !state.dirty;
    $('save').textContent = state.busy ? 'Сохранение и перезапуск…' : 'Сохранить и перезапустить';
    $('save-state').textContent = state.busy ? 'Применяем сценарий…' : state.dirty ? 'Есть несохранённые изменения' : 'Все изменения сохранены';
    $('save-state').classList.toggle('dirty', state.dirty);
}

function steps() { return state.config?.Steps || []; }
function selectedStep() { return steps().find(step => step.Id === state.selected); }
function stepLabel(step) {
    const number = steps().findIndex(candidate => candidate.Id === step.Id) + 1;
    const text = step.Items.find(item => item.Type === 'Text')?.Content?.trim();
    return `Шаг ${number}${text ? ` · ${text.slice(0, 35)}${text.length > 35 ? '…' : ''}` : ''}`;
}

function changed(fullRender = false) {
    state.dirty = true;
    updateSaveState();
    renderSteps();
    if (fullRender) renderEditor();
    renderPreview();
}

function renderSteps() {
    const container = $('steps');
    const scrollPosition = container.scrollLeft;
    container.replaceChildren(...steps().map((step, index) => {
        const title = node('span', { class: 'step-nav-title' }, `Шаг ${index + 1}`, index === 0 ? node('span', { class: 'start-badge' }, 'НАЧАЛО') : null);
        const snippet = step.Items.find(item => item.Type === 'Text')?.Content?.trim() || 'Добавьте сообщение';
        return append(button('', () => {
            state.selected = step.Id;
            state.preview = step.Id;
            renderAll();
        }, `step-nav${state.selected === step.Id ? ' active' : ''}`, {
            'aria-current': state.selected === step.Id ? 'step' : null,
            'aria-label': stepLabel(step)
        }),
            node('span', { class: 'step-number' }, String(index + 1).padStart(2, '0')),
            node('span', { class: 'step-nav-body' }, title, node('span', { class: 'step-snippet' }, snippet))
        );
    }));
    container.scrollLeft = scrollPosition;
    $('step-count').textContent = steps().length;
}

// Kept local to avoid extending built-in DOM prototypes.
function append(element, ...children) { element.append(...children); return element; }

function move(array, index, offset) {
    const target = index + offset;
    if (target < 0 || target >= array.length) return;
    [array[index], array[target]] = [array[target], array[index]];
    changed(true);
}

function tool(text, label, action, disabled = false, extraClass = '') {
    const element = button(text, action, `icon-button ${extraClass}`, { title: label, 'aria-label': label });
    element.disabled = disabled;
    return element;
}

function field(label, control, hint) {
    const wrapper = node('label', { class: 'field' }, node('span', {}, label), control);
    if (hint) wrapper.append(node('small', {}, hint));
    return wrapper;
}

function transitionSelect(item, index) {
    const select = node('select', { id: `next-${index}`, onchange: event => {
        if (event.target.value === '') delete item.NextStepId;
        else item.NextStepId = Number(event.target.value);
        changed();
    } });
    select.append(node('option', { value: '' }, item.Type === 'Button' ? 'Показать уведомление без перехода' : 'Без перехода после ответа'));
    steps().forEach(step => select.append(node('option', { value: step.Id }, stepLabel(step))));
    select.value = item.NextStepId === null || item.NextStepId === undefined ? '' : String(item.NextStepId);
    return select;
}

function renderEditor() {
    const step = selectedStep();
    if (!step) return;
    const index = steps().indexOf(step);
    const heading = node('div', { class: 'editor-heading' },
        node('div', {}, node('h2', {}, `Шаг ${index + 1}`), node('p', {}, index === 0 ? 'Начало диалога. Первое сообщение вашего бота.' : 'Настройте сообщение и действия на этом шаге.')),
        node('div', { class: 'step-tools' },
            tool('↑', 'Переместить шаг выше', () => move(steps(), index, -1), index === 0),
            tool('↓', 'Переместить шаг ниже', () => move(steps(), index, 1), index === steps().length - 1),
            tool('×', 'Удалить шаг', () => deleteStep(step), steps().length === 1, 'delete')));
    const elements = [heading];
    if (index !== 0) elements.push(node('div', { class: 'start-control' }, button('Сделать начальным шагом', () => {
        steps().splice(index, 1);
        steps().unshift(step);
        changed(true);
    }, 'text-button')));
    if (!step.Items.length) elements.push(node('div', { class: 'empty-items' }, 'Этот шаг пока пуст. Добавьте текст сообщения или кнопку ниже.'));
    step.Items.forEach((item, itemIndex) => elements.push(renderItem(step, item, itemIndex)));
    elements.push(node('div', { class: 'add-items' },
        button('＋ Текст', () => addItem('Text')),
        button('＋ Кнопка', () => addItem('Button')),
        button('＋ Ссылка', () => addItem('Link'))));
    $('step-editor').replaceChildren(...elements);
}

function renderItem(step, item, index) {
    const typeSelect = node('select', { onchange: event => {
        item.Type = event.target.value;
        delete item.Url;
        delete item.NextStepId;
        if (item.Type === 'Link') item.Url = '';
        changed(true);
    } });
    Object.entries(names).forEach(([value, name]) => typeSelect.append(node('option', { value }, name)));
    typeSelect.value = item.Type;
    const content = node(item.Type === 'Text' ? 'textarea' : 'input', {
        id: `content-${index}`, placeholder: item.Type === 'Text' ? 'Что бот скажет пользователю?' : 'Например, «Подробнее»',
        oninput: event => { item.Content = event.target.value; changed(); }
    });
    content.value = item.Content;
    const body = node('div', { class: 'item-body' }, field('Тип элемента', typeSelect),
        field(item.Type === 'Text' ? 'Сообщение бота' : 'Надпись на кнопке', content));
    if (item.Type === 'Link') {
        const url = node('input', { id: `url-${index}`, type: 'url', placeholder: 'https://example.ru',
            oninput: event => { item.Url = event.target.value; changed(); } });
        url.value = item.Url || '';
        body.append(field('Адрес сайта', url, 'Ссылка откроется у пользователя в браузере.'));
    } else {
        body.append(field(item.Type === 'Button' ? 'При нажатии перейти к' : 'После текстового ответа перейти к', transitionSelect(item, index),
            item.Type === 'Text' ? 'Необязательно. Выберите шаг, если ждёте ответ пользователя.' : 'Выберите следующий шаг или оставьте уведомление с текстом кнопки.'));
    }
    return node('article', { class: 'item-card' },
        node('div', { class: 'item-header' }, node('span', { class: 'item-type-icon', 'aria-hidden': 'true' }, icons[item.Type]),
            node('strong', {}, names[item.Type]), node('div', { class: 'step-tools' },
                tool('↑', 'Переместить элемент выше', () => move(step.Items, index, -1), index === 0),
                tool('↓', 'Переместить элемент ниже', () => move(step.Items, index, 1), index === step.Items.length - 1),
                tool('×', 'Удалить элемент', async () => {
                    if (item.Content.trim() && !await confirmAction('Удалить элемент?', 'Сообщение или кнопка будет удалена из этого шага.')) return;
                    step.Items.splice(index, 1);
                    changed(true);
                }, false, 'delete'))), body);
}

function addItem(type) {
    const step = selectedStep();
    if (!step) return;
    const item = { Type: type, Content: '' };
    if (type === 'Link') item.Url = '';
    step.Items.push(item);
    changed(true);
    $(`content-${step.Items.length - 1}`).focus();
}

function addStep() {
    let id = 1;
    const existing = new Set(steps().map(step => step.Id));
    while (existing.has(id)) id++;
    steps().push({ Id: id, Items: [{ Type: 'Text', Content: '' }] });
    state.selected = state.preview = id;
    changed(true);
    $('content-0').focus();
}

function confirmAction(title, description) {
    $('confirm-title').textContent = title;
    $('confirm-description').textContent = description;
    const dialog = $('confirm-dialog');
    dialog.returnValue = 'cancel';
    return new Promise(resolve => {
        dialog.addEventListener('close', () => resolve(dialog.returnValue === 'confirm'), { once: true });
        dialog.showModal();
    });
}

async function deleteStep(step) {
    if (steps().length === 1) return;
    const references = steps().filter(candidate => candidate !== step).flatMap(candidate => candidate.Items).filter(item => item.NextStepId === step.Id);
    const message = references.length ? `На этот шаг ведут переходы (${references.length}). Они тоже будут убраны. Изменения применятся после сохранения.` : 'Шаг будет удалён из сценария. Изменения применятся после сохранения.';
    if (!await confirmAction(`Удалить «Шаг ${steps().indexOf(step) + 1}»?`, message)) return;
    const index = steps().indexOf(step);
    references.forEach(item => delete item.NextStepId);
    steps().splice(index, 1);
    state.selected = state.preview = steps()[Math.min(index, steps().length - 1)].Id;
    changed(true);
    if (references.length) notice('Шаг удалён. Проверьте кнопки, которые вели на него: теперь они показывают уведомление без перехода.');
}

function renderPreview() {
    const step = steps().find(candidate => candidate.Id === state.preview) || selectedStep();
    const container = $('preview');
    container.replaceChildren(node('div', { class: 'chat-day' }, 'Сегодня'));
    if (!step) return;
    const texts = step.Items.filter(item => item.Type === 'Text').map(item => item.Content).filter(Boolean);
    if (texts.length) container.append(node('div', { class: 'message-bubble' }, texts.join('\n\n'), node('span', { class: 'message-time' }, '12:00')));
    const rows = step.Items.filter(item => item.Type !== 'Text');
    const buttons = node('div', { class: 'preview-buttons' });
    rows.forEach(item => buttons.append(button(`${item.Content || 'Новая кнопка'}${item.Type === 'Link' ? ' ↗' : ''}`, () => {
        if (item.Type === 'Link') {
            previewNotice(item.Url ? `Откроется сайт: ${item.Url}` : 'Добавьте адрес сайта в настройках кнопки.');
        } else if (item.NextStepId !== null && item.NextStepId !== undefined) {
            state.preview = item.NextStepId;
            renderPreview();
        } else previewNotice(item.Content || 'Уведомление с текстом кнопки');
    }, 'preview-button')));
    container.append(buttons);
    if (!texts.length && !rows.length) container.append(node('div', { class: 'preview-empty' }, 'Добавьте текст или кнопку, чтобы увидеть сообщение бота.'));
    const acceptsText = step.Items.some(item => item.Type === 'Text' && item.NextStepId !== null && item.NextStepId !== undefined);
    $('preview-text').disabled = !acceptsText;
    $('preview-send').disabled = !acceptsText;
    $('preview-text').placeholder = acceptsText ? 'Введите ответ для проверки…' : 'На этом шаге бот не ждёт текст';
    $('preview-caption').textContent = `Шаг ${steps().indexOf(step) + 1} из ${steps().length} · Демонстрация без отправки в MAX`;
}

function previewNotice(text) {
    $('preview').querySelector('.preview-notice')?.remove();
    $('preview').append(node('p', { class: 'preview-notice', role: 'status' }, text));
}

function renderAll() {
    renderSteps();
    renderEditor();
    renderPreview();
    updateSaveState();
    $('add-step').disabled = !state.config;
    $('reset-preview').disabled = !state.config;
}

function validationError() {
    if (/\s|[\x00-\x1f\x7f]/u.test(state.config.BotToken || '')) {
        return { message: 'Токен бота не должен содержать пробелы или переносы строк.', fieldId: 'bot-token' };
    }
    for (const [index, step] of steps().entries()) {
        const fail = (message, fieldId) => ({ message: `Шаг ${index + 1}: ${message}`, stepId: step.Id, fieldId });
        if (!step.Items.length) return fail('добавьте хотя бы один текст или кнопку.');
        if (step.Items.filter(item => item.Type !== 'Text').length > 30) return fail('допускается не больше 30 кнопок.');
        if (step.Items.filter(item => item.Type === 'Text' && item.NextStepId !== null && item.NextStepId !== undefined).length > 1) return fail('оставьте переход после ответа только у одного текста.');
        if (step.Items.filter(item => item.Type === 'Text').map(item => item.Content).join('\n\n').length > 4000) return fail('сократите общий текст до 4000 символов.');
        for (const [itemIndex, item] of step.Items.entries()) {
            if (!item.Content.trim()) return fail(item.Type === 'Text' ? 'введите сообщение бота.' : 'введите надпись на кнопке.', `content-${itemIndex}`);
            if (item.NextStepId !== null && item.NextStepId !== undefined && !steps().some(candidate => candidate.Id === item.NextStepId)) return fail('выберите существующий шаг для перехода.', `next-${itemIndex}`);
            if (item.Type === 'Link') {
                let valid = false;
                try { valid = /^https?:\/\//.test(item.Url) && Boolean(new URL(item.Url).hostname); } catch { /* Show the field error below. */ }
                if (!valid) return fail('введите полный адрес сайта, начиная с https:// или http://.', `url-${itemIndex}`);
            }
        }
    }
    return null;
}

async function fetchConfig() {
    const response = await fetch('/api/config', { cache: 'no-store', signal: AbortSignal.timeout(3000) });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Не удалось загрузить сценарий.');
    return data;
}

function acceptConfig(data) {
    state.config = data.config;
    $('bot-token').value = state.config.BotToken || '';
    $('bot-token').type = 'password';
    $('toggle-token').textContent = 'Показать';
    $('toggle-token').setAttribute('aria-pressed', 'false');
    state.version = data.version;
    state.csrf = data.csrfToken;
    if (!steps().some(step => step.Id === state.selected)) state.selected = steps()[0].Id;
    state.preview = state.selected;
}

async function waitForRestart(previousInstanceId) {
    const deadline = Date.now() + 30000;
    while (Date.now() < deadline) {
        await new Promise(resolve => setTimeout(resolve, 500));
        try {
            const data = await fetchConfig();
            if (!data.restarting && data.instanceId !== previousInstanceId) return data;
        } catch { /* The listener is briefly unavailable during restart. */ }
    }
    throw new Error('Служба не ответила после перезапуска. Изменения могли сохраниться. Проверьте запуск приложения и обновите страницу.');
}

async function load() {
    setBusy(true);
    try {
        let data = await fetchConfig();
        if (data.restarting) {
            notice('Служба перезапускается. Подождите несколько секунд…');
            data = await waitForRestart(data.instanceId);
        }
        acceptConfig(data);
        state.dirty = false;
        renderAll();
        notice(data.restartError || '', data.restartError ? 'error' : '');
    } catch (error) {
        notice(error.message || 'Нет соединения со службой.', 'error');
        $('notice').append(button('Повторить загрузку', load, 'text-button'));
    } finally { setBusy(false); }
}

async function save() {
    if (state.busy || !state.dirty) return;
    const invalid = validationError();
    if (invalid) {
        if (invalid.stepId !== undefined) state.selected = state.preview = invalid.stepId;
        renderAll();
        notice(invalid.message, 'error');
        if (invalid.fieldId) { $(invalid.fieldId).classList.add('invalid'); $(invalid.fieldId).focus(); }
        return;
    }
    setBusy(true);
    notice('Сохраняем сценарий и перезапускаем службу. Дождитесь сообщения о готовности…');
    try {
        const response = await fetch('/api/config', {
            method: 'PUT', headers: { 'Content-Type': 'application/json', 'X-CSRF-Token': state.csrf, 'If-Match': state.version },
            body: JSON.stringify(state.config), signal: AbortSignal.timeout(10000)
        });
        const accepted = await response.json();
        if (!response.ok) throw new Error(accepted.error || 'Не удалось сохранить сценарий.');
        const data = await waitForRestart(accepted.previousInstanceId);
        if (data.restartError) throw new Error(data.restartError);
        if (data.version !== accepted.version) throw new Error('После перезапуска загружена другая версия. Обновите страницу и проверьте сценарий.');
        acceptConfig(data);
        state.dirty = false;
        renderAll();
        notice('Сценарий сохранён. Служба и бот перезапущены с новыми настройками.', 'success');
    } catch (error) {
        notice(error.name === 'TimeoutError' ? 'Служба не ответила вовремя. Проверьте её состояние перед повторным сохранением.' : error.message || 'Соединение прервано. Проверьте, запущена ли служба.', 'error');
    } finally { setBusy(false); }
}

$('bot-token').addEventListener('input', event => {
    state.config.BotToken = event.target.value.trim();
    event.target.classList.remove('invalid');
    state.dirty = true;
    updateSaveState();
});
$('toggle-token').addEventListener('click', () => {
    const show = $('bot-token').type === 'password';
    $('bot-token').type = show ? 'text' : 'password';
    $('toggle-token').textContent = show ? 'Скрыть' : 'Показать';
    $('toggle-token').setAttribute('aria-pressed', String(show));
});
$('add-step').addEventListener('click', addStep);
$('save').addEventListener('click', save);
$('reset-preview').addEventListener('click', () => { state.preview = steps()[0].Id; renderPreview(); });
$('preview-form').addEventListener('submit', event => {
    event.preventDefault();
    if (!$('preview-text').value.trim()) return;
    const step = steps().find(candidate => candidate.Id === state.preview);
    const next = step?.Items.find(item => item.Type === 'Text' && item.NextStepId !== null && item.NextStepId !== undefined)?.NextStepId;
    if (next !== undefined && next !== null) {
        state.preview = next;
        $('preview-text').value = '';
        renderPreview();
    }
});
window.addEventListener('beforeunload', event => {
    if (state.dirty) { event.preventDefault(); event.returnValue = ''; }
});

load();
