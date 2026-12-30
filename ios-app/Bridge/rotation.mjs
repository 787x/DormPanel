import {run} from './test.mjs'
import assert from 'node:assert/strict'
let files={},writerId=crypto.randomUUID()
const plan=(local,opts={})=>run('dav',local,{files,writerId,...opts})
const publish=p=>p.objects.forEach(o=>files[o.path]=o.bytes)
let r=plan({},{create:true})
publish(r)
const late=plan(run('course',{}, {title:'迟到',day:5,startMinute:480,endMinute:540}),{baseline:r.baseline})
let state=run('course',{}, {title:'课程',day:6,startMinute:480,endMinute:540})
for(let i=1;i<=160;i++){
 state.entries[0].location=String(i)
 r=plan(state,{baseline:r.baseline})
 publish(r)
}
assert.equal(r.objects.length,3)
publish(late)
const replay=plan(state,{baseline:r.baseline})
assert.equal(replay.state.entries.length,2)
publish(replay)
assert.equal(plan({}).state.entries.length,2)
console.log('Epoch rotation and late integration OK')
