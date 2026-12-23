const assert=require('node:assert/strict');
const vm=require('node:vm');
const fs=require('node:fs');
const code=fs.readFileSync('resources/data-reset.js','utf8');
function fixture(){
    const nodes=new Map();const get=id=>{if(!nodes.has(id))nodes.set(id,{open:false,disabled:false,listeners:{},addEventListener(k,v){this.listeners[k]=v;},showModal(){this.open=true;},close(){this.open=false;}});return nodes.get(id);};
    const state={config:{Steps:[{Id:1}]},dirty:true,busy:false,csrf:'test-csrf',previewAddress:{},previewService:2};
    const calls=[],notices=[];let resolve;
    const context=vm.createContext({document:{getElementById:get},state,editorSid:'test-sid',previewRequestVersion:0,steps:()=>state.config.Steps,
        setBusy(value){state.busy=value;},renderPreview(){},notice(text,kind){notices.push({text,kind});},AbortSignal,
        fetch(url,options){calls.push({url,options});return new Promise(done=>{resolve=done;});}});
    vm.runInContext(code,context);
    return{get,state,calls,notices,reply:result=>resolve(result)};
}
(async()=>{
    const ui=fixture();
    ui.get('clear-data').listeners.click();assert.equal(ui.get('clear-data-dialog').open,true);assert.equal(ui.calls.length,0);
    ui.get('clear-data-cancel').listeners.click();assert.equal(ui.get('clear-data-dialog').open,false);
    await ui.get('clear-data-confirm').listeners.click();assert.equal(ui.calls.length,0);
    ui.get('clear-data').listeners.click();const pending=ui.get('clear-data-confirm').listeners.click();
    assert.equal(ui.calls.length,1);assert.equal(ui.state.busy,true);assert.equal(ui.get('clear-data-cancel').disabled,true);
    await ui.get('clear-data-confirm').listeners.click();assert.equal(ui.calls.length,1);
    assert.equal(ui.calls[0].url,'/api/data/clear');assert.equal(ui.calls[0].options.method,'POST');
    assert.equal(ui.calls[0].options.headers['X-CSRF-Token'],'test-csrf');assert.deepEqual(JSON.parse(ui.calls[0].options.body),{confirmation:'CLEAR_ALL_DATA'});
    ui.reply({ok:true,json:async()=>({cleared:true})});await pending;
    assert.equal(ui.state.dirty,true);assert.equal(ui.state.previewAddress,null);assert.equal(ui.state.busy,false);assert.equal(ui.get('clear-data-dialog').open,false);
    assert.equal(ui.notices.at(-1).kind,'success');
    const failed=fixture();failed.get('clear-data').listeners.click();const failure=failed.get('clear-data-confirm').listeners.click();
    failed.reply({ok:false,json:async()=>({error:'Очистка отклонена'})});await failure;
    assert.equal(failed.get('clear-data-dialog').open,true);assert.equal(failed.state.busy,false);assert.equal(failed.notices.at(-1).kind,'error');
    console.log('Clear-data dialog passed: cancel, explicit confirmation, duplicate guard, request headers, preserved edits, failure recovery.');
})().catch(error=>{console.error(error);process.exitCode=1;});
