import {run} from './test.mjs'
import {createSyncServer} from '../../sync-server/src/server.mjs'
import {mkdtempSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import assert from 'node:assert/strict'

const dir=mkdtempSync(join(tmpdir(),'dorm-ios-'))
const app=await createSyncServer({dbPath:join(dir,'test.sqlite'),webDir:dir,publicUrl:'http://localhost'})
try{
 const {port}=await app.listen(0,'127.0.0.1')
 const base='http://127.0.0.1:'+port+'/api/'
 let token

 async function api(path,body,opts={}){
  const headers={'content-type':'application/json',...(opts.headers??{})}
  if(opts.bearer!==undefined){
   if(opts.bearer)headers.authorization='Bearer '+opts.bearer
  }else if(token){
   headers.authorization='Bearer '+token
  }
  const method=opts.method??(body!==undefined?'POST':'GET')
  const r=await fetch(base+path,{method,headers,body:body!==undefined?JSON.stringify(body):undefined})
  if(!opts.raw){
   assert.ok(r.ok,`${method} ${path} -> ${r.status}`)
   return r.json()
  }
  return r
 }

 // 1. Connection test (/api/health & /api/bootstrap)
 const health=await api('health',undefined,{bearer:''})
 assert.equal(health.ok,true)
 const boot=await api('bootstrap',undefined,{bearer:''})
 assert.equal(boot.needsSetup,true)

 // 2. Setup & device login
 const account={username:'ios',password:crypto.randomUUID()}
 await api('setup',account,{bearer:''})
 const login=await api('auth/login',{...account,mode:'device',platform:'ios',deviceName:'iPhone 16'},{bearer:''})
 token=login.deviceToken
 assert.ok(token)

 // 3. Create a new space directly from iOS device client
 const initialState=run('course',{}, {title:'初始空间课程',startMinute:480,endMinute:540,day:1})
 const createdSpace=await api('spaces',{name:'2026 春季课表',initialState})
 assert.equal(createdSpace.space.name,'2026 春季课表')
 const spaceId=createdSpace.space.id
 const path='spaces/'+spaceId+'/'

 // 4. Sync, 401 credential renewal, idempotent retry
 const state=run('course',initialState,{title:'iOS 课程',startMinute:490,endMinute:540,day:2})
 const body={clientMutationId:crypto.randomUUID(),baseRevision:createdSpace.space.currentRevision,state}
 const saved=await api(path+'sync',body)
 token='invalid'
 await assert.rejects(api(path+'sync',body),/401/)
 const renewal=await api('auth/login',{...account,mode:'device',platform:'ios',deviceName:'iPhone 16 Renewed'},{bearer:''})
 assert.ok(renewal.spaces.some(s=>s.id===spaceId))
 token=renewal.deviceToken
 const retry=await api(path+'sync',body)
 assert.equal(saved.revision,retry.revision)
 assert.ok(retry.idempotent)

 // 5. Revision history list, diff comparison, and revert
 const revList=await api(path+'revisions?limit=20')
 assert.ok(revList.revisions.length>=2)
 const rev1Detail=await api(path+'revisions/1')
 assert.equal(rev1Detail.revision,1)
 assert.ok(rev1Detail.diffAgainstCurrent)

 const reverted=await api(path+'revert',{revision:1})
 assert.ok(reverted.revision>saved.revision)
 assert.equal(reverted.state.entries.length,1)

 // 6. Concurrent local edit replay
 const draft=structuredClone(state)
 draft.entries[0].location='A100'
 const other=structuredClone(state)
 other.entries[0].title='新名称'
 const replay=run('replay',draft,{base:state,remote:other})
 assert.equal(replay.entries[0].title,'新名称')
 assert.equal(replay.entries[0].location,'A100')

 // 7. Admin session flow: generate pairing code, pair second device, rename space, list & revoke device
 const sessionRes=await api('auth/login',account,{bearer:'',raw:true})
 assert.equal(sessionRes.status,200)
 const setCookie=sessionRes.headers.get('set-cookie')||''
 const cookie=setCookie.split(';')[0]
 const sessionBody=await sessionRes.json()
 const csrf=sessionBody.user.csrfToken
 assert.ok(cookie&&csrf)

 const adminHeaders={cookie,'x-csrf-token':csrf}
 // Device token must NOT bypass sessionOnly boundaries
 const forbiddenDevices=await api('devices',undefined,{raw:true})
 assert.equal(forbiddenDevices.status,403)

 const pairing=await api(path+'pairing',{},{bearer:'',headers:adminHeaders})
 assert.match(pairing.code,/^[A-Z0-9]{6}$/)

 const paired=await api('pair/exchange',{code:pairing.code,deviceName:'iPad Pro',platform:'ios'},{bearer:''})
 assert.equal(paired.space.id,spaceId)
 assert.ok(paired.deviceToken)

 const renamed=await api('spaces/'+spaceId,{name:'重命名后的课表'},{method:'PATCH',bearer:'',headers:adminHeaders})
 assert.equal(renamed.space.name,'重命名后的课表')

 const devices=await api('devices',undefined,{bearer:'',headers:adminHeaders})
 assert.ok(devices.devices.some(d=>d.id===paired.device.id))

 await api('devices/'+paired.device.id,undefined,{method:'DELETE',bearer:'',headers:adminHeaders})
 const afterRevoke=await api(path+'state',undefined,{bearer:paired.deviceToken,raw:true})
 assert.equal(afterRevoke.status,401)

 // 8. Lossless round-trip: Server state -> WebDAV v3 -> Server state
 const davPlan=run('davPlan',reverted.state,{writerId:crypto.randomUUID(),format:4,create:true})
 assert.equal(davPlan.status,'CREATE')
 const backToServer=await api(path+'sync',{
  clientMutationId:crypto.randomUUID(),
  baseRevision:reverted.revision,
  state:davPlan.state
 })
 assert.equal(backToServer.state.entries.length,1)

 console.log('Server health, space create, revisions/diff/revert, pairing, device revoke, replay & round-trip OK')
}finally{await app.close();rmSync(dir,{recursive:true,force:true})}
