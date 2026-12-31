// Exchange actual DPV3 objects via an isolated, write-once store. The JVM
// step between seed and verify uses Android's V3Engine and V3History.
import assert from 'node:assert/strict'
import {readFileSync,writeFileSync,mkdtempSync} from 'node:fs'
import {join} from 'node:path'
import {run} from './test.mjs'
import {decode} from '../../fnos-app/src/v3-protocol.mjs'
import {Budget,parseListing} from '../../fnos-app/src/v3-store.mjs'
import {IndexedV3Cache} from '../../fnos-app/src/v3-index.mjs'
import {V3Journal} from '../../fnos-app/src/v3-transaction.mjs'
import {V3Engine} from '../../fnos-app/src/v3-engine.mjs'

const dir=process.env.IOS_INTEROP_DIR
assert(dir && ['seed','verify','local'].includes(process.argv[2]))
for(const format of [3,4]){
 const file=join(dir,format+'.json')
 const port=Number(readFileSync(join(dir,'port')))
 const base=new URL('http://127.0.0.1:'+port+'/dormpanel-sync-v3'+(format===4?'-shared':'')+'/')
 async function request(method,path,body){
  const response=await fetch(new URL(path,base),{method,body,redirect:'error',signal:AbortSignal.timeout(10000)})
  const data=Buffer.from(await response.arrayBuffer())
  if(method==='GET'&&response.status===404)return null
  assert.ok(response.ok||(method==='MKCOL'&&response.status===405),method+' '+path+' '+response.status)
  return data
 }
 // The fnOS production endpoint policy rejects loopback. Use the test
 // transport with the real listing parser, history, index and journal.
 const remote={
  read:p=>request('GET',p),
  async putOnce(p,b){
   await request('MKCOL','')
   let folder=''
   for(const part of p.split('/').slice(0,-1)){
    folder+=part+'/'
    await request('MKCOL',folder)
   }
   await request('PUT',p,b)
   assert.deepEqual(await this.read(p),b)
  },
  async list(scope){
   const data=await request('PROPFIND',scope)
   return parseListing(data.toString(),new URL(scope,base),scope)
  }
 }
 if(process.argv[2]==='seed'){
  const writerId=crypto.randomUUID()
  const state=run('course',{}, {title:'iOS',day:3,startMinute:480,endMinute:570,location:'A'})
  const root=run('davPlan',state,{writerId,format,create:true})
  const files=Object.fromEntries(root.objects.map(o=>[o.path,o.bytes]))
  for(const obj of root.objects)await remote.putOnce(obj.path,Buffer.from(obj.bytes,'base64'))
  const late=run('dav',run('course',state,{title:'离线',day:5,startMinute:600,endMinute:660}),
   {writerId,format,files,baseline:root.baseline})
  writeFileSync(file,JSON.stringify({root,late}),{flag:'wx'})
  continue
 }
 const {root,late}=JSON.parse(readFileSync(file))
 const local=process.argv[2]==='local'
 for(const obj of late.objects)await remote.putOnce(obj.path,Buffer.from(obj.bytes,'base64'))
 const folder=mkdtempSync(join(dir,'fnos-'))
 const journal=await new V3Journal(folder).open()
 try{
  const engine=new V3Engine(journal,crypto.randomUUID())
  await engine.bind(decode(await remote.read(root.descriptorPath)),root.descriptorHash)
  async function settle(){
   for(let i=0;i<5;i++){
    const budget=new Budget()
    try{await engine.round(remote,new IndexedV3Cache(folder,budget),budget,{discoverySteps:32})}
    catch(e){if(i===4||!e.message.includes('incomplete'))throw e}
   }
  }
  await settle()
  const state=structuredClone(journal.value.local)
  const original=state.entries.find(e=>e.id===root.state.entries[0].id)
  assert.equal(original.location,local?'A':'Android')
  assert.ok(state.entries.some(e=>e.title==='离线'))
  const before=structuredClone(state)
  const baselinePath=journal.value.baselinePath
  original.title='fnOS'
  await engine.edit(state)
  await settle()
  const files={}
  async function collect(scope){
   for(const path of await remote.list(scope)){
    if(path.endsWith('/'))await collect(path)
    else files[path]=(await remote.read(path)).toString('base64')
   }
  }
  await collect('')
  const pulled=run('dav',{}, {format,files,writerId:crypto.randomUUID()})
  assert.equal(pulled.objects.length,0)
  assert.deepEqual(pulled.state.entries,journal.value.local.entries)
  assert.equal(pulled.state.entries.find(e=>e.id===original.id).title,'fnOS')
  // Conflict with a second offline iOS edit based on the pre-fnOS snapshot.
  const tip=journal.value.baselinePath
  const draft=structuredClone(before)
  draft.entries.find(e=>e.id===original.id).title='iOS 决策'
  const args={format,writerId:crypto.randomUUID(),baselinePath,localBaseState:before,
   descriptor:{datasetId:root.datasetId,hash:root.descriptorHash},
   tips:[tip],tipStates:{[tip]:pulled.state},
   tipNodes:{[tip]:run('davInspect',{}, {path:tip,bytes:files[tip],expectedFormat:format})}}
  const conflict=run('davPlan',draft,args)
  assert.equal(conflict.status,'CONFLICT')
  args.choice=Object.fromEntries(conflict.conflicts.map(c=>[c.key,'local']))
  const decided=run('davPlan',draft,args)
  assert.equal(decided.status,'PUBLISH')
  for(const o of decided.objects)await remote.putOnce(o.path,Buffer.from(o.bytes,'base64'))
  await settle()
  assert.deepEqual(journal.value.local.entries,decided.state.entries)
  assert.equal(journal.value.local.entries.find(e=>e.id===original.id).title,'iOS 决策')
  assert.deepEqual(journal.value.local.classOverrides,decided.state.classOverrides)
  console.log('DPV3/'+format,local?'iOS → fnOS → iOS':'iOS → Android rotation → late edit → fnOS → iOS','OK')
 }finally{await journal.close()}
}
