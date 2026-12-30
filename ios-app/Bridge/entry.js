import {assignColors,segments} from './grid.js'
import './runtime.js'
import {scheduleRecord,scheduleSlots} from '../../fnos-app/src/shared-course-schedule.mjs'
import * as d from '../../sync-server/src/domain.mjs'
import * as ops from '../../sync-server/src/state-ops.mjs'
import {fieldMerge} from '../../sync-server/src/field-merge.mjs'
import {dav,davInspectObject,davVerifyObject,davPlanIncremental,davReplayReceipt} from './dav.js'
import {decode,sha,businessHash} from "../../fnos-app/src/v3-protocol.mjs"
function execute({op,state={},arg:a={}}){
 if(op==='davInspect')return davInspectObject(a)
 if(op==='davVerify')return davVerifyObject(a)
 let s=d.parseAndValidateState(state)
 switch(op){
 case 'inspect':{const b=Buffer.from(a.bytes,'base64'),o=decode(b);return {hash:sha(b),business:o.state?businessHash(o.state):null}}
 case 'validate':return s
 case 'replay':return fieldMerge(d.parseAndValidateState(a.base),s,d.parseAndValidateState(a.remote)).state
 case 'dav':return dav(s,a)
 case 'davPlan':return davPlanIncremental(s,a)
 case 'davReplay':return davReplayReceipt(s,a)
 case 'view':{
  const rows=d.projectWeek(s,a.first,a.zone)
  if(s.sharedRecords===undefined)assignColors(s,rows)
  return {rows,segments:segments(rows,a.first,a.zone),slots:scheduleSlots(s),...ops.readProductivityData(s),profiles:s.profiles,sources:s.sources,entries:s.entries,adjustments:s.dayAdjustments}
 }
 case 'ics':return d.exportIcs(s,a).bytes.toString()
 case 'preview':case 'import':{
  const preview=d.previewImport(Buffer.from(a.bytes,'base64'),a.name,s)
  if(op==='preview')return preview.occurrences.length
  d.commitImport(s,preview,a.name,a.target)
  return d.parseAndValidateState(s)
 }
 case 'deleteSource':return ops.deleteSource(s,a.id)
 case 'profile':return ops.upsertProfile(s,a)
 case 'adjust':return ops.upsertDayAdjustment(s,a)
 case 'resetDay':s.dayAdjustments=s.dayAdjustments.filter(x=>x.date!==a.date);return s
 case 'slot':{
  const slots=scheduleSlots(s)
  const existing=slots.find(x=>x.id===a.id)
  d.ensure(!a.id||existing,'时段已变化，请重新打开')
  const id=existing?.id??nativeUUID()
  const records=d.wireRecords(s.sharedRecords)
  if(a.remove){
   d.ensure(existing,'时段已变化')
   s.sharedRecords=d.durableRecords(d.registry.remove(records,'course.schedule',id))
  }else{
   const record=scheduleRecord({sourceId:null,periodStart:0,periodEnd:0,teacher:'',note:'',location:'',enabled:true,
    ...existing,...a,id,replacesSeries:a.replace?a.ownerSeries:null})
   s.sharedRecords=d.durableRecords(d.registry.replace(records,record))
  }
  return d.parseAndValidateState(s)
 }
 case 'remove':
  for(const slot of scheduleSlots(s).filter(x=>x.ownerSeries===a.id&&x.sourceId===null))
    s.sharedRecords=d.durableRecords(d.registry.remove(d.wireRecords(s.sharedRecords),'course.schedule',slot.id))
  s=ops.setCourseColor(s,{seriesId:a.id,rgb:null})
  return ops.deleteLocalEntry(s,a.id)
 case 'course':{
  let id=a.seriesId
  if(!id){const r=ops.upsertLocalEntry(s,a);s=r.state;id=r.id}
  if(a.anchorDate&&a.date)d.ensure(d.monday(a.anchorDate)===d.monday(a.date),'单次调课需在同一周内')
  if((a.seriesId&&Object.keys(a).some(k=>!['sourceId','seriesId','colorSeriesId','rgb','anchorDate','reset'].includes(k)))||a.reset||a.teacher||a.note){
   const old=s.classOverrides.find(x=>x.seriesId===id&&x.sourceId===(a.sourceId??null)&&x.anchorDate===(a.anchorDate??null))
   // New entries already own their title, room and times. Duplicating them
   // in an all-weeks override would mask subsequent schedule changes.
   const changes=a.seriesId?a:{teacher:a.teacher,note:a.note}
   s=ops.upsertOverride(s,{...old,...changes,seriesId:id})
  }
  return a.rgb===undefined?s:ops.setCourseColor(s,{seriesId:a.colorSeriesId??id,sourceId:a.sourceId,rgb:a.rgb})
 }
 case 'edit':{
  for(const edit of a.edits){
   if(edit.action==='editAcademic'){
    const {action,...value}=edit
    edit.value={...value,typeId:'academic.item'}
   }
   if(edit.action==='create')edit.value.id=nativeUUID()
   if(edit.value?.typeId==='todo.task'&&!edit.value.listId){
    if(!ops.readProductivityData(s).lists.length)s=ops.applyProductivityEdit(s,{action:'create',value:{typeId:'todo.list',id:nativeUUID(),name:'待办'}})
    edit.value.listId=ops.readProductivityData(s).lists[0].id
   }
   s=ops.applyProductivityEdit(s,edit)
  }
  return s
 }
 default:throw Error('未知操作')
 }
}
globalThis.runDomain=input=>d.serializeState(execute(JSON.parse(input)))
