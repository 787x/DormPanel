// Exchange actual DPV3 objects via an isolated, write-once store. The JVM
// step between seed and verify uses Android's V3Engine and V3History.
import assert from 'node:assert/strict'
import {readFileSync,writeFileSync,mkdtempSync} from 'node:fs'
import {join} from 'node:path'
import {run} from './test.mjs'
import {decode} from '../../fnos-app/src/v3-protocol.mjs'
import {Budget} from '../../fnos-app/src/v3-store.mjs'
import {IndexedV3Cache} from '../../fnos-app/src/v3-index.mjs'
import {V3Journal} from '../../fnos-app/src/v3-transaction.mjs'
import {V3Engine} from '../../fnos-app/src/v3-engine.mjs'

const dir=process.env.IOS_INTEROP_DIR
assert(dir && ['seed','verify','local'].includes(process.argv[2]))
for(const format of [3,4]){
 const file=join(dir,format+'.json')
 if(process.argv[2]==='seed'){
  const writerId=crypto.randomUUID()
  const state=run('course',{}, {title:'iOS',day:3,startMinute:480,endMinute:570,location:'A'})
  const root=run('davPlan',state,{writerId,format,create:true})
  const files=Object.fromEntries(root.objects.map(o=>[o.path,o.bytes]))
  const late=run('dav',run('course',state,{title:'离线',day:5,startMinute:600,endMinute:660}),
   {writerId,format,files,baseline:root.baseline})
  writeFileSync(file,JSON.stringify({root,files,late}),{flag:'wx'})
  continue
 }
 const {root,files,late}=JSON.parse(readFileSync(file))
 const local=process.argv[2]==='local'
 if(!local)Object.assign(files,JSON.parse(readFileSync(join(dir,format+'.android.json'))))
 const remote={
  async read(p){return files[p]?Buffer.from(files[p],'base64'):null},
  async putOnce(p,b){assert(!files[p]);files[p]=b.toString('base64')},
  async list(scope){
   const children=Object.keys(files).filter(p=>p.startsWith(scope)).map(p=>{
    const tail=p.slice(scope.length)
    return scope+(tail.includes('/')?tail.split('/')[0]+'/':tail)
   })
   return [...new Set(children)].sort()
  }
 }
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
  original.title='fnOS'
  await engine.edit(state)
  await settle()
  const pulled=run('dav',{}, {format,files,writerId:crypto.randomUUID()})
  assert.equal(pulled.objects.length,0)
  assert.deepEqual(pulled.state.entries,journal.value.local.entries)
  assert.equal(pulled.state.entries.find(e=>e.id===original.id).title,'fnOS')
  console.log('DPV3/'+format,local?'iOS → fnOS → iOS':'iOS → Android rotation → late edit → fnOS → iOS','OK')
 }finally{await journal.close()}
}
