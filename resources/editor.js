'use strict';

const $ = id => document.getElementById(id);
const state = { config: null, selected: null, preview: null, previewService: null, version: null, csrf: null, dirty: false, busy: false };
let actionModes = new WeakMap();
let registrationTimer;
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
    $('services-editor').inert = busy || !state.config;
    $('add-service').disabled = busy || !state.config;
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
function services() { return state.config?.Services || []; }
function hasValue(value) { return value !== undefined && value !== null; }
function actionMode(item) { return actionModes.get(item) || (hasValue(item.ServiceId) ? 'service' : hasValue(item.NextStepId) ? 'step' : 'none'); }
function priceText(value) { return String(value ?? '').replace('.', ','); }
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
            state.previewService = null;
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
        delete item.ServiceId;
        changed();
    } });
    select.append(node('option', { value: '' }, 'Выберите шаг…'));
    steps().forEach(step => select.append(node('option', { value: step.Id }, stepLabel(step))));
    select.value = item.NextStepId === null || item.NextStepId === undefined ? '' : String(item.NextStepId);
    return select;
}

function actionFields(item, index) {
    const mode = actionMode(item);
    const action = node('select', { id: `action-${index}`, onchange: event => {
        actionModes.set(item, event.target.value);
        delete item.NextStepId;
        delete item.ServiceId;
        changed(true);
    } });
    action.append(node('option', { value: 'none' }, item.Type === 'Button' ? 'Показать уведомление' : 'Без действия после ответа'),
        node('option', { value: 'step' }, 'Перейти к шагу'), node('option', { value: 'service' }, 'Выбрать услугу'));
    action.value = mode;
    const result = [field(item.Type === 'Button' ? 'Действие при нажатии' : 'Действие после текстового ответа', action)];
    if (mode === 'step') result.push(field('Следующий шаг', transitionSelect(item, index)));
    if (mode === 'service') {
        const select = node('select', { id: `service-${index}`, onchange: event => {
            delete item.NextStepId;
            if (event.target.value === '') delete item.ServiceId;
            else item.ServiceId = Number(event.target.value);
            changed();
        } });
        select.append(node('option', { value: '' }, services().length ? 'Выберите услугу…' : 'Сначала добавьте услугу в справочник'));
        services().forEach(service => select.append(node('option', { value: service.Id }, `${service.Name || 'Без названия'} · ${priceText(service.Price)}`)));
        select.value = hasValue(item.ServiceId) ? String(item.ServiceId) : '';
        result.push(field('Услуга', select, 'Бот покажет название, цену и кнопку «Заказать еще раз».'));
    }
    return result;
}

function renderServices() {
    $('service-count').textContent = services().length;
    $('services-list').replaceChildren(...services().map(service => {
        const name = node('input', { id: `service-name-${service.Id}`, placeholder: 'Например, Консультация',
            oninput: event => { service.Name = event.target.value; changed(true); } });
        name.value = service.Name;
        // Keep decimal prices as text from the API all the way to the JSON request.
        const price = node('input', { id: `service-price-${service.Id}`, inputmode: 'decimal', placeholder: '0,00',
            oninput: event => { service.Price = event.target.value.replace(',', '.'); changed(true); } });
        price.value = priceText(service.Price);
        return node('div', { class: 'service-row' }, field('Название услуги', name), field('Цена', price),
            tool('×', `Удалить услугу ${service.Name || 'без названия'}`, async () => {
                const referenced = steps().some(step => step.Items.some(item => item.ServiceId === service.Id));
                if (referenced) { notice('Эта услуга используется в сценарии. Сначала измените действия, которые выбирают её.', 'error'); return; }
                if (!await confirmAction('Удалить услугу?', `Услуга «${service.Name || 'Без названия'}» будет удалена из справочника.`)) return;
                services().splice(services().indexOf(service), 1);
                if (state.previewService === service.Id) state.previewService = null;
                changed(true);
                renderServices();
            }, false, 'delete'));
    }));
    if (!services().length) $('services-list').append(node('p', { class: 'services-empty' }, 'Услуг пока нет. Добавьте первую услугу с названием и ценой.'));
}

function addService() {
    let id = 1;
    while (services().some(service => service.Id === id)) id++;
    services().push({ Id: id, Name: '', Price: '0' });
    renderServices();
    changed(true);
    $(`service-name-${id}`).focus();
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
        delete item.ServiceId;
        actionModes.delete(item);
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
        body.append(...actionFields(item, index));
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
    state.previewService = null;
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
    references.forEach(item => { delete item.NextStepId; actionModes.delete(item); });
    steps().splice(index, 1);
    state.selected = state.preview = steps()[Math.min(index, steps().length - 1)].Id;
    state.previewService = null;
    changed(true);
    if (references.length) notice('Шаг удалён. Проверьте кнопки, которые вели на него: теперь они показывают уведомление без перехода.');
}

function renderPreview() {
    const step = steps().find(candidate => candidate.Id === state.preview) || selectedStep();
    const container = $('preview');
    container.replaceChildren(node('div', { class: 'chat-day' }, 'Сегодня'));
    const service = services().find(candidate => candidate.Id === state.previewService);
    if (service) {
        container.append(node('div', { class: 'message-bubble' }, `оплатите услугу ${service.Name || 'Без названия'} ${String(service.Price ?? '')}`),
            node('div', { class: 'preview-buttons' }, button('Заказать еще раз', () => {
                state.previewService = null;
                state.preview = steps()[0].Id;
                renderPreview();
            }, 'preview-button')));
        $('preview-text').disabled = $('preview-send').disabled = true;
        $('preview-text').placeholder = 'Выберите «Заказать еще раз»';
        $('preview-caption').textContent = 'Выбор услуги · Демонстрация без отправки в MAX';
        return;
    }
    if (!step) return;
    const texts = step.Items.filter(item => item.Type === 'Text').map(item => item.Content).filter(Boolean);
    if (texts.length) container.append(node('div', { class: 'message-bubble' }, texts.join('\n\n'), node('span', { class: 'message-time' }, '12:00')));
    const rows = step.Items.filter(item => item.Type !== 'Text');
    const buttons = node('div', { class: 'preview-buttons' });
    rows.forEach(item => buttons.append(button(`${item.Content || 'Новая кнопка'}${item.Type === 'Link' ? ' ↗' : ''}`, () => {
        if (item.Type === 'Link') {
            previewNotice(item.Url ? `Откроется сайт: ${item.Url}` : 'Добавьте адрес сайта в настройках кнопки.');
        } else if (hasValue(item.ServiceId)) {
            state.previewService = item.ServiceId;
            renderPreview();
        } else if (item.NextStepId !== null && item.NextStepId !== undefined) {
            state.preview = item.NextStepId;
            renderPreview();
        } else previewNotice(item.Content || 'Уведомление с текстом кнопки');
    }, 'preview-button')));
    container.append(buttons);
    if (!texts.length && !rows.length) container.append(node('div', { class: 'preview-empty' }, 'Добавьте текст или кнопку, чтобы увидеть сообщение бота.'));
    const acceptsText = step.Items.some(item => item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId)));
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
    renderServices();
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
    for (const service of services()) {
        if (!service.Name.trim() || service.Name.length > 3900) return { message: 'Укажите название услуги длиной до 3900 символов.', fieldId: `service-name-${service.Id}` };
        const price = String(service.Price ?? '');
        const significantDigits = price.replace('.', '').replace(/^0+/, '').length || 1;
        if (!/^\d+(?:\.\d+)?$/.test(price) || significantDigits > 29 || (price.split('.')[1]?.length || 0) > 28) {
            return { message: `Услуга «${service.Name}»: укажите неотрицательную цену, до 29 значащих цифр и до 28 знаков после запятой.`, fieldId: `service-price-${service.Id}` };
        }
    }
    for (const [index, step] of steps().entries()) {
        const fail = (message, fieldId) => ({ message: `Шаг ${index + 1}: ${message}`, stepId: step.Id, fieldId });
        if (!step.Items.length) return fail('добавьте хотя бы один текст или кнопку.');
        if (step.Items.filter(item => item.Type !== 'Text').length > 30) return fail('допускается не больше 30 кнопок.');
        if (step.Items.filter(item => item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId))).length > 1) return fail('оставьте действие после ответа только у одного текста.');
        if (step.Items.filter(item => item.Type === 'Text').map(item => item.Content).join('\n\n').length > 4000) return fail('сократите общий текст до 4000 символов.');
        for (const [itemIndex, item] of step.Items.entries()) {
            if (hasValue(item.NextStepId) && hasValue(item.ServiceId)) return fail('выберите либо следующий шаг, либо услугу.', `action-${itemIndex}`);
            if (actionMode(item) === 'service' && !services().some(service => service.Id === item.ServiceId)) return fail('выберите услугу из справочника.', `service-${itemIndex}`);
            if (actionMode(item) === 'step' && !hasValue(item.NextStepId)) return fail('выберите следующий шаг.', `next-${itemIndex}`);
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
    renderRegistration(data.webhookRegistration);
    state.config.Services ||= [];
    actionModes = new WeakMap();
    state.previewService = null;
    $('bot-token').value = state.config.BotToken || '';
    $('bot-token').type = 'password';
    $('toggle-token').textContent = 'Показать';
    $('toggle-token').setAttribute('aria-pressed', 'false');
    state.version = data.version;
    state.csrf = data.csrfToken;
    if (!steps().some(step => step.Id === state.selected)) state.selected = steps()[0].Id;
    state.preview = state.selected;
}

function renderRegistration(status) {
    clearTimeout(registrationTimer);
    const element = $('webhook-registration');
    element.textContent = status?.message || 'Статус регистрации webhook недоступен.';
    element.className = status?.state === 'error' ? 'registration-error' : status?.state === 'registered' ? 'registration-success' : '';
    if (status && ['pending', 'registering'].includes(status.state)) {
        registrationTimer = setTimeout(async () => {
            try { renderRegistration((await fetchConfig()).webhookRegistration); }
            catch { registrationTimer = setTimeout(() => renderRegistration(status), 2000); }
        }, 1500);
    }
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
        if (invalid.fieldId) {
            if (invalid.fieldId.startsWith('service-name-') || invalid.fieldId.startsWith('service-price-')) $('services-editor').open = true;
            $(invalid.fieldId).classList.add('invalid'); $(invalid.fieldId).focus();
        }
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
$('add-service').addEventListener('click', addService);
$('save').addEventListener('click', save);
$('reset-preview').addEventListener('click', () => { state.previewService = null; state.preview = steps()[0].Id; renderPreview(); });
$('preview-form').addEventListener('submit', event => {
    event.preventDefault();
    if (!$('preview-text').value.trim()) return;
    const step = steps().find(candidate => candidate.Id === state.preview);
    const action = step?.Items.find(item => item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId)));
    if (action) {
        if (hasValue(action.ServiceId)) state.previewService = action.ServiceId;
        else state.preview = action.NextStepId;
        $('preview-text').value = '';
        renderPreview();
    }
});
window.addEventListener('beforeunload', event => {
    if (state.dirty) { event.preventDefault(); event.returnValue = ''; }
});

load();
