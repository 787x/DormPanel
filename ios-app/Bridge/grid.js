import {Temporal} from '@js-temporal/polyfill'

// Match CourseColorAllocation with an empty device-local preference cache.
export function assignColors(state, rows) {
  const frame = (...parts) => parts.map(s => s.length + ':' + s).join('')
  const keys = new Map(), titles = new Map()
  for (const entry of state.entries) keys.set(frame('',entry.id),frame('local',entry.id))
  for (const r of state.imported) {
    const id = frame(r.sourceId,r.seriesId)
    if (!titles.has(id)) titles.set(id,r.title)
    else if (titles.get(id)!==r.title) titles.set(id,null)
    keys.set(id,titles.get(id)===null ? frame('ambiguous',r.sourceId,r.seriesId)
      : frame('import',r.sourceId,r.title))
  }
  const result = new Map(), counts = Array(16).fill(0)
  for (const key of [...new Set(keys.values())].sort()) {
    let slot = 0
    for (let i=0;i<key.length;i++) slot = (31*slot + key.charCodeAt(i)) & 15
    while (counts[slot] > Math.min(...counts)) slot = (slot+1)%16
    result.set(key,slot)
    counts[slot]++
  }
  for (const r of rows) r.paletteIndex = result.get(keys.get(frame(r.sourceId??'',r.colorSeriesId??r.seriesId)))??0
}

export function segments(rows, first, zone) {
  const result = []
  let date = Temporal.PlainDate.from(first)
  for (let i=0;i<7;i++,date=date.add({days:1})) {
    const midnight = date.toZonedDateTime(zone)
    const from = midnight.epochMilliseconds, to = midnight.add({days:1}).startOfDay().epochMilliseconds
    rows.forEach((r,index)=>{
      if (r.start>=to || r.end<=from) return
      result.push({index,date:date.toString(),startMinute:r.start<from?0:r.startMinute,
        endMinute:r.end>=to?1440:r.endMinute})
    })
  }
  return result
}
