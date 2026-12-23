'use strict';

const $ = id => document.getElementById(id);
const editorSid = new URLSearchParams(window.location.search).get('sid') || '';
const state = { config: null, selected: null, preview: null, previewService: null, previewAddress: null, previewAddressBusy: false, previewAddressManual: false, version: null, csrf: null, dirty: false, busy: false };
let actionModes = new WeakMap();
let previewRequestVersion = 0;
let registrationTimer;
let serviceAreaWindow = null;
const extraSettings = [['service-city', 'City'], ['yookassa-shop-id', 'YooKassaShopId'], ['yookassa-secret-key', 'YooKassaSecretKey'], ['yookassa-return-url', 'YooKassaReturnUrl']];
$('orders-link').href = '/orders?sid=' + encodeURIComponent(editorSid);
const names = { Text: 'Текст сообщения', Button: 'Кнопка с переходом', Link: 'Кнопка-ссылка', Address: 'Адрес' };
const icons = { Text: 'T', Button: '↳', Link: '↗', Address: '⌖' };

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
    $('clear-data').disabled = busy || !state.config;
    $('service-area-enabled').disabled = busy || !state.config;
    $('service-area-link').setAttribute('aria-disabled', String(busy || !state.config));
    $('geocoding-provider').disabled = busy || !state.config;
    $('bot-token').disabled = busy || !state.config;
    $('toggle-token').disabled = busy || !state.config;
    for (const id of ['dadata-api-key', 'dadata-secret-key', 'toggle-dadata-api-key', 'toggle-dadata-secret-key', 'yandex-api-key', 'toggle-yandex-api-key']) $(id).disabled = busy || !state.config;
    for (const [id] of extraSettings) $(id).disabled = busy || !state.config;
    for (const id of ['toggle-yookassa-secret-key', 'yookassa-vat-code', 'yookassa-tax-system']) $(id).disabled = busy || !state.config;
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
function renderServiceArea() {
    const area = state.config.ServiceArea || {Enabled:false,RadiusMeters:5000};
    $('service-area-enabled').checked = area.Enabled === true;
    const center = Number.isFinite(area.CenterLatitude) && Number.isFinite(area.CenterLongitude)
        ? `Центр: ${area.CenterLatitude.toFixed(6)}, ${area.CenterLongitude.toFixed(6)}` : 'Центр не выбран';
    $('service-area-summary').textContent = `${center} · радиус ${Number(area.RadiusMeters || 5000).toLocaleString('ru-RU')} м`;
}
$('service-area-link').href = '/service-area?sid=' + encodeURIComponent(editorSid);
$('service-area-link').addEventListener('click', event => {
    event.preventDefault();
    if (state.busy || !state.config) return;
    serviceAreaWindow = window.open($('service-area-link').href, 'max-service-area', 'width=1100,height=820,resizable=yes,scrollbars=yes');
    if (!serviceAreaWindow) notice('Разрешите всплывающее окно для выбора зоны обслуживания.', 'error');
    else {
        serviceAreaWindow.focus();
        serviceAreaWindow.postMessage({type:'service-area:init',area:state.config.ServiceArea || {Enabled:false,RadiusMeters:5000},mapsKey:state.config.YandexMapsApiKey || '',city:state.config.City || ''},location.origin);
    }
});
$('service-area-enabled').addEventListener('change', event => {
    state.config.ServiceArea = {...(state.config.ServiceArea || {RadiusMeters:5000}),Enabled:event.target.checked};
    state.dirty = true; updateSaveState();
});
window.addEventListener('message', event => {
    if (event.origin !== location.origin || !serviceAreaWindow || event.source !== serviceAreaWindow || !state.config) return;
    if (event.data?.type === 'service-area:ready') {
        event.source.postMessage({type:'service-area:init',area:state.config.ServiceArea || {Enabled:false,RadiusMeters:5000},mapsKey:state.config.YandexMapsApiKey || '',city:state.config.City || ''},location.origin);
    } else if (event.data?.type === 'service-area:apply') {
        if (state.busy) { event.source.postMessage({type:'service-area:error',message:'Редактор сохраняет настройки. Дождитесь завершения и примените зону ещё раз.'},location.origin); return; }
        const area = event.data.area;
        const latitude = area?.CenterLatitude; const longitude = area?.CenterLongitude;
        const validCenter = Number.isFinite(latitude) && Math.abs(latitude) <= 90 && Number.isFinite(longitude) && Math.abs(longitude) <= 180;
        if (typeof area?.Enabled !== 'boolean' || !Number.isInteger(area.RadiusMeters) || area.RadiusMeters <= 0 || area.RadiusMeters > 2147483647 ||
            (!validCenter && !(latitude == null && longitude == null && !area.Enabled)) || typeof event.data.mapsKey !== 'string' || /\s|[\x00-\x1f\x7f]/u.test(event.data.mapsKey)) return;
        state.config.ServiceArea = {Enabled:area.Enabled,CenterLatitude:latitude ?? null,CenterLongitude:longitude ?? null,RadiusMeters:area.RadiusMeters};
        state.config.YandexMapsApiKey = event.data.mapsKey;
        state.dirty = true; renderServiceArea(); updateSaveState();
        notice('Зона выбрана. Нажмите «Сохранить и перезапустить», чтобы применить её к боту.');
        event.source.postMessage({type:'service-area:applied'},location.origin);
    }
});
function geocodingProvider() { return state.config?.GeocodingProvider || (state.config?.DadataEnabled === false ? 'None' : 'Dadata'); }
function geocodingEnabled() { return geocodingProvider() !== 'None'; }
function renderGeocodingSettings() {
    $('dadata-credentials').hidden = geocodingProvider() !== 'Dadata';
    $('yandex-credentials').hidden = geocodingProvider() !== 'Yandex';
}
function services() { return state.config?.Services || []; }
function hasValue(value) { return value !== undefined && value !== null; }
function actionMode(item) { return actionModes.get(item) || (hasValue(item.ServiceId) ? 'service' : hasValue(item.NextStepId) ? 'step' : 'none'); }
function priceText(value) { return String(value ?? '').replace('.', ','); }
function selectedStep() { return steps().find(step => step.Id === state.selected); }
function stepLabel(step) {
    const number = steps().findIndex(candidate => candidate.Id === step.Id) + 1;
    const text = step.Items.find(item => item.Type === 'Text' || item.Type === 'Address')?.Content?.trim();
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
        const snippet = step.Items.find(item => item.Type === 'Text' || item.Type === 'Address')?.Content?.trim() || 'Добавьте сообщение';
        return append(button('', () => {
            state.selected = step.Id;
            state.preview = step.Id;
            state.previewService = null;
            state.previewAddress = null;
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
    action.append(node('option', { value: 'none' }, item.Type === 'Button' ? 'Показать уведомление' : item.Type === 'Address' ? 'Завершить после подтверждения' : 'Без действия после ответа'),
        node('option', { value: 'step' }, 'Перейти к шагу'), node('option', { value: 'service' }, 'Выбрать услугу'));
    action.value = mode;
    const result = [field(item.Type === 'Button' ? 'Действие при нажатии' : item.Type === 'Address' ? 'После подтверждения адреса' : 'Действие после текстового ответа', action)];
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
        result.push(field('Услуга', select, 'Начнётся оформление: адрес → контакт MAX для нового клиента → выбор способа оплаты.'));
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
        button('＋ Ссылка', () => addItem('Link')),
        button('＋ Адрес', () => addItem('Address'))));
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
    const isPrompt = item.Type === 'Text' || item.Type === 'Address';
    const content = node(isPrompt ? 'textarea' : 'input', {
        id: `content-${index}`, placeholder: item.Type === 'Address' ? 'Например, «Введите город, улицу и дом»' : isPrompt ? 'Что бот скажет пользователю?' : 'Например, «Подробнее»',
        oninput: event => { item.Content = event.target.value; changed(); }
    });
    content.value = item.Content;
    const body = node('div', { class: 'item-body' }, field('Тип элемента', typeSelect),
        field(item.Type === 'Address' ? 'Приглашение ввести адрес' : isPrompt ? 'Сообщение бота' : 'Надпись на кнопке', content));
    if (item.Type === 'Address') body.append(node('p', { class: 'panel-hint' }, 'Бот проверит адрес выбранным геокодером и покажет кнопки «Подтвердить» и «Ввести заново». Действие ниже выполнится только после подтверждения.'));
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
    const item = { Type: type, Content: type === 'Address' ? 'Введите город, улицу и дом.' : '' };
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
    state.previewAddress = null;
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
    state.previewAddress = null;
    changed(true);
    if (references.length) notice('Шаг удалён. Проверьте кнопки, которые вели на него: теперь они показывают уведомление без перехода.');
}

function renderPreview() {
    const step = steps().find(candidate => candidate.Id === state.preview) || selectedStep();
    const container = $('preview');
    container.replaceChildren(node('div', { class: 'chat-day' }, 'Сегодня'));
    if (state.previewAddress && state.previewAddress.stepId === step?.Id) {
        const pending = state.previewAddress;
        container.append(node('div', { class: 'message-bubble' }, pending.confirmed ? `Адрес подтверждён:\n\n${pending.formatted}` :
            `${pending.needsReview || pending.coordinateQuality > 0 ? 'Адрес распознан неточно. Проверьте адрес и точку на карте внимательно.' : 'Проверьте адрес:'}\n\n${pending.formatted}\n\nВсё верно?`));
        if (!pending.confirmed && Number.isFinite(pending.latitude) && Number.isFinite(pending.longitude)) {
            const mapUrl = new URL('https://yandex.ru/maps/');
            mapUrl.searchParams.set('pt', `${pending.longitude},${pending.latitude},pm2rdm`);
            mapUrl.searchParams.set('z', '17');
            container.append(node('a', { class: 'preview-button', href: mapUrl.href, target: '_blank', rel: 'noopener noreferrer' }, 'Посмотреть точку на карте ↗'));
        }
        if (!pending.confirmed) container.append(node('div', { class: 'preview-buttons' },
            button('Подтвердить', () => {
                const action = step.Items.find(item => item.Type === 'Address');
                if (action && (hasValue(action.NextStepId) || hasValue(action.ServiceId))) applyPreviewAction(action);
                else { pending.confirmed = true; renderPreview(); }
            }, 'preview-button'),
            button('Ввести заново', () => { state.previewAddress = null; renderPreview(); $('preview-text').focus(); }, 'preview-button')));
        $('preview-text').disabled = $('preview-send').disabled = true;
        $('preview-text').placeholder = pending.confirmed ? 'Адрес подтверждён' : 'Подтвердите адрес или введите заново';
        $('preview-caption').textContent = 'Предпросмотр · Адрес обработан выбранным геокодером, сообщения в MAX не отправлены';
        return;
    }
    const service = services().find(candidate => candidate.Id === state.previewService);
    if (service) {
        container.append(node('div', { class: 'message-bubble' }, `Вы выбрали: ${service.Name || 'Без названия'}\nСтоимость: ${String(service.Price ?? '')} ₽\n\n${geocodingEnabled() ? 'Введите адрес вручную или укажите местоположение.' : 'Укажите местоположение с помощью кнопки ниже.'}\n\nВ боте далее: подтверждение адреса → контакт MAX (один раз) → выбор оплаты. Онлайн: email (если ещё не сохранён) → ссылка; на месте: заказ без предоплаты.`),
            node('div', { class: 'preview-buttons' },
                geocodingEnabled() ? button('Ввести адрес', () => previewNotice('Бот попросит ввести улицу и дом. Город добавится из настроек.'), 'preview-button') : null,
                button('Указать место', () => previewNotice('В MAX появится штатный запрос геолокации. Бот попытается определить адрес выбранным геокодером и сохранит исходные координаты точки.'), 'preview-button'),
                button('Заказать еще раз', () => {
                state.previewService = null;
                state.previewAddress = null;
                state.preview = steps()[0].Id;
                renderPreview();
            }, 'preview-button')));
        $('preview-text').disabled = $('preview-send').disabled = true;
        $('preview-text').placeholder = 'Оформление заказа выполняется в боте';
        $('preview-caption').textContent = 'Предпросмотр не создаёт платежи и заявки';
        return;
    }
    if (!step) return;
    const texts = step.Items.filter(item => item.Type === 'Text' || item.Type === 'Address').map(item => item.Type === 'Address' && !geocodingEnabled() ? 'Укажите местоположение с помощью кнопки ниже.' : item.Content).filter(Boolean);
    if (texts.length) container.append(node('div', { class: 'message-bubble' }, texts.join('\n\n'), node('span', { class: 'message-time' }, '12:00')));
    const rows = step.Items.filter(item => item.Type === 'Button' || item.Type === 'Link');
    const buttons = node('div', { class: 'preview-buttons' });
    if (step.Items.some(item => item.Type === 'Address') && !state.previewAddressManual) buttons.append(
        ...(geocodingEnabled() ? [button('Ввести адрес', () => { state.previewAddressManual = true; renderPreview(); $('preview-text').focus(); }, 'preview-button')] : []),
        button('Указать место', () => previewNotice('В MAX откроется штатный запрос геолокации. Здесь можно проверить адрес, введя его текстом.'), 'preview-button'));
    rows.forEach(item => buttons.append(button(`${item.Content || 'Новая кнопка'}${item.Type === 'Link' ? ' ↗' : ''}`, () => {
        if (item.Type === 'Link') {
            previewNotice(item.Url ? `Откроется сайт: ${item.Url}` : 'Добавьте адрес сайта в настройках кнопки.');
        } else if (hasValue(item.ServiceId) || hasValue(item.NextStepId)) {
            applyPreviewAction(item);
        } else previewNotice(item.Content || 'Уведомление с текстом кнопки');
    }, 'preview-button')));
    container.append(buttons);
    if (!texts.length && !rows.length) container.append(node('div', { class: 'preview-empty' }, 'Добавьте текст или кнопку, чтобы увидеть сообщение бота.'));
    const isAddress = step.Items.some(item => item.Type === 'Address');
    const acceptsText = (isAddress && geocodingEnabled()) || step.Items.some(item => item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId)));
    $('preview-text').disabled = !acceptsText || state.previewAddressBusy;
    $('preview-send').disabled = !acceptsText || state.previewAddressBusy;
    $('preview-text').placeholder = state.previewAddressBusy ? 'Проверяем адрес…' : isAddress && !geocodingEnabled() ? 'Только отправка местоположения в MAX' : isAddress ? 'Введите адрес для проверки…' : acceptsText ? 'Введите ответ для проверки…' : 'На этом шаге бот не ждёт текст';
    $('preview-caption').textContent = isAddress ? (geocodingEnabled() ? 'Проверка использует API выбранного геокодера · Без отправки в MAX' : 'Только геолокация · Геокодирование отключено') : `Шаг ${steps().indexOf(step) + 1} из ${steps().length} · Демонстрация без отправки в MAX`;
}

function applyPreviewAction(action) {
    state.previewAddressManual = false;
    previewRequestVersion++;
    state.previewAddressBusy = false;
    state.previewAddress = null;
    if (hasValue(action.ServiceId)) state.previewService = action.ServiceId;
    else state.preview = action.NextStepId;
    renderPreview();
}

async function checkPreviewAddress(step, input) {
    if (!geocodingEnabled()) { previewNotice('Геокодирование отключено. Доступна только отправка местоположения в MAX.'); return; }
    if ((geocodingProvider() === 'Dadata' && (!state.config.DadataApiKey || !state.config.DadataSecretKey)) || (geocodingProvider() === 'Yandex' && !state.config.YandexApiKey)) {
        previewNotice('Заполните ключи выбранного геокодера в настройках.');
        return;
    }
    if (input.length > 300) { previewNotice('Введите адрес длиной до 300 символов.'); return; }
    const requestVersion = ++previewRequestVersion;
    state.previewAddressBusy = true;
    renderPreview();
    let error = null;
    try {
        const response = await fetch('/api/address/normalize', {
            method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Editor-Sid': editorSid, 'X-CSRF-Token': state.csrf },
            body: JSON.stringify({ Address: input, GeocodingProvider: geocodingProvider(), YandexApiKey: state.config.YandexApiKey, DadataApiKey: state.config.DadataApiKey, DadataSecretKey: state.config.DadataSecretKey, City: state.config.City || '' }),
            signal: AbortSignal.timeout(12000)
        });
        const data = await response.json();
        if (!response.ok) throw new Error(data.error || 'Не удалось проверить адрес.');
        if (requestVersion !== previewRequestVersion || state.preview !== step.Id) return;
        if (data.matched) {
            state.previewAddress = { ...data.address, stepId: step.Id, confirmed: false };
            $('preview-text').value = '';
        } else { state.previewAddressManual = false; error = 'Адрес не распознан. Введите адрес заново или укажите точку в MAX.'; }
    } catch (failure) {
        state.previewAddressManual = false;
        error = failure.name === 'TimeoutError' ? 'Проверка адреса заняла слишком много времени. Попробуйте позже.' : failure.message;
    } finally {
        if (requestVersion === previewRequestVersion) {
            state.previewAddressBusy = false;
            renderPreview();
            if (error) previewNotice(error);
        }
    }
}

function previewNotice(text) {
    $('preview').querySelector('.preview-notice')?.remove();
    $('preview').append(node('p', { class: 'preview-notice', role: 'status' }, text));
}

function renderAll() {
    previewRequestVersion++;
    state.previewAddressBusy = false;
    renderServices();
    renderSteps();
    renderEditor();
    renderPreview();
    updateSaveState();
    $('add-step').disabled = !state.config;
    $('reset-preview').disabled = !state.config;
}

function validationError() {
    const area = state.config.ServiceArea;
    if (area?.Enabled && (!Number.isFinite(area.CenterLatitude) || !Number.isFinite(area.CenterLongitude)))
        return {message:'Выберите центр зоны обслуживания в отдельном окне карты.',fieldId:'service-area-link'};
    for (const [fieldId, key] of [['yookassa-shop-id', 'YooKassaShopId'], ['yookassa-secret-key', 'YooKassaSecretKey']]) {
        if (/\s|[\x00-\x1f\x7f]/u.test(state.config[key] || '')) return { message: 'Данные доступа ЮKassa не должны содержать пробелы.', fieldId };
    }
    if (state.config.YooKassaReturnUrl) {
        let valid = false;
        try { const url = new URL(state.config.YooKassaReturnUrl); valid = url.protocol === 'https:' && !url.username; } catch { /* Field error below. */ }
        if (!valid) return { message: 'Укажите полный HTTPS-адрес возврата после оплаты.', fieldId: 'yookassa-return-url' };
    }
    for (const [fieldId, key] of [['dadata-api-key', 'DadataApiKey'], ['dadata-secret-key', 'DadataSecretKey'], ['yandex-api-key', 'YandexApiKey']]) {
        if (/\s|[\x00-\x1f\x7f]/u.test(state.config[key] || '')) return { message: 'Ключи геокодеров не должны содержать пробелы или переносы строк.', fieldId };
    }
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
        const buttonLimit = step.Items.some(item => item.Type === 'Address') ? 28 : 30;
        if (step.Items.filter(item => item.Type === 'Button' || item.Type === 'Link').length > buttonLimit) return fail(`допускается не больше ${buttonLimit} кнопок${buttonLimit === 28 ? ' — ещё две строки занимает выбор способа ввода адреса' : ''}.`);
        if (step.Items.filter(item => item.Type === 'Address' || (item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId)))).length > 1) return fail('оставьте один ввод адреса или одно действие после текстового ответа.');
        if (step.Items.filter(item => item.Type === 'Text' || item.Type === 'Address').map(item => item.Content).join('\n\n').length > 4000) return fail('сократите общий текст до 4000 символов.');
        for (const [itemIndex, item] of step.Items.entries()) {
            if (hasValue(item.NextStepId) && hasValue(item.ServiceId)) return fail('выберите либо следующий шаг, либо услугу.', `action-${itemIndex}`);
            if (actionMode(item) === 'service' && !services().some(service => service.Id === item.ServiceId)) return fail('выберите услугу из справочника.', `service-${itemIndex}`);
            if (actionMode(item) === 'step' && !hasValue(item.NextStepId)) return fail('выберите следующий шаг.', `next-${itemIndex}`);
            if (!item.Content.trim()) return fail(item.Type === 'Address' ? 'введите приглашение для ввода адреса.' : item.Type === 'Text' ? 'введите сообщение бота.' : 'введите надпись на кнопке.', `content-${itemIndex}`);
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
    const response = await fetch('/api/config', { headers: { 'X-Editor-Sid': editorSid }, cache: 'no-store', signal: AbortSignal.timeout(3000) });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || 'Не удалось загрузить сценарий.');
    return data;
}

function acceptConfig(data) {
    state.previewAddressManual = false;
    state.config = data.config;
    renderServiceArea();
    $('geocoding-provider').value = geocodingProvider();
    renderGeocodingSettings();
    for (const [fieldId, key] of extraSettings) $(fieldId).value = state.config[key] || '';
    $('yookassa-vat-code').value = String(state.config.YooKassaVatCode || 1);
    $('yookassa-tax-system').value = state.config.YooKassaTaxSystemCode == null ? '' : String(state.config.YooKassaTaxSystemCode);
    $('yookassa-secret-key').type = 'password';
    $('toggle-yookassa-secret-key').textContent = 'Показать';
    $('toggle-yookassa-secret-key').setAttribute('aria-pressed', 'false');
    renderRegistration(data.webhookRegistration);
    state.config.Services ||= [];
    actionModes = new WeakMap();
    state.previewService = null;
    state.previewAddress = null;
    for (const [fieldId, key] of [['dadata-api-key', 'DadataApiKey'], ['dadata-secret-key', 'DadataSecretKey'], ['yandex-api-key', 'YandexApiKey']]) {
        $(fieldId).value = state.config[key] || '';
        $(fieldId).type = 'password';
        $(`toggle-${fieldId}`).textContent = 'Показать';
        $(`toggle-${fieldId}`).setAttribute('aria-pressed', 'false');
    }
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
            method: 'PUT', headers: { 'Content-Type': 'application/json', 'X-Editor-Sid': editorSid, 'X-CSRF-Token': state.csrf, 'If-Match': state.version },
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
for (const [fieldId, key] of [['dadata-api-key', 'DadataApiKey'], ['dadata-secret-key', 'DadataSecretKey'], ['yandex-api-key', 'YandexApiKey']]) {
    $(fieldId).addEventListener('input', event => {
        state.config[key] = event.target.value.trim();
        state.dirty = true;
        updateSaveState();
    });
    $(`toggle-${fieldId}`).addEventListener('click', () => {
        const show = $(fieldId).type === 'password';
        $(fieldId).type = show ? 'text' : 'password';
        $(`toggle-${fieldId}`).textContent = show ? 'Скрыть' : 'Показать';
        $(`toggle-${fieldId}`).setAttribute('aria-pressed', String(show));
    });
}
$('add-step').addEventListener('click', addStep);
for (const [fieldId, key] of extraSettings) $(fieldId).addEventListener('input', event => {
    state.config[key] = event.target.value.trim(); state.dirty = true; updateSaveState();
});
$('yookassa-vat-code').addEventListener('change', event => { state.config.YooKassaVatCode = Number(event.target.value); state.dirty = true; updateSaveState(); });
$('yookassa-tax-system').addEventListener('change', event => { state.config.YooKassaTaxSystemCode = event.target.value === '' ? null : Number(event.target.value); state.dirty = true; updateSaveState(); });
$('toggle-yookassa-secret-key').addEventListener('click', () => {
    const show = $('yookassa-secret-key').type === 'password'; $('yookassa-secret-key').type = show ? 'text' : 'password';
    $('toggle-yookassa-secret-key').textContent = show ? 'Скрыть' : 'Показать'; $('toggle-yookassa-secret-key').setAttribute('aria-pressed', String(show));
});
$('geocoding-provider').addEventListener('change', event => {
    state.previewAddressManual = false;
    state.config.GeocodingProvider = event.target.value;
    state.config.DadataEnabled = event.target.value !== 'None';
    renderGeocodingSettings();
    state.dirty = true;
    previewRequestVersion++;
    state.previewAddress = null;
    state.previewAddressBusy = false;
    renderPreview();
    updateSaveState();
});
$('add-service').addEventListener('click', addService);
$('save').addEventListener('click', save);
$('reset-preview').addEventListener('click', () => { previewRequestVersion++; state.previewAddressManual = false; state.previewAddressBusy = false; state.previewAddress = null; state.previewService = null; state.preview = steps()[0].Id; renderPreview(); });
$('preview-form').addEventListener('submit', async event => {
    event.preventDefault();
    if (!$('preview-text').value.trim() || state.previewAddressBusy) return;
    const step = steps().find(candidate => candidate.Id === state.preview);
    if (step?.Items.some(item => item.Type === 'Address')) {
        await checkPreviewAddress(step, $('preview-text').value.trim());
        return;
    }
    const action = step?.Items.find(item => item.Type === 'Text' && (hasValue(item.NextStepId) || hasValue(item.ServiceId)));
    if (action) {
        applyPreviewAction(action);
        $('preview-text').value = '';
    }
});
window.addEventListener('beforeunload', event => {
    if (state.dirty) { event.preventDefault(); event.returnValue = ''; }
});

load();
