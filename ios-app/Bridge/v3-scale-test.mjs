import {run} from './test.mjs'
import {decode,sha,businessHash} from '../../fnos-app/src/v3-protocol.mjs'
import assert from 'node:assert/strict'

/**
 * Simulates the iOS SQLiteStore + V3IndexEngine persistent cache & incremental index
 * over an in-memory WebDAV object store with fault injection.
 */
class FakeWebDAV {
 constructor(){
  this.files = new Map() // path -> base64 bytes
  this.omittedPaths = new Set()
  this.requests = 0
  this.bytesTransferred = 0
 }
 put(path, b64){
  this.requests++
  this.bytesTransferred += Buffer.byteLength(b64, 'base64')
  assert.ok(!this.files.has(path), 'Immutable path must not be overwritten: ' + path)
  this.files.set(path, b64)
 }
 get(path){
  this.requests++
  const b64 = this.files.get(path)
  if(!b64) throw new Error('HTTP 404 ' + path)
  this.bytesTransferred += Buffer.byteLength(b64, 'base64')
  return b64
 }
 listAllPaths(){
  this.requests++
  return [...this.files.keys()].filter(p => !this.omittedPaths.has(p)).sort()
 }
 resetRoundCounters(){
  this.requests = 0
  this.bytesTransferred = 0
 }
}

class IncrementalClient {
 constructor(dav, writerId = crypto.randomUUID(), format = 4){
  this.dav = dav
  this.writerId = writerId
  this.format = format
  this.cache = new Map() // path -> base64 bytes
  this.nodes = new Map() // path -> verified meta
  this.epochs = new Map() // epochId -> {root, number, active}
  this.members = new Map() // epochId -> Set<path>
  this.frontier = new Set()
  this.covered = new Set()
  this.observed = new Set()
  this.todo = new Set()
  this.descriptor = null
  this.baselinePath = null
  this.activeEpoch = null
  this.convergenceRotations = 0
 }

 loadBytes(path, expectedHash = null){
  let b64 = this.cache.get(path)
  if(b64){
   const raw = Buffer.from(b64, 'base64')
   const actual = sha(raw)
   if(expectedHash && actual !== expectedHash){
    // Quarantine corrupted local cache and re-fetch from remote
    this.cache.delete(path)
    b64 = null
   }
  }
  if(!b64){
   b64 = this.dav.get(path)
   const raw = Buffer.from(b64, 'base64')
   if(expectedHash) assert.equal(sha(raw), expectedHash, 'Remote hash mismatch')
   this.cache.set(path, b64)
  }
  return b64
 }

 loadState(path){
  const b64 = this.loadBytes(path, this.nodes.get(path)?.hash ?? null)
  return run('davInspect', {}, {path, bytes: b64, expectedFormat: this.format}).state
 }

 primaryAncestor(a, b){
  const left = this.nodes.get(a), right = this.nodes.get(b)
  if(!left || !right || left.depth > right.depth) return false
  let dist = right.depth - left.depth, cur = b, bit = 0
  while(dist > 0){
   if(dist & 1){
    const n = this.nodes.get(cur)
    if(!n || bit >= n.jumps.length) return false
    cur = n.jumps[bit]
   }
   dist >>= 1
   bit++
  }
  return cur === a
 }

 refPath(datasetId, r){
  const prefix = 'dataset-' + datasetId + '/'
  const leaf = r.type === 1 ? '' : 'epochs/' + r.epochId.replaceAll('-', '').match(/../g).join('/') + '/'
  return prefix + leaf + ['', 'descriptor', 'genesis', 'commit', 'transition'][r.type] + '-' + r.objectId + '.dpv'
 }

 commonCandidates(rawPaths){
  const paths = [...new Set(rawPaths)].sort()
  for(const p of paths){
   if(paths.every(o => this.primaryAncestor(p, o))) return [p]
  }
  const seen = new Map()
  const queue = paths.map((p, bit) => ({p, bit}))
  const tips = new Set(), covered = new Set()
  for(let i = 0; i < queue.length; i++){
   const {p, bit} = queue[i]
   const n = this.nodes.get(p)
   let bits = seen.get(p)
   if(!bits){ bits = new Set(); seen.set(p, bits) }
   if(!bits.has(bit)){
    bits.add(bit)
    if(bits.size === paths.length){
     if(!covered.has(p)) tips.add(p)
     for(const r of n.refs.filter(r => r.role <= 3)){
      const parent = this.refPath(n.datasetId, r)
      covered.add(parent)
      tips.delete(parent)
     }
    }
    for(const r of n.refs.filter(r => r.role <= 3)){
     const parent = this.refPath(n.datasetId, r)
     if(!seen.get(parent)?.has(bit)) queue.push({p: parent, bit})
    }
   }
  }
  return [...tips].sort()
 }

 isAncestor(a, b){
  return this.primaryAncestor(a, b) || this.commonCandidates([a, b]).includes(a)
 }

 computeJumps(primaryPath){
  if(!primaryPath) return []
  const jumps = [primaryPath]
  for(let i = 0; i < jumps.length; i++){
   const prev = this.nodes.get(jumps[i])
   if(!prev || !prev.jumps[i]) break
   jumps.push(prev.jumps[i])
  }
  return jumps
 }

 recordNode(meta, b64){
  this.cache.set(meta.path, b64)
  this.nodes.set(meta.path, meta)
  this.todo.delete(meta.path)
  if(meta.type === 1){
   this.descriptor = {datasetId: meta.datasetId, hash: meta.hash, path: meta.path}
   return
  }
  if(!this.members.has(meta.epochId)) this.members.set(meta.epochId, new Set())
  this.members.get(meta.epochId).add(meta.path)
  if(meta.type === 2){
   if(!this.epochs.has(meta.epochId)){
    this.epochs.set(meta.epochId, {root: meta.path, number: meta.epochNumber, active: meta.epochNumber === 1})
   }
  }
  const ep = this.epochs.get(meta.epochId)
  if(ep?.active) this.activate(meta.path)
 }

 activate(path){
  const queue = [path]
  while(queue.length){
   const cur = queue.shift()
   const n = this.nodes.get(cur)
   if(!n) continue
   if(n.type === 2 || n.type === 3){
    if(!this.covered.has(cur)) this.frontier.add(cur)
    for(const r of n.refs.filter(r => r.role <= 3)){
     const p = this.refPath(n.datasetId, r)
     this.covered.add(p)
     this.frontier.delete(p)
    }
   } else if(n.type === 4){
    const targetRef = n.refs.find(r => r.role === 5)
    const targetEp = this.epochs.get(targetRef.epochId)
    if(targetEp && !targetEp.active){
     targetEp.active = true
     for(const m of this.members.get(targetRef.epochId) ?? []) queue.push(m)
    }
   }
  }
 }

 verify(path, expectedHash = null, budget = null){
  if(this.nodes.has(path)){
   if(expectedHash) assert.equal(this.nodes.get(path).hash, expectedHash)
   this.todo.delete(path)
   return
  }
  const stack = [{path, expectedHash, b64: null, info: null}]
  while(stack.length){
   const top = stack[stack.length - 1]
   if(this.nodes.has(top.path)){ stack.pop(); continue }
   if(budget && budget.verified >= budget.limit){
    throw new Error('BUDGET_REACHED')
   }
   if(!top.info){
    top.b64 = this.loadBytes(top.path, top.expectedHash)
    top.info = run('davInspect', {}, {path: top.path, bytes: top.b64, expectedFormat: this.format})
   }
   if(top.info.type === 1){
    this.recordNode(top.info, top.b64)
    if(budget) budget.verified++
    stack.pop()
    continue
   }
   const missing = top.info.refPaths.find(r => !this.nodes.has(r.path))
   if(missing){
    stack.push({path: missing.path, expectedHash: missing.hash, b64: null, info: null})
    continue
   }
   const refNodes = {}, refStates = {}
   for(const r of top.info.refPaths) refNodes[r.path] = this.nodes.get(r.path)
   let checkpointCommonState = null, redundantCheckpointSource = false, lateCommonCandidates = []
   if(top.info.type === 2 && top.info.epochNumber > 1){
    const srcs = top.info.refPaths.filter(r => r.role === 2).map(r => r.path)
    for(const a of srcs) for(const b of srcs) if(a !== b && this.isAncestor(a, b)) redundantCheckpointSource = true
    for(const sp of srcs) refStates[sp] = this.loadState(sp)
    if(srcs.length > 1) checkpointCommonState = this.loadState(this.commonCandidates(srcs)[0])
   }
   if(top.info.type === 3){
    const late = top.info.refPaths.filter(r => r.role === 3).map(r => r.path)
    if(late.length){
     const parents = top.info.refPaths.filter(r => r.role === 1).map(r => r.path)
     lateCommonCandidates = this.commonCandidates([...parents, ...late])
    }
   }
   const primary = top.info.refPaths.find(r => r.role <= 3)?.path ?? null
   const meta = run('davVerify', {}, {
    path: top.path,
    bytes: top.b64,
    descriptor: this.descriptor,
    refNodes,
    refStates,
    checkpointCommonState,
    redundantCheckpointSource,
    lateCommonCandidates,
    memberCount: this.members.get(top.info.epochId)?.size ?? 0,
    primaryJumps: this.computeJumps(primary),
    expectedFormat: this.format
   })
   this.recordNode(meta, top.b64)
   if(budget) budget.verified++
   stack.pop()
  }
 }

 discoverAndVerify(maxVerifyPerRound = 64){
  const remotePaths = this.dav.listAllPaths()
  for(const p of remotePaths){
   if(!this.observed.has(p)){
    this.observed.add(p)
    if(!this.nodes.has(p)) this.todo.add(p)
   }
  }
  const budget = {verified: 0, limit: maxVerifyPerRound}
  try{
   // Verify descriptor first if not yet verified
   if(!this.descriptor){
    const descPath = [...this.todo].find(p => p.includes('/descriptor-'))
    if(descPath) this.verify(descPath, null, budget)
   }
   for(const p of [...this.todo]){
    this.verify(p, null, budget)
   }
  }catch(e){
   if(e.message !== 'BUDGET_REACHED') throw e
  }
  return this.todo.size === 0
 }

 sync(localState){
  this.dav.resetRoundCounters()
  if(this.dav.files.size === 0){
   const plan = run('davPlan', localState, {writerId: this.writerId, format: this.format, create: true})
   assert.equal(plan.status, 'CREATE')
   for(const o of plan.objects){
    this.dav.put(o.path, o.bytes)
    this.verify(o.path, o.hash)
   }
   this.baselinePath = plan.baselinePath
   this.activeEpoch = plan.activeEpoch
   return {status: 'CREATE', state: plan.state}
  }

  while(!this.discoverAndVerify(64)){}
  const tips = [...this.frontier].sort()
  const tipNodes = {}, tipStates = {}, epochCounts = {}
  for(const p of tips){
   const n = this.nodes.get(p)
   tipNodes[p] = n
   tipStates[p] = this.loadState(p)
   epochCounts[n.epochId] = this.members.get(n.epochId)?.size ?? 0
  }
  let tipCommonState = null, localBaseState = null, lateCommonPath = null
  if(tips.length > 1){
   const cp = this.commonCandidates(tips)[0]
   tipCommonState = this.loadState(cp)
   lateCommonPath = cp
   tipNodes[cp] = this.nodes.get(cp)
  }
  if(this.baselinePath){
   const lbp = this.commonCandidates([...tips, this.baselinePath])[0]
   localBaseState = this.loadState(lbp)
  }
  const plan = run('davPlan', localState, {
   writerId: this.writerId,
   format: this.format,
   create: false,
   descriptor: this.descriptor,
   tips,
   tipNodes,
   tipStates,
   activeEpoch: this.activeEpoch,
   epochCounts,
   baselinePath: this.baselinePath,
   tipCommonState,
   localBaseState,
   lateCommonPath,
   convergenceRotations: this.convergenceRotations
  })
  if(plan.status === 'ROTATE'){
   for(const o of plan.objects){
    this.dav.put(o.path, o.bytes)
    this.verify(o.path, o.hash)
   }
   this.activeEpoch = plan.activeEpoch
   if(plan.isConvergence) this.convergenceRotations++
   // Immediately follow up to publish local changes on the new epoch
   return this.sync(localState)
  }
  if(plan.status === 'PUBLISH'){
   for(const o of plan.objects){
    this.dav.put(o.path, o.bytes)
    this.verify(o.path, o.hash)
   }
   this.baselinePath = plan.baselinePath
   this.activeEpoch = plan.activeEpoch
   this.convergenceRotations = 0
   return {status: 'PUBLISH', state: plan.state}
  }
  if(plan.status === 'OBSERVED' || plan.status === 'EQUIVALENT_FRONTIERS'){
   this.baselinePath = plan.baselinePath
   this.activeEpoch = plan.activeEpoch
   return {status: plan.status, state: plan.state}
  }
  return plan
 }
}

// =========================================================================
// Test 1: 1024+ Cumulative Commits Across Multiple Epochs (Breaks 481 cap!)
// =========================================================================
const dav = new FakeWebDAV()
const clientA = new IncrementalClient(dav)
let state = run('course', {}, {title: '高等数学', day: 1, startMinute: 480, endMinute: 570, location: '0'})
const created = clientA.sync(state)
assert.equal(created.status, 'CREATE')

let maxRequestsPerRound = 0
let maxBytesPerRound = 0
for(let i = 1; i <= 1024; i++){
 state.entries[0].location = 'Room-' + i
 const res = clientA.sync(state)
 assert.equal(res.status, 'PUBLISH')
 maxRequestsPerRound = Math.max(maxRequestsPerRound, dav.requests)
 maxBytesPerRound = Math.max(maxBytesPerRound, dav.bytesTransferred)
 assert.ok(dav.requests <= 512, 'Single round exceeded 512 requests: ' + dav.requests)
 assert.ok(dav.bytesTransferred <= 64 * 1024 * 1024, 'Single round exceeded 64 MiB')
}
assert.ok(dav.files.size > 1030, 'Expected >1030 objects across epochs, got ' + dav.files.size)
assert.ok(clientA.epochs.size >= 7, 'Expected >=7 epochs across 1024 commits, got ' + clientA.epochs.size)

// Verify cross-language decoding with fnos-app v3-protocol
for(const b64 of [...dav.files.values()].slice(-5)){
 const decoded = decode(Buffer.from(b64, 'base64'))
 assert.ok([1, 2, 3, 4].includes(decoded.type))
}

// Client B joins cold and verifies 1024+ objects incrementally across multiple bounded rounds (simulating restart)
const clientB = new IncrementalClient(dav)
let rounds = 0
while(!clientB.discoverAndVerify(64)){
 rounds++
 assert.ok(rounds < 40, 'Incremental catch-up took too many rounds')
}
assert.ok(rounds >= 10, 'Cold join should proceed across multiple bounded rounds')
const joinedB = clientB.sync({})
assert.equal(joinedB.state.entries[0].location, 'Room-1024')

// =========================================================================
// Test 2: Directory Omission & Corrupted Local Cache Self-Healing
// =========================================================================
const samplePath = [...clientB.cache.keys()].find(p => p.includes('/commit-'))
dav.omittedPaths.add(samplePath)
clientB.discoverAndVerify(64)
assert.ok(clientB.nodes.has(samplePath), 'Directory omission must never delete verified witness')
dav.omittedPaths.delete(samplePath)

// Corrupt local cache bytes for samplePath; client must detect mismatch and heal from remote
clientB.cache.set(samplePath, Buffer.from('corrupted-bytes').toString('base64'))
const healedState = clientB.loadState(samplePath)
assert.ok(healedState.entries.length === 1, 'Corrupted cache must heal from verified remote object')

// =========================================================================
// Test 3: Parallel Equal-Generation Epochs (Convergence Rotation) + Late Commit
// =========================================================================
const dav2 = new FakeWebDAV()
const dev1 = new IncrementalClient(dav2)
const dev2 = new IncrementalClient(dav2)
let s0 = run('course', {}, {title: '线性代数', day: 2, startMinute: 600, endMinute: 690, location: 'B101'})
dev1.sync(s0)
dev2.sync(s0)

// Record a late commit branched from epoch 1 before rotation
const lateBranchState = structuredClone(s0)
lateBranchState.entries.push(run('course', {}, {title: '迟到课程', day: 4, startMinute: 840, endMinute: 930}).entries[0])

// Force two parallel equal-generation rotations (Epoch 2A from dev1, Epoch 2B from dev2)
const e1Tips = [...dev1.frontier]
const e1Node = dev1.nodes.get(e1Tips[0])
const s1A = structuredClone(s0)
s1A.entries[0].location = 'B102'
const s1B = structuredClone(s0)
s1B.entries[0].title = '线性代数（强化）'
const rot1 = run('davPlan', s1A, {
 writerId: dev1.writerId, format: 4, create: false, descriptor: dev1.descriptor,
 tips: e1Tips, tipNodes: {[e1Tips[0]]: e1Node}, tipStates: {[e1Tips[0]]: s0},
 activeEpoch: dev1.activeEpoch, epochCounts: {[e1Node.epochId]: 160}, baselinePath: dev1.baselinePath,
 localBaseState: s0
})
assert.equal(rot1.status, 'ROTATE')
const rot2 = run('davPlan', s1B, {
 writerId: dev2.writerId, format: 4, create: false, descriptor: dev2.descriptor,
 tips: e1Tips, tipNodes: {[e1Tips[0]]: e1Node}, tipStates: {[e1Tips[0]]: s0},
 activeEpoch: dev2.activeEpoch, epochCounts: {[e1Node.epochId]: 160}, baselinePath: dev2.baselinePath,
 localBaseState: s0
})
assert.equal(rot2.status, 'ROTATE')
for(const o of [...rot1.objects, ...rot2.objects]) dav2.put(o.path, o.bytes)

// Now dev1 makes an edit and syncs -> must auto-trigger convergence rotation to Epoch 3 and publish!
const s1 = structuredClone(s0)
s1.entries[0].location = 'B202'
const converged = dev1.sync(s1)
assert.equal(converged.status, 'PUBLISH')
assert.equal(converged.state.entries[0].location, 'B202')
assert.ok([...dev1.epochs.values()].some(e => e.number === 3), 'Parallel equal-gen epochs must converge via Epoch 3')

// Now inject the late commit on Epoch 1 and verify dev1 integrates it cleanly via role=3 LATE + role=4 BASELINE
const latePlan = run('davPlan', lateBranchState, {
 writerId: dev2.writerId, format: 4, create: false, descriptor: dev2.descriptor,
 tips: e1Tips, tipNodes: {[e1Tips[0]]: e1Node}, tipStates: {[e1Tips[0]]: s0},
 activeEpoch: dev2.activeEpoch, epochCounts: {[e1Node.epochId]: 5}, baselinePath: e1Tips[0],
 localBaseState: s0
})
assert.equal(latePlan.status, 'PUBLISH')
for(const o of latePlan.objects) dav2.put(o.path, o.bytes)
const integrated = dev1.sync(converged.state)
assert.equal(integrated.status, 'PUBLISH')
assert.equal(integrated.state.entries.length, 2, 'Late commit on old epoch must integrate without loss')

// =========================================================================
// Test 4: Concurrent Edits During WebDAV Upload (davReplay)
// =========================================================================
const captured = structuredClone(s0)
const published = structuredClone(s0)
published.entries[0].location = '远端教室'
const concurrentLocal = structuredClone(s0)
concurrentLocal.entries.push(
 run('course', {}, {title: '上传期间新增的课程', day: 5, startMinute: 600, endMinute: 690}).entries[0]
)

const replayOk = run('davReplay', concurrentLocal, {capturedLocal: captured, publishedState: published, format: 4})
assert.equal(replayOk.hasConflict, false)
assert.equal(replayOk.needsFollowUpSync, true)
assert.equal(replayOk.state.entries.length, 2)
assert.ok(replayOk.state.entries.some(e => e.location === '远端教室'))
assert.ok(replayOk.state.entries.some(e => e.title === '上传期间新增的课程'))

// Conflicting concurrent edit on the same entry must surface structured conflict (never silent overwrite)
const conflictLocal = structuredClone(s0)
conflictLocal.entries[0].location = '本机冲突教室'
const replayConflict = run('davReplay', conflictLocal, {capturedLocal: captured, publishedState: published, format: 4})
assert.equal(replayConflict.hasConflict, true)
assert.ok(replayConflict.conflicts.length > 0)

// Resolving dav-receipt-replay conflict with explicit per-group choice must succeed for both local and remote
const chooseLocal = Object.fromEntries(replayConflict.conflicts.map(c => [c.key, 'local']))
const resolvedLocal = run('davReplay', conflictLocal, {
 capturedLocal: captured, publishedState: published, format: 4, choice: chooseLocal
})
assert.equal(resolvedLocal.hasConflict, false)
assert.equal(resolvedLocal.needsFollowUpSync, true)
assert.equal(resolvedLocal.state.entries[0].location, '本机冲突教室')

const chooseRemote = Object.fromEntries(replayConflict.conflicts.map(c => [c.key, 'remote']))
const resolvedRemote = run('davReplay', conflictLocal, {
 capturedLocal: captured, publishedState: published, format: 4, choice: chooseRemote
})
assert.equal(resolvedRemote.hasConflict, false)
assert.equal(resolvedRemote.needsFollowUpSync, false)
assert.equal(resolvedRemote.state.entries[0].location, '远端教室')

// =========================================================================
// Test 5: 3-Branch Remote Conflict Folding Must Never Drop 3rd Branch
// =========================================================================
const dav3 = new FakeWebDAV()
const c3a = new IncrementalClient(dav3)
const c3b = new IncrementalClient(dav3)
const c3c = new IncrementalClient(dav3)
const base3 = run('course', {}, {title: '概率论', day: 3, startMinute: 480, endMinute: 570, location: 'C101'})
c3a.sync(base3)
c3b.sync(base3)
c3c.sync(base3)
const rootTip = [...c3a.frontier][0]
const rootNode = c3a.nodes.get(rootTip)

// Three concurrent branches from the same root:
// Branch 1 & 2 conflict on entry[0].location; Branch 3 adds a brand-new course (must NOT be dropped!)
const b1 = structuredClone(base3); b1.entries[0].location = '分支1教室'
const b2 = structuredClone(base3); b2.entries[0].location = '分支2教室'
const b3 = structuredClone(base3)
b3.entries.push(run('course', {}, {title: '第三分支新增课程', day: 5, startMinute: 900, endMinute: 990}).entries[0])

for (const [cl, st] of [[c3a, b1], [c3b, b2], [c3c, b3]]) {
 const p = run('davPlan', st, {
  writerId: cl.writerId, format: 4, create: false, descriptor: cl.descriptor,
  tips: [rootTip], tipNodes: {[rootTip]: rootNode}, tipStates: {[rootTip]: base3},
  activeEpoch: cl.activeEpoch, epochCounts: {[rootNode.epochId]: 2},
  baselinePath: rootTip, localBaseState: base3
 })
 assert.equal(p.status, 'PUBLISH')
 for (const o of p.objects) dav3.put(o.path, o.bytes)
}

const observer3 = new IncrementalClient(dav3)
observer3.discoverAndVerify(100)
const tips3 = [...observer3.frontier].sort()
assert.equal(tips3.length, 3)
const tipNodes3 = {}
const tipStates3 = {}
for (const p of tips3) {
 tipNodes3[p] = observer3.nodes.get(p)
 tipStates3[p] = observer3.loadState(p)
}
const conflictPlan3 = run('davPlan', base3, {
 writerId: observer3.writerId, format: 4, create: false, descriptor: observer3.descriptor,
 tips: tips3, tipNodes: tipNodes3, tipStates: tipStates3,
 activeEpoch: rootNode.epochId, epochCounts: {[rootNode.epochId]: 4},
 baselinePath: rootTip, localBaseState: base3, tipCommonState: base3
})
assert.equal(conflictPlan3.status, 'CONFLICT')
assert.ok(conflictPlan3.conflicts.length > 0)
const choice3 = Object.fromEntries(conflictPlan3.conflicts.map(c => [c.key, 'remote']))
const resolvedPlan3 = run('davPlan', base3, {
 writerId: observer3.writerId, format: 4, create: false, descriptor: observer3.descriptor,
 tips: tips3, tipNodes: tipNodes3, tipStates: tipStates3,
 activeEpoch: rootNode.epochId, epochCounts: {[rootNode.epochId]: 4},
 baselinePath: rootTip, localBaseState: base3, tipCommonState: base3, choice: choice3
})
assert.equal(resolvedPlan3.status, 'PUBLISH')
assert.equal(resolvedPlan3.state.entries.length, 2, '3rd concurrent branch addition must be preserved when resolving 3-way remote conflict')
assert.ok(resolvedPlan3.state.entries.some(e => e.title === '第三分支新增课程'))

console.log(
 `WebDAV v3 scale & fault tests OK (1024 commits, ${dav.files.size} objects, ${clientA.epochs.size} epochs, max ${maxRequestsPerRound} req/round, max ${maxBytesPerRound} bytes/round)`
)
