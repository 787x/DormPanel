import {encode,decode,sha,ZERO,ZERO_HASH,businessHash} from '../../fnos-app/src/v3-protocol.mjs'
import {merge,emptyState,same} from '../../fnos-app/src/merge.mjs'
import {ensure} from '../../fnos-app/src/protocol.mjs'
import {Registry,wireRecords} from '../../fnos-app/src/shared-records.mjs'
import {sharedTypes} from '../../fnos-app/src/shared-types.mjs'
import {randomUUID} from './runtime.js'

const sharedRegistry = new Registry(sharedTypes)
const sharedAdapters = [...sharedRegistry.adapters.values()]

export function objectPath(o){
 const prefix='dataset-'+o.datasetId+'/'
 const leaf=o.type===1?'':'epochs/'+o.epochId.replaceAll('-','').match(/../g).join('/')+'/'
 return prefix+leaf+['','descriptor','genesis','commit','transition'][o.type]+'-'+o.objectId+'.dpv'
}
function candidate(o){
 const bytes=encode(o,{registry:sharedRegistry})
 return {path:objectPath(o),bytes:bytes.toString('base64'),hash:sha(bytes),type:o.type,objectId:o.objectId,epochId:o.epochId,epochNumber:o.epochNumber,datasetId:o.datasetId,descriptorHash:o.descriptorHash}
}
const ref=({type,epochId,epochNumber,objectId,hash},role=1)=>({role,type,epochId,epochNumber,objectId,hash})
const refPath=(datasetId,r)=>objectPath({...r,datasetId})
const keyRefs=refs=>JSON.stringify(refs.map(r=>({...r,role:2})).sort((a,b)=>a.objectId<b.objectId?-1:1))

function runMerge(base,local,remote,select=null){
 return merge(base,local,remote,select,new Set(),sharedAdapters)
}

function joinStates(base,states){
 ensure(states.length>0&&states.length<=64,'并发分支超出预算')
 if(states.length===1)return states[0]
 function combine(a,b){
  const result=runMerge(base,a,b)
  ensure(!result.conflicts.length,'远端分支存在冲突，请先处理')
  return result.state
 }
 for(let i=0;i<states.length;i++)for(let j=0;j<i;j++)combine(states[i],states[j])
 return states.reduce(combine)
}

/**
 * Inspect and validate a single .dpv object against its path, protocol format and domain rules.
 * Used by the persistent object cache and incremental discovery pipeline.
 */
export function davInspectObject({path,bytes,expectedFormat}){
 const raw=Buffer.from(bytes,'base64')
 const o=decode(raw,{registry:sharedRegistry})
 const expectedPath=objectPath(o)
 ensure(!path||expectedPath===path,'路径与对象身份不匹配')
 const fmt=o.format??3
 if(expectedFormat!==undefined&&expectedFormat!==null){
  ensure(fmt===expectedFormat,'协议版本不匹配')
 }
 if(o.state)sharedRegistry.validate(wireRecords(o.state.sharedRecords??[]))
 const hash=sha(raw)
 return {
  path:expectedPath,
  objectId:o.objectId,
  hash,
  type:o.type,
  format:fmt,
  datasetId:o.datasetId,
  epochId:o.epochId,
  epochNumber:o.epochNumber,
  descriptorHash:o.descriptorHash,
  writerId:o.writerId,
  refs:o.refs,
  refPaths:o.refs.map(r=>({role:r.role,path:refPath(o.datasetId,r),hash:r.hash})),
  businessHash:o.state?businessHash(o.state,{registry:sharedRegistry}):null,
  size:raw.length,
  hasState:o.state!==null&&o.state!==undefined,
  state:o.state??null
 }
}

/**
 * Incrementally verify a single non-descriptor object given its already-verified reference
 * metadata (`refNodes`), optional decoded states for checkpoint verification (`refStates`),
 * and ancestor proof results computed over the paged SQLite index.
 */
export function davVerifyObject({
 path,
 bytes,
 descriptor,
 refNodes={},
 refStates={},
 checkpointCommonState=null,
 redundantCheckpointSource=false,
 lateCommonCandidates=[],
 memberCount=0,
 primaryJumps=[],
 expectedFormat
}){
 const info=davInspectObject({path,bytes,expectedFormat})
 ensure(info.type!==1,'描述对象不能作为历史节点验证')
 ensure(descriptor&&info.datasetId===descriptor.datasetId&&info.descriptorHash===descriptor.hash,'数据集描述身份不匹配')
 ensure(memberCount<256,'分代对象数量超出 256 上限')

 for(const r of info.refs){
  const p=refPath(info.datasetId,r)
  const target=refNodes[p]
  ensure(target&&target.hash===r.hash&&target.type===r.type&&target.epochId===r.epochId&&target.epochNumber===r.epochNumber&&target.objectId===r.objectId&&target.descriptorHash===descriptor.hash,'父提交缺失或身份不匹配')
 }

 if(info.type===2&&info.epochNumber>1){
  const sourceRefs=info.refs.filter(r=>r.role===2)
  ensure(sourceRefs.length>0,'检查点缺少源前沿引用')
  ensure(!redundantCheckpointSource,'检查点存在冗余前沿引用')
  const sourcePaths=sourceRefs.map(r=>refPath(info.datasetId,r)).sort((a,b)=>refNodes[a].objectId<refNodes[b].objectId?-1:1)
  const states=sourcePaths.map(p=>{
   ensure(refStates[p],'缺少检查点源状态')
   return refStates[p]
  })
  const expectedState=states.length===1?states[0]:joinStates(checkpointCommonState,states)
  ensure(same(info.state,expectedState),'检查点包含额外修改')
 }

 if(info.type===3){
  const parents=info.refs.filter(r=>r.role===1).map(r=>refNodes[refPath(info.datasetId,r)])
  ensure(parents.length>0,'提交缺少活跃分代父引用')
  ensure(parents.every(p=>p.root&&p.root===parents[0].root),'同代父提交根不一致')
  const late=info.refs.filter(r=>r.role===3)
  if(late.length){
   const baseRef=info.refs.find(r=>r.role===4)
   ensure(baseRef,'跨代整合缺少 BASELINE 引用')
   const basePath=refPath(info.datasetId,baseRef)
   ensure(lateCommonCandidates.includes(basePath),'跨代 BASELINE 证明无效')
  }
 }

 if(info.type===4){
  const targetRef=info.refs.find(r=>r.role===5)
  ensure(targetRef,'换代证明缺少目标分代根')
  const target=refNodes[refPath(info.datasetId,targetRef)]
  ensure(target&&target.type===2,'换代目标必须是分代根')
  ensure(keyRefs(target.refs)===keyRefs(info.refs.filter(r=>r.role===2)),'换代证明前沿不匹配')
 }

 const causal=info.refs.filter(r=>r.role<=3)
 const primaryPath=causal[0]?refPath(info.datasetId,causal[0]):null
 const primary=primaryPath?refNodes[primaryPath]:null
 const root=info.type===2?path:(primary?.root??null)
 const depth=primary?(primary.depth+1):0

 return {
  path,
  objectId:info.objectId,
  hash:info.hash,
  type:info.type,
  format:info.format,
  datasetId:info.datasetId,
  epochId:info.epochId,
  epochNumber:info.epochNumber,
  descriptorHash:info.descriptorHash,
  writerId:info.writerId,
  refs:info.refs,
  businessHash:info.businessHash,
  size:info.size,
  root,
  depth,
  jumps:primaryJumps
 }
}

/**
 * Incremental planner operating only on the active frontier (<= 64 tips) and on-demand
 * cached states. Removes the 480-object cumulative limit and supports:
 * - Multi-epoch histories (1024+ commits)
 * - Parallel equal-generation convergence rotation (with retry budget)
 * - Equivalent frontier detection
 * - Late commit integration across epochs
 * - Per-group conflict resolution
 */
export function davPlanIncremental(local,{
 writerId,
 format=4,
 create=false,
 descriptor=null,
 tips=[],
 tipNodes={},
 tipStates={},
 activeEpoch=null,
 epochCounts={},
 baselinePath=null,
 baselineState=null,
 commonPath=null,
 commonState=null,
 tipCommonState=null,
 localBaseState=null,
 lateCommonPath=null,
 convergenceRotations=0,
 choice=null
}){
 if(format===3)delete local.sharedRecords
 const fresh=()=>({writerId,objectId:randomUUID(),refs:[]})

 if(create){
  const datasetId=randomUUID()
  const descObj={...fresh(),format,datasetId,type:1,epochId:ZERO,epochNumber:0,descriptorHash:ZERO_HASH,state:null}
  const descCand=candidate(descObj)
  const rootEpochId=randomUUID()
  const rootObj={...fresh(),format,datasetId,type:2,epochId:rootEpochId,epochNumber:1,descriptorHash:descCand.hash,state:local}
  const rootCand=candidate(rootObj)
  return {
   status:'CREATE',
   objects:[descCand,rootCand],
   datasetId,
   descriptorPath:descCand.path,
   descriptorHash:descCand.hash,
   baseline:rootCand.hash,
   baselinePath:rootCand.path,
   activeEpoch:rootEpochId,
   state:local
  }
 }

 ensure(descriptor&&tips.length>0&&tips.length<=64,'共享历史前沿无效或超出单轮预算')
 const sortedTips=[...tips].sort((a,b)=>tipNodes[a].objectId<tipNodes[b].objectId?-1:1)
 const orderedTipStates=sortedTips.map(p=>{
  ensure(tipStates[p],'缺少前沿对象状态：'+p)
  return tipStates[p]
 })

 const initial=emptyState()
 if(format===4)initial.sharedRecords=[]

 const select=typeof choice==='object'&&choice!==null ? key=>{
  if(!['local','remote'].includes(choice[key]))return null
  return choice[key]
 } : choice

 // Choose technical carrier epoch: prefer highest epochNumber; reuse activeEpoch if tied.
 const highest=Math.max(...sortedTips.map(p=>tipNodes[p].epochNumber))
 let carrier=activeEpoch
 if(!carrier||!sortedTips.some(p=>tipNodes[p].epochId===carrier&&tipNodes[p].epochNumber===highest)){
  carrier=tipNodes[sortedTips.find(p=>tipNodes[p].epochNumber===highest)].epochId
 }
 const parents=sortedTips.filter(p=>tipNodes[p].epochId===carrier)
 const other=sortedTips.filter(p=>tipNodes[p].epochId!==carrier)
 ensure(parents.length>0,'活跃分代缺少前沿节点')

 const equivalent=sortedTips.every(p=>tipNodes[p].businessHash===tipNodes[sortedTips[0]].businessHash)
 const count=epochCounts[carrier]??parents.length
 const carrierNode=tipNodes[parents[0]]
 const identity={format,datasetId:descriptor.datasetId,descriptorHash:descriptor.hash}
 const tipBase=tipCommonState??commonState??initial
 const hasParallelEqualGen=other.some(p=>tipNodes[p].epochNumber>=carrierNode.epochNumber)

 // Fast-path for equivalent frontiers when local has no diverging edits.
 if(equivalent){
  const mergeBase=baselinePath?(localBaseState??baselineState??commonState??initial):initial
  const quick=runMerge(mergeBase,local,orderedTipStates[0])
  if(!quick.conflicts.length&&same(quick.state,orderedTipStates[0])){
   return {
    status:other.length?'EQUIVALENT_FRONTIERS':'OBSERVED',
    objects:[],
    baseline:tipNodes[parents[0]].hash,
    baselinePath:parents[0],
    activeEpoch:carrier,
    state:orderedTipStates[0]
   }
  }
 }

 // Perform technical rotation (parallel equal-generation convergence or epoch >= 160)
 // BEFORE prompting for local merge conflicts, so user conflict decisions are never lost across ROTATE.
 if(hasParallelEqualGen||count>=160){
  ensure(count<256,'当前分代已满')
  ensure(count<255,'当前分代缺少换代证明空间')
  if(other.length)ensure(convergenceRotations<4,'并行分代汇聚重试已达上限，已保留本机候选')
  const parentStates=parents.map(p=>tipStates[p])
  const carrierMerged=parentStates.length===1?parentStates[0]:joinStates(tipBase,parentStates)
  const sourceRefs=parents.map(p=>ref(tipNodes[p],2))
  const nextEpochId=randomUUID()
  const checkpointObj={...fresh(),...identity,type:2,epochId:nextEpochId,epochNumber:carrierNode.epochNumber+1,refs:sourceRefs,state:carrierMerged}
  const checkpointCand=candidate(checkpointObj)
  const link=ref({...checkpointObj,hash:checkpointCand.hash},5)
  const transitionObj={...fresh(),...identity,type:4,epochId:carrier,epochNumber:carrierNode.epochNumber,refs:[...sourceRefs,link],state:null}
  const transitionCand=candidate(transitionObj)
  return {
   status:'ROTATE',
   objects:[checkpointCand,transitionCand],
   targetEpoch:nextEpochId,
   isConvergence:other.length>0,
   activeEpoch:nextEpochId,
   baseline:tipNodes[parents[0]].hash,
   baselinePath:parents[0],
   state:local
  }
 }

 // Fold ALL remote tips deterministically without ever dropping 3rd+ branches.
 let remoteState
 try{
  remoteState=orderedTipStates.length===1?orderedTipStates[0]:joinStates(tipBase,orderedTipStates)
 }catch(e){
  if(!String(e.message).includes('冲突'))throw e
  let acc=orderedTipStates[0]
  const unresolved=[]
  const seenKeys=new Set()
  for(let i=1;i<orderedTipStates.length;i++){
   const branch=orderedTipStates[i]
   const stepSelect=typeof choice==='object'&&choice!==null
    ? key=>choice[key]
    : choice
   const probe=runMerge(tipBase,acc,branch)
   if(probe.conflicts.length){
    const allChosen=typeof choice==='object'&&choice!==null
     ? probe.conflicts.every(c=>['local','remote'].includes(choice[c.key]))
     : Boolean(choice)
    if(!allChosen){
     for(const c of probe.conflicts){
      if(!seenKeys.has(c.key)){seenKeys.add(c.key);unresolved.push(c)}
     }
     continue
    }
    acc=runMerge(tipBase,acc,branch,stepSelect).state
   }else{
    acc=probe.state
   }
  }
  if(unresolved.length){
   return {status:'CONFLICT',conflictScope:'remote',conflicts:unresolved,base:tipBase,local:acc,remote:orderedTipStates[orderedTipStates.length-1],tips:sortedTips}
  }
  remoteState=acc
 }

 const mergeBase=baselinePath?(localBaseState??baselineState??commonState??initial):initial
 const probeLocal=runMerge(mergeBase,local,remoteState)
 let state
 if(probeLocal.conflicts.length){
  const allChosen=typeof choice==='object'&&choice!==null
   ? probeLocal.conflicts.every(c=>['local','remote'].includes(choice[c.key]))
   : Boolean(choice)
  if(!allChosen){
   return {status:'CONFLICT',conflictScope:'local',conflicts:probeLocal.conflicts,base:mergeBase,local,remote:remoteState,tips:sortedTips}
  }
  const resolved=runMerge(mergeBase,local,remoteState,typeof choice==='object'&&choice!==null?k=>choice[k]:choice)
  state=resolved.state
 }else{
  state=probeLocal.state
 }

 if(!other.length&&equivalent&&same(state,remoteState)){
  return {
   status:'OBSERVED',
   objects:[],
   baseline:tipNodes[sortedTips[0]].hash,
   baselinePath:sortedTips[0],
   activeEpoch:carrier,
   state:remoteState
  }
 }

 ensure(count<256,'当前分代已满')
 ensure(count<192,'分代容量余量不足，需先换代')
 const refs=parents.map(p=>ref(tipNodes[p],1))
 const eligibleLate=other.filter(p=>tipNodes[p].epochNumber<carrierNode.epochNumber)
 if(eligibleLate.length){
  ensure(lateCommonPath&&tipNodes[lateCommonPath],'缺少跨代共同基线证明')
  refs.push(...eligibleLate.map(p=>ref(tipNodes[p],3)),ref(tipNodes[lateCommonPath],4))
 }
 const commitObj={...fresh(),...identity,type:3,epochId:carrier,epochNumber:carrierNode.epochNumber,refs,state}
 const commitCand=candidate(commitObj)
 return {
  status:'PUBLISH',
  objects:[commitCand],
  baseline:commitCand.hash,
  baselinePath:commitCand.path,
  activeEpoch:carrier,
  state
 }
}

/**
 * Replays local edits made while a WebDAV publication was in flight.
 * Uses the captured pre-upload snapshot as the merge base so subsequent edits are never lost.
 * Supports explicit per-group `choice` map (`{ [key]: 'local' | 'remote' }`) for conflict resolution.
 */
export function davReplayReceipt(currentLocal,{capturedLocal,publishedState,format=4,choice=null}){
 const cur=structuredClone(currentLocal)
 const cap=structuredClone(capturedLocal)
 const pub=structuredClone(publishedState)
 if(format===3){
  delete cur.sharedRecords
  delete cap.sharedRecords
  delete pub.sharedRecords
 }
 if(same(cur,cap)){
  return {hasConflict:false,state:pub,needsFollowUpSync:false}
 }
 const select=typeof choice==='object'&&choice!==null ? key=>{
  ensure(['local','remote'].includes(choice[key]),'请逐项确认冲突')
  return choice[key]
 } : choice
 const replay=runMerge(cap,cur,pub,select)
 if(replay.conflicts.length&&!choice){
  return {
   hasConflict:true,
   conflicts:replay.conflicts,
   base:cap,
   local:cur,
   remote:pub
  }
 }
 return {
  hasConflict:false,
  state:replay.state,
  needsFollowUpSync:!same(replay.state,pub)
 }
}

// Legacy full-directory offline planner kept for backward compatibility with existing tests.
export function dav(local,{writerId,files,baseline,create,format=4,choice}){
 if(format===3)delete local.sharedRecords
 const fresh=()=>({writerId,objectId:randomUUID(),refs:[]})
 if(create){
  ensure(!Object.keys(files).length,'请使用空目录')
  const datasetId=randomUUID()
  const descriptor=candidate({...fresh(),format,datasetId,type:1,epochId:ZERO,epochNumber:0,descriptorHash:ZERO_HASH,state:null})
  const root=candidate({...fresh(),format,datasetId,type:2,epochId:randomUUID(),epochNumber:1,descriptorHash:descriptor.hash,state:local})
  return {objects:[descriptor,root],baseline:root.hash,state:local}
 }
 const nodes=new Map(),parents=new Set()
 let desc,genesis
 const roots=new Map(),activated=new Set(),members=new Map()
 for(const [key,value] of Object.entries(files)){
  const bytes=Buffer.from(value,'base64'), o=decode(bytes)
  ensure(objectPath(o)===key&&(o.format??3)===format,'路径或协议版本不匹配')
  ensure(!nodes.has(o.objectId),'对象身份重复')
  o.hash=sha(bytes)
  if(o.type===1){ensure(!desc,'请选择单一数据集');desc=o;continue}
  if(o.type===2){
   ensure(!roots.has(o.epochId),'分代根重复')
   roots.set(o.epochId,o)
   if(o.epochNumber===1){ensure(!genesis,'创世对象不唯一');genesis=o;activated.add(o.epochId)}
  }
  members.set(o.epochId,1+(members.get(o.epochId)??0))
  nodes.set(o.objectId,o)
 }
 ensure(desc&&genesis&&!nodes.has(desc.objectId),'共享目录不完整')
 const closure=new Map()
 function visit(n,stack=new Set()){
  if(closure.has(n.hash))return closure.get(n.hash)
  ensure(!stack.has(n.hash)&&n.datasetId===desc.datasetId&&n.descriptorHash===desc.hash&&roots.get(n.epochId)?.epochNumber===n.epochNumber&&members.get(n.epochId)<=256,'历史身份不符或循环引用')
  stack.add(n.hash)
  const ancestors=new Set([n.hash])
  for(const r of n.refs){
   const p=nodes.get(r.objectId)
   ensure(p&&p.hash===r.hash&&p.type===r.type&&r.epochId===p.epochId&&r.epochNumber===p.epochNumber,'父提交缺失或损坏')
   if(r.role<=3){
    if(n.type!==4)parents.add(p.hash)
    for(const h of visit(p,stack))ancestors.add(h)
   }
  }
  stack.delete(n.hash)
  ensure(ancestors.has(genesis.hash),'缺少创世对象')
  closure.set(n.hash,ancestors)
  return ancestors
 }
 const all=[...nodes.values()].filter(n=>n.type!==4)
 all.forEach(n=>visit(n))
 function common(group){
  const candidates=all.filter(n=>group.every(h=>visit(h).has(n.hash)))
  const latest=candidates.filter(n=>!candidates.some(x=>x!==n&&visit(x).has(n.hash)))
  ensure(latest.length===1,'共同基线不唯一')
  return latest[0]
 }
 function joined(group){
  ensure(group.length>0&&group.length<=64,'并发分支超出预算')
  if(group.length===1)return group[0].state
  const base=common(group).state
  function combine(a,b){
   const result=runMerge(base,a,b)
   ensure(!result.conflicts.length,'远端分支存在冲突，请先处理')
   return result.state
  }
  for(let i=0;i<group.length;i++)for(let j=0;j<i;j++)combine(group[i].state,group[j].state)
  return group.map(n=>n.state).reduce(combine)
 }
 for(const n of nodes.values()){
  const targets=role=>n.refs.filter(r=>r.role===role).map(r=>nodes.get(r.objectId))
  if(n.type===4){
   visit(n)
   const target=targets(5)[0],source=targets(2)
   ensure(target.refs.length===source.length&&source.every(x=>target.refs.some(r=>r.hash===x.hash)),'换代证明不匹配')
   activated.add(target.epochId)
  }
  if(n.type===2&&n.epochNumber>1){
   const source=targets(2)
   ensure(!source.some(x=>source.some(y=>x!==y&&visit(y).has(x.hash))),'冗余检查点引用')
   ensure(businessHash(joined(source))===businessHash(n.state),'检查点包含额外修改')
  }
  if(n.type===3&&targets(3).length)ensure(common([...targets(1),...targets(3)])===targets(4)[0],'跨代基线错误')
 }
 ensure([...roots.keys()].every(k=>activated.has(k)),'存在未完成的换代')
 const heads=all.filter(n=>!parents.has(n.hash))
 const remote=joined(heads)
 const base=all.find(n=>n.hash===baseline)
 ensure(!baseline||base,'无法验证本机基线')
 const initial=emptyState()
 if(format===4)initial.sharedRecords=[]
 const select=typeof choice==='object'&&choice!==null ? key=>{
  ensure(['local','remote'].includes(choice[key]),'请逐项确认冲突')
  return choice[key]
 } : choice
 const result=runMerge(base?.state??initial,local,remote,select)
 if(result.conflicts.length&&!choice)return {conflicts:result.conflicts}
 const state=result.state
 if(heads.length===1&&businessHash(state)===businessHash(remote))return {objects:[],baseline:heads[0].hash,state:remote}
 const newest=Math.max(...heads.map(n=>n.epochNumber))
 const carrier=heads.find(n=>n.epochNumber===newest)
 const active=heads.filter(n=>n.epochId===carrier.epochId)
 const late=heads.filter(n=>n.epochId!==carrier.epochId)
 ensure(late.every(n=>n.epochNumber<newest),'并行分代需要额外换代')
 const objects=[]
 let epochId=carrier.epochId,epochNumber=newest,refs=active.map(n=>ref(n,1))
 const identity={format,datasetId:desc.datasetId,descriptorHash:desc.hash}
 if(members.get(epochId)>=160){
  ensure(members.get(epochId)<256,'没有换代空间')
  const source=refs.map(r=>({...r,role:2}))
  const checkpoint={...fresh(),...identity,type:2,epochId:randomUUID(),epochNumber:newest+1,refs:source,state:joined(active)}
  const candidateRoot=candidate(checkpoint)
  const link=ref({...checkpoint,hash:candidateRoot.hash},1)
  objects.push(candidateRoot,candidate({...fresh(),...identity,type:4,epochId,epochNumber,refs:[...source,{...link,role:5}],state:null}))
  epochId=checkpoint.epochId;epochNumber++;refs=[link]
 }
 if(late.length)refs.push(...late.map(n=>ref(n,3)),ref(common(heads),4))
 const obj=candidate({...fresh(),...identity,type:3,epochId,epochNumber,refs,state})
 return {objects:[...objects,obj],baseline:obj.hash,state}
}
