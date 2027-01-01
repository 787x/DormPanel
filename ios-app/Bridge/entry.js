import {assignColors,segments} from './grid.js'
import './runtime.js'
import {scheduleRecord,scheduleSlots} from '../../fnos-app/src/shared-course-schedule.mjs'
import * as d from '../../sync-server/src/domain.mjs'
import * as ops from '../../sync-server/src/state-ops.mjs'
import {fieldMerge} from '../../sync-server/src/field-merge.mjs'
import {dav,davInspectObject,davVerifyObject,davPlanIncremental,davReplayReceipt} from './dav.js'
import {decode,sha,businessHash} from "../../fnos-app/src/v3-protocol.mjs"
import {
 listCourses,getCourseDetail,previewCourseOp,saveCourseOp,batchCourseOp,duplicateCourseOp,
 courseDeleteImpact,deleteCourseSafe,sourceDeleteImpact,deleteSourceSafe,coursePatchEdit,
 previewProfileOp,duplicateProfileOp,previewAdjustmentOp,moveTaskOp,reorderTasksOp,
 importPreviewDetailed,commitImportSafe,icsPreviewOp,projectRangeOp,listAcademicCourses
} from './stage-c.js'
const WRITE_OPS=new Set([
 'import','courseSave','batchCourseEdit','duplicateCourse','deleteCourseSafe',
 'deleteSourceSafe','deleteSource','profile','duplicateProfile','adjust','resetDay',
 'upsertEvent','deleteEvent','moveTask','reorderTasks','slot','remove','course','edit'
])
function opaqueRecords(s){
 return (s?.sharedRecords??[])
  .filter(r=>!d.registry.supported(r))
  .toSorted((a,b)=>(a.typeId+'/'+a.recordId).localeCompare(b.typeId+'/'+b.recordId))
}
function execute({op,state={},arg:a={}}){
 if(op==='davInspect')return davInspectObject(a)
 if(op==='davVerify')return davVerifyObject(a)
 let s=d.parseAndValidateState(state)
 const isWrite=WRITE_OPS.has(op)
 const hadShared=s.sharedRecords!==undefined
 let opaqueBefore=null
 if(isWrite&&hadShared){
  d.registry.writable(d.wireRecords(s.sharedRecords))
  opaqueBefore=JSON.stringify(opaqueRecords(s))
 }
 const out=runOp(op,s,a)
 if(isWrite&&hadShared&&out&&typeof out==='object'&&Array.isArray(out.entries)){
  d.ensure(out.sharedRecords!==undefined,'共享记录容器不能在普通编辑中移除')
  d.registry.writable(d.wireRecords(out.sharedRecords))
  d.ensure(JSON.stringify(opaqueRecords(out))===opaqueBefore,'未知扩展共享记录为只读，不得修改')
 }
 return out
}
function runOp(op,s,a){
 switch(op){
 case 'inspect':{const b=Buffer.from(a.bytes,'base64'),o=decode(b);return {hash:sha(b),business:o.state?businessHash(o.state):null}}
 case 'validate':return s
 case 'replay':return fieldMerge(d.parseAndValidateState(a.base),s,d.parseAndValidateState(a.remote)).state
 case 'dav':return dav(s,a)
 case 'davPlan':return davPlanIncremental(s,a)
 case 'davReplay':return davReplayReceipt(s,a)
 case 'agenda':{
  const project=first=>{
   const rows=d.projectWeek(s,first,a.zone)
   if(s.sharedRecords===undefined)assignColors(s,rows)
   return rows.map(({id,seriesId,colorSeriesId,sourceId,anchorDate,academicDate,copiedFrom,date,
     title,teacher,location,start,end,sharedRgb,paletteIndex})=>({
     id,seriesId,colorSeriesId,sourceId,anchorDate,academicDate,copiedFrom,date,
     title,teacher,location,start,end,sharedRgb,paletteIndex
   }))
  }
  const {tasks,academics}=ops.readProductivityData(s)
  return {
   rows:[...project(a.first),...project(d.addDays(a.first,7))],
   tasks:tasks.filter(t=>!t.completed&&!t.plan?.ended).map(({id,text,due,plan})=>({
    id,text,due,plan:{occurrence:plan?.occurrence??0}
   })),
   academics:academics.filter(t=>!t.completed).map(({id,title,kind,due,location})=>({id,title,kind,due,location})),
   adjustments:s.dayAdjustments.map(({date,mode})=>({date,mode}))
  }
 }
 case 'view':{
  const rows=d.projectWeek(s,a.first,a.zone)
  if(s.sharedRecords===undefined)assignColors(s,rows)
  return {
   rows,segments:segments(rows,a.first,a.zone),slots:scheduleSlots(s),
   ...ops.readProductivityData(s),
   academicCourses:listAcademicCourses(s),
   profiles:s.profiles,sources:s.sources,entries:s.entries,
   adjustments:s.dayAdjustments,events:s.events,overrides:s.classOverrides,
   businessHash:businessHash(s)
  }
 }
 case 'ics':return d.exportIcs(s,a).bytes.toString()
 case 'icsPreview':return icsPreviewOp(s,a)
 case 'projectRange':return projectRangeOp(s,a)
 case 'preview':case 'import':{
  if(op==='preview'){
   const preview=d.previewImport(Buffer.from(a.bytes,'base64'),a.name,s)
   return preview.occurrences.length
  }
  return commitImportSafe(s,a)
 }
 case 'importPreview':return importPreviewDetailed(s,a)
 case 'coursesList':return listCourses(s,a)
 case 'courseDetail':return getCourseDetail(s,a)
 case 'coursePreview':return previewCourseOp(s,a)
 case 'courseSave':return saveCourseOp(s,a)
 case 'batchCourseEdit':return batchCourseOp(s,a)
 case 'duplicateCourse':return duplicateCourseOp(s,a)
 case 'courseDeleteImpact':return courseDeleteImpact(s,a)
 case 'deleteCourseSafe':return deleteCourseSafe(s,a)
 case 'sourceDeleteImpact':return sourceDeleteImpact(s,a)
 case 'deleteSourceSafe':return deleteSourceSafe(s,a)
 case 'deleteSource':return ops.deleteSource(s,a.id)
 case 'profile':return ops.upsertProfile(s,a)
 case 'profilePreview':return previewProfileOp(s,a)
 case 'duplicateProfile':return duplicateProfileOp(s,a)
 case 'adjust':return ops.upsertDayAdjustment(s,a)
 case 'adjustPreview':return previewAdjustmentOp(s,a)
 case 'resetDay':s.dayAdjustments=s.dayAdjustments.filter(x=>x.date!==a.date);return s
 case 'upsertEvent':return ops.upsertEvent(s,a).state
 case 'deleteEvent':return ops.deleteEvent(s,a.id)
 case 'moveTask':return moveTaskOp(s,a)
 case 'reorderTasks':return reorderTasksOp(s,a)
 case 'academicCourses':return listAcademicCourses(s)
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
  if(a.patch)return coursePatchEdit(s,a)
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
   if(edit.action==='moveTask'){s=moveTaskOp(s,edit);continue}
   if(edit.action==='reorderTasks'){s=reorderTasksOp(s,edit);continue}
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
