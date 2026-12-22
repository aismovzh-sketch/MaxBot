'use strict';
const sid = new URLSearchParams(location.search).get('sid') || '';
const $ = id => document.getElementById(id);
$('editor-link').href = '/editor?sid=' + encodeURIComponent(sid);
const now = new Date(new Date().toLocaleDateString('sv-SE', {timeZone:'Europe/Moscow'}) + 'T00:00:00Z');
now.setUTCDate(now.getUTCDate() - 10);
$('from-date').value = now.toISOString().slice(0,10);
function node(tag, text) { const result = document.createElement(tag); if (text != null) result.textContent = text; return result; }
function link(text, href) { const result = node('a', text); result.href = href; return result; }
let requestVersion = 0;
let csrfToken = '';
async function setCompleted(order, checkbox) {
    const completed = checkbox.checked;
    checkbox.disabled = true;
    try {
        const response = await fetch('/api/orders', {method:'PATCH', headers:{'X-Editor-Sid':sid,'X-CSRF-Token':csrfToken,'Content-Type':'application/json'},
            body:JSON.stringify({Id:order.Id,IsCompleted:completed}),signal:AbortSignal.timeout(10000)});
        const data = await response.json();
        if (!response.ok) throw new Error(data.error || 'Не удалось сохранить отметку выполнения.');
        await loadOrders();
    } catch (error) {
        checkbox.checked = !completed;
        $('notice').textContent = error.message || 'Нет соединения со службой.'; $('notice').hidden = false;
    } finally { checkbox.disabled = false; }
}
async function loadOrders() {
    const version = ++requestVersion;
    const date = $('from-date').value;
    if (!date) return;
    $('show').disabled = true; $('count').textContent = 'Загружаем…'; $('notice').hidden = true;
    $('orders').replaceChildren(); $('route').hidden = true; $('empty').hidden = true;
    try {
        const response = await fetch('/api/orders?from='+encodeURIComponent(date)+'&onlyUncompleted='+$('only-uncompleted').checked, {headers:{'X-Editor-Sid':sid},cache:'no-store',signal:AbortSignal.timeout(10000)});
        const data = await response.json();
        if (!response.ok) throw new Error(data.error || 'Не удалось загрузить заявки.');
        if (version !== requestVersion) return;
        csrfToken = data.csrfToken;
        for (const order of data.orders) {
            const row = node('tr');
            const time = new Date(order.CreateDateTime);
            const created = node('td', Number.isNaN(time.getTime()) ? order.CreateDateTime : time.toLocaleString('ru-RU',{timeZone:'Europe/Moscow'}));
            const phone = node('td'); phone.append(link(order.Phone,'tel:'+order.Phone),node('small',order.Email));
            const route = node('td'); route.append(link('Навигатор ↗',`yandexnavi://build_route_on_map?lat_to=${order.AddressLatitude}&lon_to=${order.AddressLongitude}`));
            const address = node('td',order.Address); address.className = 'address-cell';
            const payment = node('td'); const status = node('span',order.IsPaid ? 'Оплачен' : 'Не оплачен');
            status.className = 'payment-status ' + (order.IsPaid ? 'paid' : 'unpaid'); payment.append(status);
            if (!order.IsPaid) payment.append(node('small','Оплата на месте'));
            const completion = node('td'); const checkbox = node('input'); checkbox.type = 'checkbox'; checkbox.checked = order.IsCompleted;
            checkbox.setAttribute('aria-label','Заказ №'+order.Id+' выполнен');
            checkbox.addEventListener('change', () => setCompleted(order,checkbox)); completion.append(checkbox);
            row.append(node('td',String(order.Id)),created,node('td',order.ServiceName),node('td',String(order.Price).replace('.',',')+' ₽'),payment,address,phone,completion,route);
            $('orders').append(row);
        }
        $('count').textContent = 'Заявок: '+data.orders.length;
        $('empty').hidden = data.orders.length !== 0;
        if (data.navigatorUrl) { $('navigator-link').href = data.navigatorUrl; $('maps-link').href = data.mapsUrl; $('route').hidden = false; }
    } catch (error) {
        if (version !== requestVersion) return;
        $('count').textContent = ''; $('notice').textContent = error.message || 'Нет соединения со службой.'; $('notice').hidden = false;
    } finally { if (version === requestVersion) $('show').disabled = false; }
}
$('filter').addEventListener('submit', event => {event.preventDefault(); loadOrders();});
$('from-date').addEventListener('change', loadOrders);
$('only-uncompleted').addEventListener('change', loadOrders);
loadOrders();
