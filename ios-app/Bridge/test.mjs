import assert from 'node:assert/strict'
import vm from 'node:vm'
import {readFileSync} from 'node:fs'
const ctx={nativeUUID:()=>crypto.randomUUID()}
vm.runInNewContext(readFileSync('Generated/Domain.js','utf8'),ctx)
export const run=(op,state,arg)=>JSON.parse(ctx.runDomain(JSON.stringify({op,state,arg})))
const week={first:'2026-03-02',zone:'Asia/Shanghai'}
let state=run('course',{}, {title:'数学',day:6,startMinute:480,endMinute:540,teacher:'陈',rgb:123})
const row=run('view',state,week).rows[0]
assert.equal(row.sharedRgb,123)
assert.equal(row.teacher,'陈')
for(const key of ['title','location','startMinute','endMinute'])assert.equal(state.classOverrides[0][key],null)
assert.equal(row.date,'2026-03-07')
state=run('edit',state,{edits:[{action:'create',value:{typeId:'todo.task',text:'复习',position:0,completed:false}}]})
assert.equal(run('view',state,week).tasks[0].text,'复习')
const ics=run('ics',state,{start:week.first,end:'2026-03-08',zone:week.zone})
assert.equal(run('preview',{}, {name:'test.ics',bytes:Buffer.from(ics).toString('base64')}),1)
console.log('Domain OK')
const writerId=crypto.randomUUID()
for(const format of [3,4]){
 const files={}
 const plan=opts=>run('dav',opts.local??{}, {writerId,format,files,...opts})
 const publish=p=>p.objects.forEach(o=>files[o.path]=o.bytes)
 const start=plan({create:true,local:state})
 publish(start)
 const pulled=plan({})
 assert.equal(pulled.state.entries.length,1)
 assert.equal(pulled.baseline,start.baseline)
 const copy=structuredClone(state)
 copy.entries[0].location='教室'
 const edited=plan({local:copy,baseline:start.baseline})
 publish(edited)
 assert.equal(plan({}).state.entries[0].location,'教室')
 assert.throws(()=>plan({baseline:'bad'}))
 delete files[start.objects[1].path]
 assert.throws(()=>plan({}))
}
console.log('DPV3/3 + DPV3/4 OK')
const dir='../schedule-core/src/test/resources/sync-v3/'
const manifest=readFileSync(dir+'manifest.properties','utf8')
for(const [,name,hash] of manifest.matchAll(/^([\w-]+)\.hash=(\w+)/gm)){
 const bytes=readFileSync(dir+name+'.dpv').toString('base64')
 assert.equal(run('inspect',{},{bytes}).hash,hash)
}
const shared='../test-vectors/sync-v3-shared/'
const fixture=run('inspect',{},{bytes:readFileSync(shared+'genesis.dpv').toString('base64')})
assert.equal(fixture.business,JSON.parse(readFileSync(shared+'manifest.json')).businessHash)
console.log('Kotlin and Node fixtures OK')
{
 const files={},writerId=crypto.randomUUID()
 const plan=(local,opts={})=>run('dav',local,{files,writerId,...opts})
 const publish=p=>p.objects.forEach(o=>files[o.path]=o.bytes)
 const root=plan(state,{create:true})
 publish(root)
 const changed=structuredClone(state)
 changed.entries[0].location='更改'
 const sibling=plan(changed,{baseline:root.baseline})
 const local=structuredClone(state)
 local.entries[0].location='冲突'
 const branch=plan(local,{baseline:root.baseline})
 publish(sibling)
 const conflicts=plan(local,{baseline:root.baseline}).conflicts
 assert.equal(conflicts.length,1)
 assert.throws(()=>plan(local,{baseline:root.baseline,choice:{}}))
 assert.equal(plan(local,{baseline:root.baseline,choice:{[conflicts[0].key]:'remote'}}).state.entries[0].location,'更改')
 assert.equal(plan(local,{baseline:root.baseline,choice:'remote'}).state.entries[0].location,'更改')
 publish(branch)
 assert.throws(()=>plan({}))
}
{
 const slot={ownerSeries:state.entries[0].id,week1:week.first,weeks:[1,3],weekday:3,startMinute:600,endMinute:645,replace:true,title:'单周数学'}
 const updated=run('slot',state,slot)
 assert.equal(run('view',updated,week).rows[0].startMinute,600)
 assert.equal(run('view',updated,week).rows[0].date,'2026-03-04')
 assert.equal(run('view',updated,{...week,first:'2026-03-09'}).rows.length,0)
 const twice=run('slot',updated,{...slot,replace:false,weekday:5})
 assert.equal(run('view',twice,week).rows.length,2)
 const independent=run('view',twice,week).rows.find(r=>r.replacesSeries===null)
 assert.equal(independent.id,independent.seriesId)
 const edit={...slot,id:independent.id,replace:false,weekday:5,title:'独立时段'}
 const renamed=run('slot',twice,edit)
 const rows=run('view',renamed,week).rows
 assert.equal(rows.find(r=>r.id===independent.id).title,'独立时段')
 assert.equal(rows.find(r=>r.id!==independent.id).title,slot.title)
 const removed=run('slot',renamed,{id:independent.id,remove:true})
 assert.deepEqual(removed,updated)
 assert.throws(()=>run('slot',removed,edit),/时段已变化/)
 assert.equal(run('remove',twice,{id:slot.ownerSeries}).entries.length,0)
}
console.log('Multi-slot OK')
{
 const due={date:'2026-03-07',time:null,offset:null}
 const homework={typeId:'academic.item',kind:'HOMEWORK',due,completed:false,note:null,course:null,title:'作业'}
 const v=run('edit',state,{edits:[{action:'create',value:homework},{action:'create',value:{typeId:'memo.text',title:'备忘',body:'内容'}}]})
 const item=run('view',v,week).academics[0]
 const edited=run('edit',v,{edits:[{action:'editAcademic',...item,completed:true}]})
 assert.equal(run('view',edited,week).academics[0].completed,true)
}
console.log('Homework and memo OK')

{
 const {segments,assignColors}=await import('./grid.js')
 const rows=[{start:Date.parse('2026-03-06T15:30Z'),end:Date.parse('2026-03-06T16:30Z'),startMinute:1410,endMinute:30}]
 assert.deepEqual(segments(rows,week.first,week.zone),[
   {index:0,date:'2026-03-06',startMinute:1410,endMinute:1440},
   {index:0,date:'2026-03-07',startMinute:0,endMinute:30}])
 const colors=[{seriesId:'a'},{seriesId:'q'}]
 assignColors({entries:[{id:'q'},{id:'a'}],imported:[]},colors)
 assert.equal(colors[1].paletteIndex,(colors[0].paletteIndex+1)%16)
}

{
 const local=run('course',{}, {title:'示例',day:5,startMinute:480,endMinute:540})
 const original=run('view',local,week).rows[0]
 const moved=run('course',local,{sourceId:null,seriesId:original.seriesId,anchorDate:original.anchorDate,date:'2026-03-07'})
 const view=run('view',moved,week)
 assert.equal(view.rows[0].thisWeekEdited,true)
 assert.equal(view.segments[0].date,'2026-03-07')
 assert.equal(run('view',moved,{...week,first:'2026-03-09'}).segments[0].date,'2026-03-13')
 const course={seriesId:original.seriesId,sourceId:null}
 const homework={typeId:'academic.item',kind:'HOMEWORK',due:{date:'2026-03-08',time:null,offset:null},completed:false,note:null,course,title:'作业'}
 const linked=run('edit',moved,{edits:[{action:'create',value:homework}]})
 assert.deepEqual(run('view',linked,week).academics[0].course,course)
 const cancelled=run('adjust',linked,{date:'2026-03-07',mode:'none',weekday:0})
 assert.equal(run('view',cancelled,week).segments.length,0)
}

{
 const privateState=run('edit',state,{edits:[{action:'create',value:{
  typeId:'memo.text',title:'private',body:'secret-text'
 }}]})
 const agenda=run('agenda',privateState,week)
 assert.deepEqual(Object.keys(agenda).sort(),['academics','adjustments','rows','tasks'])
 assert.ok(!JSON.stringify(agenda).includes('secret-text'))
 assert.ok(agenda.tasks.some(t=>t.text==='复习'))
 const expected=[week.first,'2026-03-09'].flatMap(first=>run('view',privateState,{...week,first}).rows)
 assert.equal(agenda.rows.length,expected.length)
 for(const [i,r] of agenda.rows.entries()){
  for(const k of ['id','sourceId','seriesId','anchorDate','academicDate','title','start','end','sharedRgb','paletteIndex']){
   assert.equal(r[k],expected[i][k])
  }
  assert.ok(!('note' in r))
 }
 console.log('Agenda parity and data minimization OK')
}
