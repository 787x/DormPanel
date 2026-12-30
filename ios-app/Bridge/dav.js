import {encode,decode,sha,ZERO,ZERO_HASH,businessHash} from '../../fnos-app/src/v3-protocol.mjs'
import {merge,emptyState} from '../../fnos-app/src/merge.mjs'
import {ensure} from '../../fnos-app/src/protocol.mjs'
import {randomUUID} from './runtime.js'

function path(o){
 const prefix='dataset-'+o.datasetId+'/'
 const leaf=o.type===1?'':'epochs/'+o.epochId.replaceAll('-','').match(/../g).join('/')+'/'
 return prefix+leaf+['','descriptor','genesis','commit','transition'][o.type]+'-'+o.objectId+'.dpv'
}
function candidate(o){
 const bytes=encode(o)
 return {path:path(o),bytes:bytes.toString('base64'),hash:sha(bytes)}
}
const ref=({type,epochId,epochNumber,objectId,hash})=>({role:1,type,epochId,epochNumber,objectId,hash})

// Offline planner. A caller persists the complete plan before sending any object.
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
  ensure(path(o)===key&&(o.format??3)===format,'路径或协议版本不匹配')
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
 ensure(desc&&genesis&&!nodes.has(desc.objectId)&&nodes.size<=480,'共享目录不完整或超出预算')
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
   const result=merge(base,a,b)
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
 const result=merge(base?.state??initial,local,remote,select)
 if(result.conflicts.length&&!choice)return {conflicts:result.conflicts}
 const state=result.state
 if(heads.length===1&&businessHash(state)===businessHash(remote))return {objects:[],baseline:heads[0].hash,state:remote}
 const newest=Math.max(...heads.map(n=>n.epochNumber))
 const carrier=heads.find(n=>n.epochNumber===newest)
 const active=heads.filter(n=>n.epochId===carrier.epochId)
 const late=heads.filter(n=>n.epochId!==carrier.epochId)
 ensure(late.every(n=>n.epochNumber<newest),'并行分代需要额外换代')
 const objects=[]
 let epochId=carrier.epochId,epochNumber=newest,refs=active.map(ref)
 const identity={format,datasetId:desc.datasetId,descriptorHash:desc.hash}
 if(members.get(epochId)>=160){
  ensure(members.get(epochId)<256,'没有换代空间')
  const source=refs.map(r=>({...r,role:2}))
  const checkpoint={...fresh(),...identity,type:2,epochId:randomUUID(),epochNumber:newest+1,refs:source,state:joined(active)}
  const candidateRoot=candidate(checkpoint)
  const link=ref({...checkpoint,hash:candidateRoot.hash})
  objects.push(candidateRoot,candidate({...fresh(),...identity,type:4,epochId,epochNumber,refs:[...source,{...link,role:5}],state:null}))
  epochId=checkpoint.epochId;epochNumber++;refs=[link]
 }
 if(late.length)refs.push(...late.map(n=>({...ref(n),role:3})),{...ref(common(heads)),role:4})
 const obj=candidate({...fresh(),...identity,type:3,epochId,epochNumber,refs,state})
 return {objects:[...objects,obj],baseline:obj.hash,state}
}
