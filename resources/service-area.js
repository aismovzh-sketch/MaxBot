'use strict';
const $ = id => document.getElementById(id);
let initialized = false, map = null, marker = null, circle = null, center = null, loading = false, loadedKey = '';
function status(text, error = false) { $('status').textContent = text; $('status').className = error ? 'error' : ''; }
function radius() { const n = Number($('radius').value); if (!Number.isInteger(n) || n <= 0 || n > 2147483647) throw new Error('Укажите положительный целый радиус в метрах.'); return n; }
function updateCircle() {
    $('center').textContent = center ? `Центр: ${center[0].toFixed(6)}, ${center[1].toFixed(6)}` : 'Центр не выбран';
    if (!map || !center) return;
    if (!marker) {
        marker = new ymaps.Placemark(center, {}, {draggable:true});
        marker.events.add('dragend', () => { center = marker.geometry.getCoordinates(); updateCircle(); });
        map.geoObjects.add(marker);
        circle = new ymaps.Circle([center,radius()], {}, {geodesic:true,fillColor:'#455ce4',fillOpacity:0.15,strokeColor:'#455ce4',strokeWidth:2,interactivityModel:'default#transparent'});
        map.geoObjects.add(circle);
    }
    marker.geometry.setCoordinates(center); circle.geometry.setCoordinates(center); circle.geometry.setRadius(radius());
    circle.options.set('fillOpacity', $('enabled').checked ? 0.18 : 0.05);
}
async function loadMap() {
    if (loading) return;
    const key = $('maps-key').value.trim();
    if (!key || /\s|[\x00-\x1f\x7f]/u.test(key)) { status('Введите корректный ключ JavaScript API Яндекс Карт.',true); return; }
    if (map) { status(key === loadedKey ? 'Карта загружена. Нажмите на карту для выбора центра.' : 'Новый ключ сохранится при применении. Для загрузки карты с ним откройте это окно заново.'); return; }
    loading = true; $('load-map').disabled = true; status('Загружаем карту Яндекса…');
    try {
        if (!window.ymaps) await new Promise((resolve,reject) => {
            const script = document.createElement('script');
            const timer = setTimeout(() => { script.remove(); reject(new Error('Карта не загрузилась. Проверьте ключ и соединение.')); },20000);
            script.src = 'https://api-maps.yandex.ru/2.1/?lang=ru_RU&coordorder=latlong&apikey=' + encodeURIComponent(key);
            script.onload = () => { clearTimeout(timer); resolve(); };
            script.onerror = () => { clearTimeout(timer); script.remove(); reject(new Error('Не удалось загрузить API Яндекс Карт.')); };
            document.head.append(script);
        });
        await new Promise((resolve,reject) => {
            const timer = setTimeout(() => reject(new Error('API карты не готово. Проверьте ключ и доступ к JavaScript API.')),20000);
            ymaps.ready(() => { clearTimeout(timer); resolve(); }, error => { clearTimeout(timer); reject(error); });
        });
        $('map').replaceChildren();
        map = new ymaps.Map('map',{center:center || [60,90],zoom:center ? 11 : 3,controls:['zoomControl']});
        map.events.add('click', event => { center = event.get('coords'); updateCircle(); status('Центр выбран. Укажите радиус и примените изменения.'); });
        loadedKey = key; $('find').disabled = false; updateCircle();
        if (circle) map.setBounds(circle.geometry.getBounds(),{checkZoomRange:true,zoomMargin:35});
        status('Нажмите на карту для выбора центра или найдите город.');
    } catch (error) { status(error.message || 'Не удалось открыть карту. Проверьте ключ.',true); }
    finally { loading = false; $('load-map').disabled = false; }
}
window.addEventListener('message', event => {
    if (event.origin !== location.origin || event.source !== window.opener) return;
    if (event.data?.type === 'service-area:error') { status(event.data.message,true); return; }
    if (event.data?.type === 'service-area:applied') { window.close(); return; }
    if (event.data?.type !== 'service-area:init' || initialized) return;
    initialized = true; const area = event.data.area || {};
    center = Number.isFinite(area.CenterLatitude) && Number.isFinite(area.CenterLongitude) ? [area.CenterLatitude,area.CenterLongitude] : null;
    $('enabled').checked = area.Enabled === true; $('radius').value = area.RadiusMeters || 5000;
    $('maps-key').value = event.data.mapsKey || ''; $('search').value = event.data.city || '';
    $('settings').disabled = false; updateCircle();
    if ($('maps-key').value) loadMap(); else status('Введите ключ JavaScript API Яндекс Карт и загрузите карту.');
});
$('radius').addEventListener('input', () => { try { updateCircle(); } catch (error) { status(error.message,true); } });
$('enabled').addEventListener('change', () => { try { updateCircle(); } catch (error) { status(error.message,true); } });
$('load-map').addEventListener('click', loadMap);
$('find').addEventListener('click', async () => {
    if (!map || !$('search').value.trim()) return;
    $('find').disabled = true;
    try {
        const result = await ymaps.geocode($('search').value.trim(),{results:1});
        const object = result.geoObjects.get(0);
        if (!object) throw new Error('Место не найдено. Попробуйте другое название.');
        await map.setCenter(object.geometry.getCoordinates(),12); status('Нажмите на нужное место на карте, чтобы выбрать центр круга.');
    } catch (error) { status(error.message || 'Не удалось найти место.',true); }
    finally { $('find').disabled = false; }
});
$('apply').addEventListener('click', () => {
    try {
        if (!window.opener || window.opener.closed) throw new Error('Окно редактора закрыто. Откройте настройку зоны из редактора заново.');
        if ($('enabled').checked && !center) throw new Error('Выберите центр круга на карте.');
        const key = $('maps-key').value.trim();
        if (/\s|[\x00-\x1f\x7f]/u.test(key)) throw new Error('Ключ карты не должен содержать пробелы.');
        window.opener.postMessage({type:'service-area:apply',area:{Enabled:$('enabled').checked,CenterLatitude:center?.[0] ?? null,CenterLongitude:center?.[1] ?? null,RadiusMeters:radius()},mapsKey:key},location.origin);
        status('Передаём изменения в редактор…');
    } catch (error) { status(error.message,true); }
});
$('cancel').addEventListener('click', () => window.close());
if (window.opener) window.opener.postMessage({type:'service-area:ready'},location.origin);
else status('Откройте это окно по ссылке «Выбрать центр и радиус на карте» в редакторе настроек.',true);
