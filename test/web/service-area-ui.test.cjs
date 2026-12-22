// Run with: node test/web/service-area-ui.test.cjs
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const source = fs.readFileSync('resources/service-area.js','utf8');
function fixture() {
    const elements = new Map(), sent = [], listeners = new Map(), scripts = [];
    const events = () => ({listeners:{},add(name,handler){this.listeners[name]=handler;}});
    const element = id => {
        if (!elements.has(id)) elements.set(id,{value:'',checked:false,disabled:false,textContent:'',className:'',listeners:{},
            addEventListener(name,handler){this.listeners[name]=handler;},replaceChildren(){},remove(){}});
        return elements.get(id);
    };
    let map, marker, circle, closed=false;
    const ymaps = {ready(resolve){resolve();},
        Map:class {constructor(){map=this;this.events=events();this.geoObjects={add(){}};}setBounds(){}setCenter(){return Promise.resolve();}},
        Placemark:class {constructor(coords){marker=this;this.coords=coords;this.events=events();this.geometry={getCoordinates:()=>this.coords,setCoordinates:c=>this.coords=c};}},
        Circle:class {constructor([coords,radius]){circle=this;this.coords=coords;this.radius=radius;this.geometry={setCoordinates:c=>this.coords=c,setRadius:r=>this.radius=r,getBounds:()=>[]};this.options={set(){}};}}};
    const opener={closed:false,postMessage(data,origin){sent.push({data:JSON.parse(JSON.stringify(data)),origin});}};
    const window={opener,addEventListener(name,handler){listeners.set(name,handler);},close(){closed=true;}};
    const document={getElementById:element,createElement:()=>({remove(){}}),head:{append(script){scripts.push(script);window.ymaps=ymaps;context.ymaps=ymaps;script.onload();}}};
    const context=vm.createContext({window,document,location:{origin:'https://example.test'},setTimeout,clearTimeout,console});
    element('settings').disabled=true;
    vm.runInContext(source,context);
    const message = (data,origin='https://example.test',source=opener)=>listeners.get('message')({data,origin,source});
    return {element,sent,scripts,message,opener,get map(){return map;},get marker(){return marker;},get circle(){return circle;},get closed(){return closed;}};
}
(async()=>{
    const ui=fixture();
    assert.equal(ui.sent[0].data.type,'service-area:ready');assert.equal(ui.scripts.length,0);
    const initial={type:'service-area:init',area:{Enabled:true,CenterLatitude:56.12,CenterLongitude:69.46,RadiusMeters:2500},mapsKey:'browser-key',city:'Ишим'};
    ui.message(initial,'https://foreign.test');assert.equal(ui.element('settings').disabled,true);assert.equal(ui.scripts.length,0);
    ui.message(initial);await new Promise(resolve=>setImmediate(resolve));
    assert.equal(ui.scripts.length,1);assert.ok(ui.scripts[0].src.includes('apikey=browser-key'));
    assert.equal(ui.circle.radius,2500);
    ui.map.events.listeners.click({get:()=>[56.13,69.47]});
    ui.element('radius').value='3500';ui.element('radius').listeners.input();assert.equal(ui.circle.radius,3500);
    ui.marker.coords=[56.14,69.48];ui.marker.events.listeners.dragend();
    ui.element('apply').listeners.click();
    assert.deepEqual(ui.sent.at(-1),{origin:'https://example.test',data:{type:'service-area:apply',area:{Enabled:true,CenterLatitude:56.14,CenterLongitude:69.48,RadiusMeters:3500},mapsKey:'browser-key'}});
    assert.equal(ui.closed,false);ui.message({type:'service-area:applied'});assert.equal(ui.closed,true);
    const blank=fixture();blank.message({type:'service-area:init',area:{Enabled:false,RadiusMeters:5000},mapsKey:'',city:'Ишим'});
    assert.equal(blank.scripts.length,0);blank.element('enabled').checked=true;blank.element('apply').listeners.click();
    assert.ok(blank.element('status').textContent.includes('Выберите центр'));
    blank.element('enabled').checked=false;blank.element('apply').listeners.click();assert.equal(blank.sent.at(-1).data.area.Enabled,false);
    blank.element('radius').value='0';blank.element('apply').listeners.click();assert.ok(blank.element('status').textContent.includes('радиус'));
    console.log('Map window flow passed: deferred SDK, center click/drag, radius, apply, origin checks, disabled zone.');
})().catch(error=>{console.error(error);process.exitCode=1;});
