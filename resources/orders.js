'use strict';
const sid = new URLSearchParams(location.search).get('sid') || '';
const $ = id => document.getElementById(id);
$('editor-link').href = '/editor?sid=' + encodeURIComponent(sid);
const now = new Date();
$('service-date').value = [now.getFullYear(), String(now.getMonth()+1).padStart(2,'0'), String(now.getDate()).padStart(2,'0')].join('-');
function node(tag, text) { const result = document.createElement(tag); if (text != null) result.textContent = text; return result; }
function link(text, href) { const result = node('a', text); result.href = href; return result; }
let requestVersion = 0;
async function loadOrders() {
    const version = ++requestVersion;
    const date = $('service-date').value;
    if (!date) return;
    $('show').disabled = true; $('count').textContent = 'Загружаем…'; $('notice').hidden = true;
    $('orders').replaceChildren(); $('route').hidden = true; $('empty').hidden = true;
    try {
        const response = await fetch('/api/orders?date='+encodeURIComponent(date), {headers:{'X-Editor-Sid':sid},cache:'no-store',signal:AbortSignal.timeout(10000)});
        const data = await response.json();
        if (!response.ok) throw new Error(data.error || 'Не удалось загрузить заявки.');
        if (version !== requestVersion) return;
        for (const order of data.orders) {
            const row = node('tr');
            const id = node('td', String(order.Id));
            const time = new Date(order.CreateDateTime); id.append(node('small', Number.isNaN(time.getTime()) ? order.CreateDateTime : time.toLocaleString('ru-RU')));
            const phone = node('td'); phone.append(link(order.Phone,'tel:'+order.Phone),node('small',order.Email));
            const route = node('td'); route.append(link('Навигатор ↗',`yandexnavi://build_route_on_map?lat_to=${order.AddressLatitude}&lon_to=${order.AddressLongitude}`));
            row.append(id,node('td',order.ServiceName),node('td',String(order.Price).replace('.',',')+' ₽'),node('td',order.Address),phone,node('td',order.ServiceDate.split('-').reverse().join('.')),route);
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
$('service-date').addEventListener('change', loadOrders);
loadOrders();
