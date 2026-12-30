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
 let token
 async function api(path,body){
  const headers={'content-type':'application/json'}
  if(token)headers.authorization='Bearer '+token
  const r=await fetch('http://127.0.0.1:'+port+'/api/'+path,{method:body?'POST':'GET',headers,body:JSON.stringify(body)})
  assert.ok(r.ok,String(r.status))
  return r.json()
 }
 const account={username:'ios',password:crypto.randomUUID()}
 await api('setup',account)
 const login=await api('auth/login',{...account,mode:'device',platform:'ios'})
 token=login.deviceToken
 const path='spaces/'+login.spaces[0].id+'/'
 const state=run('course',{}, {title:'iOS 课程',startMinute:490,endMinute:540,day:2})
 const body={clientMutationId:crypto.randomUUID(),baseRevision:0,state}
 const saved=await api(path+'sync',body)
 token='invalid'
 await assert.rejects(api(path+'sync',body),/401/)
 const renewal=await api('auth/login',{...account,mode:'device',platform:'ios'})
 assert.ok(renewal.spaces.some(s=>s.id===login.spaces[0].id))
 token=renewal.deviceToken
 const retry=await api(path+'sync',body)
 assert.equal(saved.revision,retry.revision)
 assert.ok(retry.idempotent)
 const remote=await api(path+'state')
 assert.deepEqual(run('validate',remote.state),state)
 const draft=structuredClone(state)
 draft.entries[0].location='A100'
 const other=structuredClone(state)
 other.entries[0].title='新名称'
 const replay=run('replay',draft,{base:state,remote:other})
 assert.equal(replay.entries[0].title,'新名称')
 assert.equal(replay.entries[0].location,'A100')
 console.log('Device login, first sync, replay and server receipts OK')
}finally{await app.close();rmSync(dir,{recursive:true,force:true})}
