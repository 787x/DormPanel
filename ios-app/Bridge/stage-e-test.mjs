import assert from 'node:assert/strict'
import {run} from './test.mjs'
import {decode} from '../../fnos-app/src/v3-protocol.mjs'

for (const format of [3,4]) {
 const writerId=crypto.randomUUID()
 const base=run('course',{}, {title:'测试',day:3,startMinute:480,endMinute:570,location:'原值'})
 if(format===3) delete base.sharedRecords
 const edit=location=>{
  const state=structuredClone(base)
  state.entries[0].location=location
  return state
 }
 const root=run('davPlan',base,{create:true,format,writerId})
 const descriptor={datasetId:root.datasetId,hash:root.descriptorHash}
 const node=o=>run('davInspect',{}, {path:o.path,bytes:o.bytes,expectedFormat:format})
 const seed={writerId,format,descriptor,baselinePath:root.baselinePath,localBaseState:base,
  tips:[root.baselinePath],tipNodes:{[root.baselinePath]:node(root.objects[1])},
  tipStates:{[root.baselinePath]:base},tipCommonState:base}
 const branches=['甲','乙','丙'].map(location=>{
  const state=edit(location)
  const obj=run('davPlan',state,{...seed,writerId:crypto.randomUUID()}).objects[0]
  return {obj,state}
 })
 const args={...seed,tips:branches.map(b=>b.obj.path),
  tipNodes:Object.fromEntries(branches.map(b=>[b.obj.path,node(b.obj)])),
  tipStates:Object.fromEntries(branches.map(b=>[b.obj.path,b.state]))}
 for(const tips of [args.tips,[...args.tips].reverse()]){
  for(const target of ['甲','乙','丙','本机']){
   const choice={}
   for(let round=0;round<=3;round++){
    const plan=run('davPlan',edit('本机'),{...args,tips,choice})
    if(round===3){
     assert.equal(plan.status,'PUBLISH')
     assert.equal(plan.state.entries[0].location,target)
     assert.equal(decode(Buffer.from(plan.objects[0].bytes,'base64')).state.entries[0].location,target)
     break
    }
    assert.equal(plan.status,'CONFLICT')
    assert.equal(plan.conflictScope,round===2?'local':'remote')
    assert.equal(plan.conflicts.length,1)
    const group=plan.conflicts[0]
    assert.ok(!Object.hasOwn(choice,group.key))
    choice[group.key]=JSON.stringify(group.remote).includes(target)?'remote':'local'
   }
  }
 }
}
console.log('Stage E scoped decisions and published bytes OK')
