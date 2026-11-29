import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {readFileSync, mkdtempSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import http from 'node:http';

const raw = readFileSync(new URL('../src/main/assets/settings-portal.html', import.meta.url),'utf8');
const cloud = {connected:true, status:'iCloud · 已连接', pending:true, retained:false, minutes:30, intervals:[15,30,60],
  version:'cloud-1', cachedWindows:2, lastCheck:Date.now(), busy:true, account:'w***@icloud.com', selected:['a','missing'],
  calendars:[{id:'a', name:'<img src=x onerror="window.xss=true">', access:'可写', color:-16711165, create:true}]};
const source = {id:'webcal-id', version:'source-1', name:'校园日程', color:-13009589, visible:true, automatic:false, minutes:60,
  https:false, checkedAt:Date.now(),successAt:Date.now(),updatedAt:Date.now(),failures:0,remaining:0,
  summary:'4 个事件 · 2 个重复系列 · 1 个例外', error:'', stale:false};
const calendar = {icloud:cloud, webcal:{version:'catalog-1', intervals:[30,60,180],colors:[source.color], busy:true, sources:[]},
  display:{version:'display-1', courses:true}, f1:null, date:{month:4,day:1}, birthdays:[], warning:''};
let operation = {revision:0,state:'ready',id:'',message:''};
let webcalPreview = null;
let lastPost;
let dropNext = false, rejectCode = 0, closed = false;
let stateReads = 0, activeReads = 0, overlap = false;
const operations = [], receipts = [], responses = [];
const step = {revision:0,state:'ready',message:''};
const qw = {budget:20, keys:[], modes:{AUTO:'自动'}, mode:'AUTO', status:'未配置', host:'', auth:'KEY', keyId:'', kid:'', iss:'', sub:'', guide:'https://example.invalid', configured:false};
const model = {ha:{url:'',mode:'',weather:''}, dav:{url:'',username:''}, places:[], qw, step, calendarOperation:operation, initialTab:'calendar'};
const app = http.createServer(async (req,res) => {
  if (req.method === 'GET') {
    res.writeHead(200, {'content-type':'text/html;charset=utf-8',
      'content-security-policy':"default-src 'none'; script-src 'nonce-fixture'; style-src 'unsafe-inline'; connect-src 'self';"});
    res.end(raw.replaceAll('{{NONCE}}','fixture').replace('{{REMAINING}}','600000').replace('{{MODEL}}',JSON.stringify(model)));
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const fields = Object.fromEntries(new URLSearchParams(Buffer.concat(chunks).toString()));
  const action = fields._action;
  if (action === 'cancel') closed = true;
  if (action === 'calendar_submit') {
    lastPost = fields;
    operations.push(fields._operation);
    if (rejectCode) {
      res.writeHead(rejectCode, {'content-type':'application/json'});
      rejectCode = 0;
      res.end(JSON.stringify({field:'webcal_url',message:'链接或版本无效'}));
      return;
    }
    operation = {revision:operation.revision+1,state:'pending',id:fields._operation,message:'请在 X08E 上核对并确认'};
    if (dropNext) {
      dropNext = false;
      // Commit the operation but truncate the response after headers so delivery is ambiguous.
      res.writeHead(200, {'content-type':'application/json', 'content-length':2048});
      res.write('{"incomplete":');
      setTimeout(() => req.socket.destroy(), 50);
      return;
    }
  }
  if (action === 'calendar_status') receipts.push(fields._operation);
  if (action === 'calendar_state') {
    stateReads++;
    if (++activeReads > 1) overlap = true;
    await new Promise(resolve => setTimeout(resolve, 35));
    activeReads--;
  }
  res.writeHead(200, {'content-type':'application/json'});
  const reply = JSON.stringify({qw,step,calendarOperation:operation, webcalPreview,
    ...(action === 'calendar_state' ? {calendar} : {}),
    ...(closed ? {message:'已关闭扫码会话'} : {}),
    ...(fields._operation ? {calendarReceipt:operation} : {})});
  responses.push(reply);
  res.end(reply);
});
await new Promise(r => app.listen(0, '127.0.0.1', r));
// Node 22+ and a Chromium-based browser. Pass the browser executable as the first argument.
const profile = mkdtempSync(join(tmpdir(),'dormpanel-portal-'));
const chrome = spawn(process.argv[2] ?? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
  ['--headless=new','--disable-gpu','--no-first-run','--remote-debugging-port=0',
    '--user-data-dir='+profile, 'about:blank'], {stdio:'ignore'});
let socket, launchError;
chrome.on('error', error => { launchError = error; });
try {
  const pause = ms => new Promise(r => setTimeout(r,ms));
  async function until(fn) {
    for (let i=0;i<160;i++) { try { const x=await fn(); if(x) return x; } catch(e){ if(i===159) throw e; } await pause(75); }
    throw Error('Timed out waiting for browser condition');
  }
  const target = await until(async()=>{
    if (launchError) throw launchError;
    const port = readFileSync(join(profile,'DevToolsActivePort'),'utf8').split('\n')[0];
    return (await (await fetch('http://127.0.0.1:'+port+'/json/list')).json()).find(x=>x.type==='page');
  });
  socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise(r=>socket.addEventListener('open', r, {once:true}));
  let counter=0;
  const commands=new Map(), errors=[];
  socket.onmessage = e=> {
    const data=JSON.parse(e.data);
    if (data.id) { commands.get(data.id)(data); commands.delete(data.id); }
    if (data.method==='Runtime.exceptionThrown') errors.push(data.params.exceptionDetails);
  };
  async function call(method,params={}) {
    const id=++counter;
    const data=await new Promise(r=> {commands.set(id,r); socket.send(JSON.stringify({id,method,params}));});
    if(data.error) throw Error(JSON.stringify(data.error));
    return data.result;
  }
  const evalJs = async expression => {
    const data=await call('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true});
    if (data.exceptionDetails) throw Error(JSON.stringify(data.exceptionDetails));
    return data.result.value;
  };
  const click = id => evalJs('document.getElementById('+JSON.stringify(id)+').click()');
  const tab = name => evalJs('document.querySelector("[data-calendar='+name+']").click()');
  const type = (id,value) => evalJs('(()=>{const e=document.getElementById('+JSON.stringify(id)+');e.value='+JSON.stringify(value)+';e.dispatchEvent(new Event("input",{bubbles:true}));})()');
  const waitFor = expression => until(() => evalJs(expression)).catch(error => {
    throw new Error(expression, {cause:error});
  });
  const read = async () => {
    await waitFor("!$('calendar_read').disabled");
    await click('calendar_read');
  };
  const submit = async () => {
    await waitFor("!$('webcal_check').matches(':disabled')");
    await click('webcal_check');
  };
  async function stopsReading() {
    await waitFor("!busy");
    const before = stateReads;
    await pause(1700);
    assert.equal(stateReads,before);
  }
  await call('Runtime.enable');
  await call('Page.enable');
  await call('Page.addScriptToEvaluateOnNewDocument',{source:`
    const realSetTimeout = window.setTimeout;
    window.setTimeout = (fn, delay, ...args) => realSetTimeout(fn,
      [3000, 15000, 30000].includes(delay) ? delay / 10 : delay, ...args);
    window.testHidden = false;
    window.testOnline = true;
    Object.defineProperty(document,"hidden",{get:() => window.testHidden});
    Object.defineProperty(navigator,"onLine",{get:() => window.testOnline});
  `});
  await call('Emulation.setDeviceMetricsOverride',{width:360,height:800,deviceScaleFactor:1,mobile:true});
  await call('Emulation.setEmulatedMedia',{features:[{name:'prefers-color-scheme',value:'light'}]});
  await call('Page.navigate',{url:'http://127.0.0.1:'+app.address().port+'/fixture'});
  await until(()=>evalJs("document.getElementById('calendar_content')?.hidden === false"));
  await tab('icloud');
  await until(()=>evalJs("document.querySelectorAll('#icloud_choices input').length === 2"));
  await waitFor("!busy && $('icloud_account_fields').disabled");
  cloud.busy = false;
  await waitFor("!$('icloud_account_fields').disabled");
  assert.match(await evalJs("$('icloud_status').textContent"), /w\*\*\*@icloud\.com/);
  assert.equal(await evalJs('document.documentElement.scrollWidth'),360);
  assert.equal(await evalJs("document.querySelectorAll('#icloud_choices img').length"),0);
  await type('icloud_email','draft@example.invalid');
  await click('icloud_none');
  await evalJs("$('icloud_minutes').value='60'; $('icloud_minutes').dispatchEvent(new Event('change'))");
  cloud.minutes = 15;
  cloud.version = 'cloud-2';
  await waitFor("$('icloud_selection_draft').textContent.includes('已变化')");
  assert.equal(await evalJs("$('icloud_email').value"),'draft@example.invalid');
  assert.equal(await evalJs("$('icloud_minutes').value"),'60');
  assert.equal(await evalJs("$('icloud_choices').querySelectorAll(':checked').length"),0);
  assert.equal(await evalJs("$('icloud_connect').disabled && $('icloud_selection_save').disabled && $('icloud_interval_save').disabled"),true);

  await tab('webcal');
  await waitFor("!busy && $('webcal_link_fields').disabled");
  calendar.webcal.busy = false;
  calendar.webcal.sources = [source];
  await waitFor("$('webcal_source').value === 'webcal-id' && !$('webcal_link_fields').disabled");
  await evalJs("$('webcal_name').focus()");
  await type('webcal_name','本地草稿');
  source.minutes = 30;
  source.remaining = 5000;
  source.failures = 1;
  source.error = '刷新失败';
  source.version = 'source-2';
  await waitFor("$('webcal_edit_draft').textContent.includes('已变化') && $('webcal_details').textContent.includes('限流')");
  assert.equal(await evalJs("$('webcal_name').value"),'本地草稿');
  assert.equal(await evalJs("$('webcal_minutes').value"),'30');
  assert.equal(await evalJs("document.activeElement.id"),'webcal_name');
  assert.equal(await evalJs("$('webcal_configure').disabled"),true);

  await tab('display');
  await stopsReading();
  await tab('webcal');
  await evalJs("window.testHidden=true; document.dispatchEvent(new Event('visibilitychange'))");
  await stopsReading();
  const beforeVisible = stateReads;
  await evalJs("window.testHidden=false; document.dispatchEvent(new Event('visibilitychange'))");
  await until(() => stateReads > beforeVisible);
  await evalJs("window.testOnline=false; window.dispatchEvent(new Event('offline'))");
  await stopsReading();
  const beforeOnline = stateReads;
  await evalJs("window.testOnline=true; window.dispatchEvent(new Event('online'))");
  await until(() => stateReads > beforeOnline);
  await call('Emulation.setDeviceMetricsOverride',{width:320,height:800,deviceScaleFactor:1,mobile:true});
  await call('Emulation.setEmulatedMedia',{features:[{name:'prefers-color-scheme',value:'dark'}]});
  assert.equal(await evalJs('document.documentElement.scrollWidth'),320);
  assert.equal(await evalJs("matchMedia('(prefers-color-scheme: dark)').matches"),true);
  const token = 'private-browser-fixture';
  const link = 'https://example.invalid/fixture?token=' + token;
  await type('webcal_url','bad-link');
  rejectCode = 422;
  await submit();
  await waitFor("!submitted && $('calendar_progress').textContent.includes('链接或版本无效')");
  assert.equal(await evalJs("$('webcal_url').value"),'bad-link');
  await type('webcal_url',link);
  rejectCode = 413;
  await submit();
  await waitFor("!submitted");
  assert.equal(await evalJs("$('webcal_url').value"),link);
  calendar.webcal.version = 'catalog-2';
  await waitFor("!$('webcal_link_rebase').hidden && $('webcal_check').disabled");
  await click('webcal_link_rebase');
  await submit();
  await waitFor("calendarOperation.state === 'pending'");
  assert.equal(lastPost.version,'catalog-2');
  operation = {...operation,state:'failed',message:'保存失败'};
  await read();
  await waitFor("!submitted && $('calendar_progress').textContent === '保存失败'");
  assert.equal(await evalJs("$('webcal_url').value"),link);

  dropNext = true;
  const count = operations.length;
  await submit();
  await until(() => operations.length > count && receipts.includes(operation.id));
  assert.equal(operations.length,count+1);
  assert.equal(lastPost._operation,operation.id);
  assert.ok(!(await evalJs("JSON.stringify(sessionStorage) + JSON.stringify(localStorage) + location.href")).includes(token));
  operation = {...operation,state:'running',message:'X08E 正在处理'};
  webcalPreview = {name:'<img src=x onerror="window.xss=true">',transport:'HTTPS',summary:'1 个事件'};
  await read();
  await waitFor("!$('webcal_preview').hidden");
  assert.equal(await evalJs("$('webcal_preview').querySelectorAll('img').length"),0);
  operation = {...operation,state:'success',message:'网络订阅已保存'};
  webcalPreview = null;
  await read();
  await waitFor("!submitted && !$('webcal_url').value");
  await type('webcal_url',link);
  await click('webcal_link_reset');
  assert.equal(await evalJs("$('webcal_url').value"),'');
  await type('webcal_url',link);
  await waitFor("!$('cancel').disabled");
  await click('cancel');
  await waitFor("ended && !$('webcal_url').value");
  await stopsReading();
  assert.equal(overlap,false);
  assert.ok(responses.every(response => !response.includes(token)));
  assert.deepEqual(errors,[]);
  console.log('Calendar portal browser regression passed');
} finally {
  socket?.close();
  chrome.kill();
  app.close();
  try { rmSync(profile,{recursive:true,force:true}); } catch { /* Chromium is still releasing its profile. */ }
}
