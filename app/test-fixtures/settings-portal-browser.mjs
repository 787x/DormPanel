import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {readFileSync, mkdtempSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import http from 'node:http';
import {crc32} from 'node:zlib';

const asset = name => readFileSync(new URL('../src/main/assets/' + name, import.meta.url), 'utf8');
const scripts = asset('jsQR.js') + '\n;' + asset('settings-console.js').replace('{{MANAGEMENT_SCRIPT}}', ['management','productivity','dashboard','files','courses'].map(name => asset('settings-' + name + '.js')).join('\n'))
  .replace('{{CALENDAR_SCRIPT}}', asset('settings-calendar.js'))
  .replace('{{LAYOUT_SCRIPT}}', asset('settings-layout-files.js')) + '\n;' + asset('settings-ha.js');
const raw = asset('settings-portal.html').replace('{{PORTAL_SCRIPT}}', scripts)
  .replace('{{EXTRA_SECTIONS}}', asset('settings-management.html'));
const cloud = {connected:true, status:'iCloud · 已连接', pending:true, retained:false, minutes:30, intervals:[15,30,60],
  version:'cloud-1', cachedWindows:2, lastCheck:Date.now(), busy:true, account:'w***@icloud.com', selected:['a','missing'],
  calendars:[{id:'a', name:'<img src=x onerror="window.xss=true">', access:'可写', color:-16711165, create:true}]};
const source = {id:'webcal-id', version:'source-1', name:'校园日程', color:-13009589, visible:true, automatic:false, minutes:60,
  https:false, checkedAt:Date.now(),successAt:Date.now(),updatedAt:Date.now(),failures:0,remaining:0,
  summary:'4 个事件 · 2 个重复系列 · 1 个例外', error:'', stale:false};
const calendar = {icloud:cloud, webcal:{version:'catalog-1', intervals:[30,60,180],colors:[source.color], busy:true, sources:[]},
  display:{version:'display-1', courses:true},
  f1:{version:'f1-1', enabled:true, types:['RACE'], labels:{RACE:'正赛'}, currentYear:2026, seasons:[
    {year:2026, version:'season-1', selected:null, available:['one'],
      rounds:[{id:'one',name:'测试站',date:'2026-04-11'}], loading:true}
  ]}, date:{month:4,day:1}, birthdays:[], warning:'',
  ics:{version:'ics-1', loading:false, first:'2026-04-01', last:'2026-04-30', maxBytes:262144,
    sources:[{id:'ics-source', version:'file-1', name:'文件来源', filename:'first.ics', color:source.color, visible:true,
      importedAt:Date.now(), summary:'160 个事件'}], exportVersion:'export-1',
    exportOptions:[{id:'local',name:'本机日程'},{id:'ics-source',name:'文件来源'}]}};
const fixtureIcs = Buffer.from('BEGIN:VCALENDAR\r\nVERSION:2.0\r\n' +
  Array.from({length:160}, (_, index) => 'BEGIN:VEVENT\r\nUID:fixture-' + index + '\r\n' +
    'DTSTART;VALUE=DATE:20260401\r\nSUMMARY:private-file-fixture\r\n' +
    'DESCRIPTION:Browser transmission fixture for files over 16 KiB.\r\nEND:VEVENT\r\n').join('') + 'END:VCALENDAR\r\n');
let uploaded, uploadedId, dropUpload = false;
let operation = {revision:0,state:'ready',id:'',message:''};
let webcalPreview = null;
let lastPost;
let dropNext = false, rejectCode = 0, closed = false;
let stateReads = 0, activeReads = 0, overlap = false;
const operations = [], receipts = [], responses = [], finalPosts = [];
let downloads = 0;
let rejectFinal = false;
const step = {revision:0,state:'ready',message:''};
const qw = {budget:20, keys:[], modes:{AUTO:'自动'}, mode:'AUTO', status:'未配置', host:'', auth:'KEY', keyId:'', kid:'', iss:'', sub:'', guide:'https://example.invalid', configured:false};
const model = {ha:{url:'',mode:'',weather:'',fleet:{servers:[],selected:'',mode:'DEMO',revision:'fixture'}}, dav:{url:'',username:''}, places:[], qw, step, calendarOperation:operation,
  initialTab:'home',configVersion:0,bases:{include_ha:0,include_dav:0,include_qw:0,include_refresh:0,places:0}};
let volume = 'LOW', managementPost, apkPhase;
const sourceReads = [];
const sourceOptions = ['A','B','C'].map(id => ({id,label:'来源 '+id}));
const app = http.createServer(async (req,res) => {
  if (req.url.includes('/ics-download/')) {
    const file = calendar.ics.download;
    if (closed || !file || !req.url.endsWith(file.id)) { res.writeHead(404).end(); return; }
    downloads++;
    res.writeHead(200, {'content-type':'text/calendar','content-disposition':'attachment; filename="' + file.filename + '"'});
    res.end(fixtureIcs);
    return;
  }
  if (req.method === 'GET') {
    res.writeHead(200, {'content-type':'text/html;charset=utf-8',
      'content-security-policy':"default-src 'none'; script-src 'nonce-fixture'; style-src 'unsafe-inline'; connect-src 'self';"});
    res.end(raw.replaceAll('{{NONCE}}','fixture').replace('{{REMAINING}}','600000').replace('{{MODEL}}',JSON.stringify(model)));
    return;
  }
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  if (req.url.includes('/ics-upload/')) {
    uploaded = Buffer.concat(chunks);
    uploadedId = req.url.split('/').at(-1);
    if (dropUpload) {
      dropUpload = false;
      res.writeHead(200, {'content-type':'text/plain','content-length':200});
      res.write('partial');
      setTimeout(() => req.socket.destroy(), 50);
      return;
    }
    const valid = crc32(uploaded).toString(16).padStart(8,'0') === req.headers['x-dormpanel-crc32'];
    res.writeHead(valid ? 200 : 422).end();
    return;
  }
  const fields = Object.fromEntries(new URLSearchParams(Buffer.concat(chunks).toString()));
  const action = fields._action;
  if (action === 'cancel') closed = true;
  if (action === 'submit') {
    finalPosts.push(fields);
    if (rejectFinal) {
      res.writeHead(422, {'content-type':'application/json'}).end(JSON.stringify({message:'配置需要修正'}));
      return;
    }
    operation = {revision:operation.revision+1,state:'pending',id:fields._operation,message:'请在 X08E 上核对并确认'};
  }
  if (action === 'management_state') {
    if (['memo','todo'].includes(fields.module)) {
      const [target,page,status,priority] = fields.target.split('~');
      sourceReads.push({target,page,status,priority});
      await new Promise(resolve => setTimeout(resolve,target === 'B' ? 350 : 50));
      if (target === 'B') {
        res.writeHead(422, {'content-type':'application/json'}).end(JSON.stringify({message:'来源已失效'}));
        return;
      }
      const items = [{id:'task-'+target,text:'任务 '+target,completed:false,occurrence:'0',plan:{
        priority:'HIGH',repeat:'NONE',anchor:{date:'2026-12-02',time:'20:00',offset:'+08:00'}
      }}];
      const body = target ? {target,page:Number(page),total:priority ? 1 : 60,writable:true,zone:'Asia/Shanghai',
        version:'version-'+target,body:'备忘 '+target,items} : {sources:sourceOptions};
      res.writeHead(200, {'content-type':'application/json'}).end(JSON.stringify({sourced:true,calendarOperation:operation,...body}));
      return;
    }
    res.writeHead(200, {'content-type':'application/json'}).end(JSON.stringify({calendarOperation:operation,
      version:'reminders-1', fields:[
        {key:'enabled',label:'提醒总开关',type:'checkbox',value:'false',enabled:true},
        {key:'tone',label:'音效',type:'select',value:'SOFT',enabled:true,options:[{value:'SOFT',label:'轻柔'}]},
        {key:'volume',label:'音量',type:'select',value:volume,enabled:true,
          options:[{value:'LOW',label:'低'},{value:'HIGH',label:'高'}]}],
      detail:'系统辅助通知已授权',unread:1,
      todoSources:sourceOptions.map(row => ({...row,selected:row.id==='A',available:true,status:'可用'})),
      records:[{id:'record-a',kind:'课程',title:'提醒样本',detail:'',time:Date.now(),read:false}]}));
    return;
  }
  if (action === 'management_submit' || action === 'transfer_submit') {
    managementPost = fields;
    operation = {revision:operation.revision+1,state:'pending',id:fields._operation,message:'请在 X08E 上核对并确认'};
  }
  if (action === 'calendar_submit') {
    lastPost = fields;
    operations.push(fields._operation);
    if (rejectCode) {
      res.writeHead(rejectCode, {'content-type':'application/json'});
      rejectCode = 0;
      res.end(JSON.stringify({field:'webcal_url',message:'链接或版本无效'}));
      return;
    }
    const checking = fields.kind.startsWith('ics_');
    operation = {revision:operation.revision+1,state:checking ? 'checking' : 'pending',id:fields._operation,
      message:checking ? 'X08E 正在检查 ICS 文件' : '请在 X08E 上核对并确认'};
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
  if (['calendar_state','calendar_status'].includes(action)) {
    if (action === 'calendar_state') stateReads++;
    if (++activeReads > 1) overlap = true;
    await new Promise(resolve => setTimeout(resolve, 35));
    activeReads--;
  }
  res.writeHead(200, {'content-type':'application/json'});
  const reply = JSON.stringify({qw,step,calendarOperation:operation, webcalPreview,
    ...(action === 'calendar_state' ? {calendar} : {}),
    ...(closed ? {message:'已关闭扫码会话'} : {}),
    ...(fields._operation ? {calendarReceipt:operation} : {}),
    ...(['submit','config_status'].includes(action) ? {configReceipt:operation, config:{...model, configVersion:1}} : {}),
    ...(['management_submit','management_status','transfer_submit','transfer_status'].includes(action) ? {receipt:operation,apkPhase} : {})});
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
  const click = id => until(() => evalJs(`(() => {
    const button = document.getElementById(${JSON.stringify(id)});
    if (button.matches(':disabled')) return false;
    button.click();
    return true;
  })()`)).catch(error => { throw new Error('Unable to click #' + id, {cause:error}); });
  const tab = name => evalJs('document.querySelector("[data-calendar='+name+']").click()');
  const category = name => evalJs('document.querySelector("[data-tab='+name+']").click()');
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
  async function cancelDiscard(checkIdle = false) {
    await category('ha');
    await waitFor("!$('submit').disabled");
    assert.equal(finalPosts.length,0);
    if (checkIdle) await stopsReading();
    await category('calendar');
    await waitFor('!busy');
  }
  await call('Runtime.enable');
  await call('Page.enable');
  await call('Page.addScriptToEvaluateOnNewDocument',{source:`
    const realSetTimeout = window.setTimeout;
    window.setTimeout = (fn, delay, ...args) => realSetTimeout(fn,
      [3000, 4000, 15000, 25000, 30000].includes(delay) ? delay / 10 : delay, ...args);
    window.testHidden = false;
    window.testOnline = true;
    window.confirmations = [];
    window.confirm = message => { window.confirmations.push(message); return Boolean(window.allowDiscard); };
    Object.defineProperty(document,"hidden",{get:() => window.testHidden});
    Object.defineProperty(navigator,"onLine",{get:() => window.testOnline});
  `});
  await call('Emulation.setDeviceMetricsOverride',{width:360,height:800,deviceScaleFactor:1,mobile:true});
  await call('Emulation.setEmulatedMedia',{features:[{name:'prefers-color-scheme',value:'light'}]});
  await call('Page.navigate',{url:'http://127.0.0.1:'+app.address().port+'/fixture/'});
  await waitFor("!$('home').hidden && $('nav').hidden");
  await category('ha');
  await waitFor("!$('ha').hidden");
  await evalJs('history.back()');
  await waitFor("!$('home').hidden");
  await category('calendar');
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
  await evalJs(`(() => {
    const manager = $('ha_manager');
    function press(text) {
      [...manager.querySelectorAll('button')].find(button => button.textContent === text).click();
    }
    function fill(selector, value) {
      const input = [...manager.querySelectorAll(selector)].at(-1);
      input.value = value;
      input.dispatchEvent(new Event('input',{bubbles:true}));
    }
    press('＋ 服务器');
    press('＋ 添加凭据');
    fill('input[type=password]', 'local-fixture-only');
    press('＋ 添加地址');
    fill('input[inputmode=url]', 'http://fallback.invalid:8123');
    press('＋ 添加地址');
    fill('input[inputmode=url]', 'http://fixture.invalid:8123');
    press('↑ 上移');
    const draft = $('ha_fleet').value;
    reconcileConfig({...model,ha:{...model.ha,live:'http://backup.invalid',state:'CONNECTED'}});
    if (!$('ha_status').textContent.includes('http://backup.invalid') ||
        !$('ha_status').textContent.includes('已连接')) throw new Error('HA status was not refreshed');
    if ($('ha_fleet').value !== draft || !$('include_ha').checked ||
        manager.querySelector('input[type=password]').value !== 'local-fixture-only')
      throw new Error('HA status refresh changed the draft');
  })()`);
  await waitFor("!busy");
  await click('webcal_edit_reset');
  await cancelDiscard(); // iCloud draft alone.
  await tab('icloud');
  await waitFor("!busy");
  for (const id of ['icloud_account_reset','icloud_selection_reset','icloud_interval_reset']) await click(id);
  await tab('webcal');
  await waitFor("!busy");
  await type('webcal_url',link);
  await cancelDiscard(); // Webcal draft alone.
  assert.equal(await evalJs("$('webcal_url').value"),link);
  await click('webcal_link_reset');
  await tab('f1');
  await waitFor("!busy && $('f1_status').textContent.includes('正在加载')");
  await click('f1_enabled');
  calendar.f1.seasons[0].loading = false;
  calendar.f1.seasons[0].updated = '2026-04-01';
  await waitFor("!busy && $('f1_status').textContent.includes('已有赛程缓存')");
  assert.ok(await evalJs("!$('f1_enabled').checked && !$('f1_save').disabled"));
  await click('f1_reset');
  await tab('ics');
  await waitFor("!busy && $('ics_target').options.length === 2");
  assert.equal(await evalJs('document.documentElement.scrollWidth'),320);
  assert.equal(await evalJs("$('ics_first').value + '/' + $('ics_last').value"),'2026-04-01/2026-04-30');
  assert.equal(await evalJs("$('ics_choices').querySelector(':checked').value"),'local');
  await evalJs("$('ics_name').focus()");
  await type('ics_name','文件草稿');
  await cancelDiscard();
  assert.equal(await evalJs("$('ics_name').value"),'文件草稿');
  await click('ics_edit_reset');
  await evalJs(`(() => {
    const selection = new DataTransfer();
    selection.items.add(new File([${JSON.stringify(fixtureIcs.toString())}], "fixture.ics", {type:"text/calendar"}));
    $("ics_target").value = "ics-source";
    $("ics_file").files = selection.files;
    $("ics_file").dispatchEvent(new Event("change"));
  })()`);
  assert.ok(await evalJs("$('ics_file').files[0].size > 16384"));
  await cancelDiscard(true);
  assert.equal(await evalJs("$('ics_file').files[0].name"),'fixture.ics');
  await evalJs("$('ics_name').focus()");
  await type('ics_name','文件草稿');
  calendar.ics.sources[0].visible = false;
  calendar.ics.sources[0].filename = 'latest.ics';
  calendar.ics.sources[0].version = 'file-2';
  await waitFor("!busy && $('ics_edit_draft').textContent.includes('已变化') && !$('ics_upload_rebase').hidden");
  assert.equal(await evalJs("$('ics_save').disabled"),true);
  assert.equal(await evalJs("$('ics_visible').checked"),false);
  assert.equal(await evalJs("document.activeElement.id"),'ics_name');
  assert.equal(await evalJs("$('ics_name').value"),'文件草稿');
  assert.equal(await evalJs("$('ics_file').files[0].name"),'fixture.ics');
  assert.match(await evalJs("$('ics_details').textContent"), /latest\.ics/);
  await click('ics_edit_reset');
  assert.equal(await evalJs("$('ics_name').value"),'文件来源');
  await tab('birthdays');
  await stopsReading();
  await tab('ics');
  await evalJs("window.testHidden=true; document.dispatchEvent(new Event('visibilitychange'))");
  await stopsReading();
  const icsHidden = stateReads;
  await evalJs("window.testHidden=false; document.dispatchEvent(new Event('visibilitychange'))");
  await until(() => stateReads > icsHidden);
  await evalJs("window.testOnline=false; window.dispatchEvent(new Event('offline'))");
  await stopsReading();
  const icsOffline = stateReads;
  await evalJs("window.testOnline=true; window.dispatchEvent(new Event('online'))");
  await until(() => stateReads > icsOffline);
  await waitFor('!busy');
  await click('ics_upload_rebase');
  await waitFor("!$('ics_send').matches(':disabled')");
  dropUpload = true;
  const beforeUpload = operations.length;
  await click('ics_send');
  await waitFor("!busy && $('ics_upload_status').textContent.includes('中断')");
  assert.equal(operations.length,beforeUpload);
  dropNext = true;
  await click('ics_send');
  await until(() => operations.length === beforeUpload + 1 && receipts.includes(operation.id));
  assert.equal(lastPost.version,'file-2');
  assert.equal(lastPost.upload_id,uploadedId);
  assert.deepEqual(uploaded,fixtureIcs);
  await waitFor("calendarOperation.state === 'checking'");
  assert.ok(!(await evalJs("JSON.stringify(sessionStorage) + JSON.stringify(localStorage)")).includes('private-file-fixture'));
  operation = {...operation,state:'cancelled',message:'已在 X08E 取消'};
  await read();
  await waitFor("!submitted && $('ics_file').files.length === 1");
  await click('ics_upload_reset');
  await type('ics_first','2026-04-03');
  await evalJs("$('ics_choices').querySelector('input[value=ics-source]').click()");
  await cancelDiscard();
  assert.equal(await evalJs("$('ics_first').value"),'2026-04-03');
  const icsDraft = "document.querySelector('[data-calendar=ics]').textContent.includes('草稿')";
  const checkExportDraft = async () => {
    assert.ok(await evalJs(icsDraft));
    assert.deepEqual(await evalJs("[...$('ics_choices').querySelectorAll(':checked')].map(input => input.value)"),['local','ics-source']);
    assert.equal(await evalJs("$('ics_first').value"),'2026-04-03');
  };
  calendar.ics.exportVersion = 'export-2';
  await waitFor("!busy && !$('ics_export_rebase').hidden && $('ics_export_preview').disabled");
  await checkExportDraft();
  await click('ics_export_rebase');
  for (const state of ['cancelled','failed']) {
    await waitFor("!$('ics_export_preview').matches(':disabled')");
    await click('ics_export_preview');
    await waitFor("calendarOperation.state === 'checking'");
    operation = {...operation,state,message:state === 'failed' ? '导出失败' : '已在 X08E 取消'};
    await read();
    await waitFor("!submitted");
    await checkExportDraft();
    assert.ok(await evalJs("$('ics_download').hidden"));
  }
  dropNext = true;
  const beforeExport = operations.length;
  await waitFor("!$('ics_export_preview').matches(':disabled')");
  await click('ics_export_preview');
  await until(() => operations.length === beforeExport + 1 && receipts.includes(operation.id));
  await waitFor("calendarOperation.state === 'checking'");
  await checkExportDraft();
  assert.equal(lastPost.ics_selected,'local,ics-source');
  assert.equal(lastPost.version,'export-2');
  assert.ok(await evalJs("$('ics_download').hidden"));
  calendar.ics.download = {id:operation.id,filename:'DormPanel-2026-04-01-2026-04-30.ics'};
  operation = {...operation,state:'success',message:'ICS 已确认，可在手机下载'};
  await read();
  await waitFor("!submitted && !$('ics_download').hidden && !(" + icsDraft + ")");
  const completedReads = stateReads;
  await until(() => stateReads > completedReads);
  await waitFor('!busy');
  assert.equal(await evalJs("$('ics_first').value"),'2026-04-03');
  assert.equal(await evalJs("$('ics_choices').querySelectorAll(':checked').length"),2);
  await call('Browser.setDownloadBehavior',{behavior:'allow',downloadPath:profile});
  await click('ics_download_link');
  await until(() => readFileSync(join(profile,calendar.ics.download.filename)).equals(fixtureIcs));
  await click('ics_download_link');
  await until(() => downloads === 2);
  assert.equal(operations.length,beforeExport + 1);
  await type('ics_last','2026-04-29');
  assert.ok(await evalJs(icsDraft));
  await click('ics_export_reset');
  assert.equal(await evalJs("$('ics_first').value + '/' + $('ics_last').value"),'2026-04-01/2026-04-30');
  assert.deepEqual(await evalJs("[...$('ics_choices').querySelectorAll(':checked')].map(input => input.value)"),['local']);
  assert.ok(await evalJs("!$('ics_download').hidden && !(" + icsDraft + ")"));
  await category('ha');
  await waitFor("!busy");
  const beforeFinal = await evalJs('window.confirmations.length');
  // A retained download is not a draft. The fixture rejects this request so the session stays open.
  rejectFinal = true;
  await click('submit');
  await waitFor("!busy && $('feedback').textContent === '配置需要修正'");
  assert.equal(await evalJs('window.confirmations.length'),beforeFinal);
  assert.equal(finalPosts.length,1);
  await category('calendar');
  await waitFor('!busy');
  await type('ics_last','2026-04-25');
  await category('ha');
  await evalJs('window.allowDiscard = true');
  rejectFinal = false;
  await click('submit');
  await waitFor("configPending && calendarOperation.state === 'pending'");
  await type('dav_url','http://draft.invalid/');
  model.ha.url = 'http://fixture.invalid:8123';
  model.ha.fleet = JSON.parse(finalPosts[1].ha_fleet);
  delete model.ha.fleet.servers[0].keys[0].token;
  model.ha.fleet.revision = 'updated';
  model.bases.include_ha = 1;
  model.dav.url = 'http://device-change.invalid/';
  model.bases.include_dav = 2;
  operation = {...operation,state:'success',message:'Home Assistant · 已保存'};
  await waitFor("!configPending && $('feedback').textContent.includes('已保存')");
  assert.equal(await evalJs('window.confirmations.length'),beforeFinal);
  assert.equal(finalPosts.length,2);
  const submittedHa = JSON.parse(finalPosts[1].ha_fleet).servers[0];
  assert.equal(submittedHa.addresses[0].url,'http://fixture.invalid:8123');
  assert.equal(submittedHa.addresses[1].key,submittedHa.keys[0].id);
  assert.equal(await evalJs("$('ha_fleet').value"),'');
  assert.equal(await evalJs("sessionStorage.getItem(configStorage)"),null);
  assert.equal(await evalJs("model.bases.include_dav"),0);
  assert.equal(await evalJs("$('dav_url').value"),'http://draft.invalid/');
  assert.match(await evalJs("$('feedback').textContent"),/设备基准已变化/);

  const choose = (module,value) => evalJs('(() => { const select = $(' + JSON.stringify(module + '_source') +
    '); select.value = ' + JSON.stringify(value) + '; select.dispatchEvent(new Event("change")); })()');
  const buttonText = (parent,label) => evalJs('[...$(' + JSON.stringify(parent) +
    ').querySelectorAll("button")].find(x => x.textContent === ' + JSON.stringify(label) + ').click()');
  const cancelManagement = async () => {
    operation = {...operation,state:'cancelled',message:'取消'};
    await waitFor("!modulePending");
  };
  await category('todo');
  await waitFor("$('todo_source').options.length === 4");
  await choose('todo','A');
  await waitFor("$('todo_content').textContent.includes('任务 A')");
  await evalJs("window.staleTodo = [...$('todo_content').querySelectorAll('button')].find(x => x.textContent === '删除')");
  await choose('todo','B');
  assert.equal(await evalJs("$('todo_content').querySelectorAll('button').length"),0);
  await evalJs("window.staleTodo.click()");
  await waitFor("$('todo_detail').textContent.includes('暂不可读取')");
  assert.equal(await evalJs("$('todo_content').textContent"),'');
  assert.equal(await evalJs("Boolean(modulePending)"),false);
  await choose('todo','B');
  await choose('todo','C');
  await waitFor("$('todo_content').textContent.includes('任务 C')");
  await buttonText('todo_content','删除');
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.equal(managementPost.target,'C');
  await cancelManagement();
  await choose('todo','A');
  await waitFor("$('todo_content').textContent.includes('任务 A')");
  await buttonText('todo_content','下一页');
  await waitFor("!busy && $('todo_content').textContent.includes('第 2 页')");
  await evalJs("const filterInput = $('todo_content').querySelector('[aria-label=优先级]'); filterInput.value='HIGH'; filterInput.dispatchEvent(new Event('change'));");
  await waitFor("!busy && $('todo_content').textContent.includes('优先级 高')");
  assert.deepEqual(sourceReads.at(-1),{target:'A',page:'0',status:'all',priority:'HIGH'});
  await call('Emulation.setTimezoneOverride',{timezoneId:'UTC'});
  await buttonText('todo_content','编辑');
  await evalJs("$('todo_content').querySelector('form').requestSubmit()");
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.equal(JSON.parse(managementPost.value).plan.anchor.offset,'+08:00');
  await cancelManagement();
  await evalJs("$('todo_content').querySelector('input[type=time]').value='21:30'; $('todo_content').querySelector('form').requestSubmit()");
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.deepEqual(JSON.parse(managementPost.value).plan.anchor,{date:'2026-12-02',time:'21:30',offset:'',zone:'Asia/Shanghai'});
  await cancelManagement();
  await category('memo');
  await waitFor("$('memo_source').options.length === 4");
  await choose('memo','A');
  await waitFor("Boolean($('memo_content').querySelector('textarea'))");
  await evalJs("window.allowDiscard = false; const memo = $('memo_content').querySelector('textarea'); memo.value = '草稿'; memo.dispatchEvent(new Event('input'));");
  await choose('memo','B');
  assert.equal(await evalJs("$('memo_source').value + $('memo_content').querySelector('textarea').value"),'A草稿');
  await evalJs('window.allowDiscard = true');
  await choose('memo','B');
  await waitFor("$('memo_detail').textContent.includes('暂不可读取')");
  assert.equal(await evalJs("Boolean($('memo_content').querySelector('textarea'))"),false);
  await category('reminders');
  await waitFor("$('reminders_fields').querySelector('input')");
  await evalJs("$('reminders_fields').querySelector('input').click(); $('reminders_fields').querySelector('button').click()");
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  operation = {...operation,state:'cancelled',message:'已在 X08E 取消'};
  await waitFor("!modulePending && $('feedback').textContent.includes('取消')");
  assert.equal(await evalJs("$('reminders_fields').querySelector('input').checked"),true);
  await evalJs("const picks = $('reminders_fields').querySelectorAll('details input'); picks[1].click(); picks[2].click();" +
    "const vol = [...$('reminders_fields').querySelectorAll('select')].at(-1);" +
    "vol.value = 'HIGH'; vol.dispatchEvent(new Event('input')); vol.closest('article').querySelector('button').click();");
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  volume = 'HIGH';
  operation = {...operation,state:'success',message:'提醒设置已保存'};
  await waitFor("!modulePending && !busy && $('reminders_fields').querySelectorAll('details input:checked').length === 3");
  await buttonText('reminders_fields','保存所选来源');
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.deepEqual(JSON.parse(managementPost.value),['A','B','C']);
  await cancelManagement();
  await buttonText('reminders_fields','在 X08E 试听当前音效');
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.equal(managementPost.key,'previewSound');
  await cancelManagement();
  await buttonText('reminders_fields','在 X08E 预览提醒卡片');
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.equal(managementPost.key,'previewCard');
  await cancelManagement();
  await evalJs("$('reminder_records').querySelector('input').checked = true");
  await buttonText('reminder_records','清理选中记录');
  await waitFor("modulePending && calendarOperation.state === 'pending'");
  assert.deepEqual(JSON.parse(managementPost.value),['record-a']);
  await cancelManagement();
  await evalJs("submitTransfer('apk',portalId())");
  await waitFor("transferPending && calendarOperation.state === 'pending'");
  operation = {...operation,state:'running',message:'X08E 正在处理'};
  apkPhase = 'android';
  await evalJs('checkTransfer()');
  assert.match(await evalJs("$('feedback').textContent"),/已进入 Android 安装流程/);
  await call('Emulation.setEmulatedMedia',{features:[{name:'prefers-color-scheme',value:'dark'}]});
  await call('Emulation.setDeviceMetricsOverride',{width:320,height:680,deviceScaleFactor:1,mobile:true});
  assert.equal(await evalJs('document.documentElement.scrollWidth'),320);
  await click('cancel');
  await waitFor("ended && !$('webcal_url').value");
  assert.match(await evalJs("$('feedback').textContent"),/APK 最终结果尚未核对/);
  assert.ok(await evalJs("$('ics_download').hidden && !$('ics_file').files.length"));
  await stopsReading();
  assert.equal(overlap,false);
  assert.ok(responses.every(response => !response.includes(token)));
  assert.ok(responses.every(response => !response.includes('private-file-fixture')));
  assert.deepEqual(errors,[]);
  console.log('Calendar portal browser regression passed');
} finally {
  socket?.close();
  chrome.kill();
  app.close();
  try { rmSync(profile,{recursive:true,force:true}); } catch { /* Chromium is still releasing its profile. */ }
}
