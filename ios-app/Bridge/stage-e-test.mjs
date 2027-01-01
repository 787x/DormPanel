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

// Regression 1: count >= 160 with conflicting branches in carrier epoch must NOT deadlock;
// it must allow resolving conflicts first and publishing a converging commit (count < 255).
{
 const writerId=crypto.randomUUID()
 const base=run('course',{}, {title:'高容冲突',day:2,startMinute:480,endMinute:570,location:'原教室'})
 const root=run('davPlan',base,{create:true,format:4,writerId})
 const descriptor={datasetId:root.datasetId,hash:root.descriptorHash}
 const node=o=>run('davInspect',{}, {path:o.path,bytes:o.bytes,expectedFormat:4})
 const seed={writerId,format:4,descriptor,baselinePath:root.baselinePath,localBaseState:base,
  tips:[root.baselinePath],tipNodes:{[root.baselinePath]:node(root.objects[1])},
  tipStates:{[root.baselinePath]:base},tipCommonState:base}
 const sA=structuredClone(base); sA.entries[0].location='分支A'
 const sB=structuredClone(base); sB.entries[0].location='分支B'
 const bA=run('davPlan',sA,{...seed,writerId:crypto.randomUUID()}).objects[0]
 const bB=run('davPlan',sB,{...seed,writerId:crypto.randomUUID()}).objects[0]
 const highArgs={...seed,tips:[bA.path,bB.path],
  tipNodes:{[bA.path]:node(bA),[bB.path]:node(bB)},
  tipStates:{[bA.path]:sA,[bB.path]:sB},
  epochCounts:{[root.activeEpoch]:160}}
 const sLocal=structuredClone(base); sLocal.entries[0].location='本机分支'
 const c1=run('davPlan',sLocal,highArgs)
 assert.equal(c1.status,'CONFLICT')
 assert.equal(c1.conflictScope,'remote')
 const choices={[c1.conflicts[0].key]:'remote'}
 const c2=run('davPlan',sLocal,{...highArgs,choice:choices})
 assert.equal(c2.status,'CONFLICT')
 assert.equal(c2.conflictScope,'local')
 choices[c2.conflicts[0].key]='local'
 const resolved=run('davPlan',sLocal,{...highArgs,choice:choices})
 assert.equal(resolved.status,'PUBLISH')
 assert.equal(resolved.objects.length,1)
 assert.equal(resolved.state.entries[0].location,'本机分支')
 console.log('Stage E high-capacity conflict resolveSourceFirst OK')
}

// Regression 2: ROTATE with a late commit in an older epoch must join carrier parents
// using carrierCommonState (common(parents)), NOT tipCommonState (common(all tips)),
// so davVerifyObject accepts the generated checkpoint.
{
 const writerId=crypto.randomUUID()
 const g1State=run('course',{}, {title:'初始课',day:1,startMinute:480,endMinute:540,location:'L0'})
 const root=run('davPlan',g1State,{create:true,format:4,writerId})
 const descriptor={datasetId:root.datasetId,hash:root.descriptorHash}
 const node=o=>run('davInspect',{}, {path:o.path,bytes:o.bytes,expectedFormat:4})
 const g1Node=node(root.objects[1])

 // Late branch off epoch 1
 const lateState=run('course',g1State,{title:'迟到课',day:5,startMinute:600,endMinute:660})
 const lateObj=run('davPlan',lateState,{
  writerId:crypto.randomUUID(),format:4,descriptor,
  tips:[root.baselinePath],tipNodes:{[root.baselinePath]:g1Node},tipStates:{[root.baselinePath]:g1State},
  baselinePath:root.baselinePath,localBaseState:g1State
 }).objects[0]
 const lateNode=node(lateObj)

 // Rotate epoch 1 -> epoch 2 (g2)
 const rot1Local=structuredClone(g1State); rot1Local.entries[0].location='TriggerRotate'
 const rot1=run('davPlan',rot1Local,{
  writerId,format:4,descriptor,
  tips:[root.baselinePath],tipNodes:{[root.baselinePath]:g1Node},tipStates:{[root.baselinePath]:g1State},
  epochCounts:{[root.activeEpoch]:160},baselinePath:root.baselinePath,localBaseState:g1State
 })
 assert.equal(rot1.status,'ROTATE')
 const g2Obj=rot1.objects[0]
 const g2Node=node(g2Obj)

 // Two non-conflicting commits on epoch 2 (each adding an independent course from g2)
 const p1State=run('course',g1State,{title:'E2-课1',day:2,startMinute:480,endMinute:540,location:'E2-1'})
 const p2State=run('course',g1State,{title:'E2-课2',day:3,startMinute:480,endMinute:540,location:'E2-2'})
 const p1Obj=run('davPlan',p1State,{
  writerId:crypto.randomUUID(),format:4,descriptor,activeEpoch:g2Node.epochId,
  tips:[g2Obj.path],tipNodes:{[g2Obj.path]:g2Node},tipStates:{[g2Obj.path]:g1State},
  baselinePath:g2Obj.path,localBaseState:g1State
 }).objects[0]
 const p2Obj=run('davPlan',p2State,{
  writerId:crypto.randomUUID(),format:4,descriptor,activeEpoch:g2Node.epochId,
  tips:[g2Obj.path],tipNodes:{[g2Obj.path]:g2Node},tipStates:{[g2Obj.path]:g1State},
  baselinePath:g2Obj.path,localBaseState:g1State
 }).objects[0]
 const p1Node=node(p1Obj), p2Node=node(p2Obj)

 // Simulate g2 having a distinct state from g1 by modifying tipCommonState to differ on an unrelated field
 const staleTipCommon=structuredClone(g1State)
 staleTipCommon.entries[0].location='STALE-E1'
 const rot2=run('davPlan',p1State,{
  writerId,format:4,descriptor,activeEpoch:g2Node.epochId,
  tips:[lateObj.path,p1Obj.path,p2Obj.path],
  tipNodes:{[lateObj.path]:lateNode,[p1Obj.path]:p1Node,[p2Obj.path]:p2Node},
  tipStates:{[lateObj.path]:lateState,[p1Obj.path]:p1State,[p2Obj.path]:p2State},
  tipCommonState:staleTipCommon,
  carrierCommonState:g1State,
  epochCounts:{[g2Node.epochId]:160},
  baselinePath:p1Obj.path,localBaseState:p1State
 })
 assert.equal(rot2.status,'ROTATE')
 const cpObj=rot2.objects[0]
 const verified=run('davVerify',{}, {
  path:cpObj.path,bytes:cpObj.bytes,descriptor,expectedFormat:4,
  refNodes:{[p1Obj.path]:p1Node,[p2Obj.path]:p2Node},
  refStates:{[p1Obj.path]:p1State,[p2Obj.path]:p2State},
  checkpointCommonState:g1State,redundantCheckpointSource:false,memberCount:0,primaryJumps:[]
 })
 assert.equal(verified.type,2)
 assert.equal(verified.epochNumber,3)
 console.log('Stage E ROTATE carrierCommonState parity OK')
}

// Regression 3: Unknown required:true sharedRecords block local writes & publishes;
// unknown required:false sharedRecords are preserved read-only across local edits.
{
 const base=run('course',{}, {title:'扩展保护',day:4,startMinute:600,endMinute:660})
 const requiredState=structuredClone(base)
 requiredState.sharedRecords=[{
  typeId:'future.cap',recordId:'rec-1',schemaVersion:1,required:true,dependencies:[],payload:'0102'
 }]
 assert.throws(()=>run('course',requiredState,{title:'新课',day:5,startMinute:480,endMinute:540}),/Unsupported required capability/)
 assert.throws(()=>run('davPlan',requiredState,{writerId:crypto.randomUUID(),format:4,create:true}),/Unsupported required capability/)

 const optionalState=structuredClone(base)
 optionalState.sharedRecords=[{
  typeId:'future.opt',recordId:'opt-1',schemaVersion:1,required:false,dependencies:[],payload:'abcd'
 }]
 const edited=run('course',optionalState,{title:'新课',day:5,startMinute:480,endMinute:540})
 assert.equal(edited.entries.length,2)
 assert.deepEqual(edited.sharedRecords,optionalState.sharedRecords)
 console.log('Stage E unknown sharedRecords writable/opaque protection OK')
}

