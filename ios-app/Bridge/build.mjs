import {build} from 'esbuild'
import {readFileSync} from 'node:fs'
import {resolve} from 'node:path'
// Keep the canonical server validator, with static imports instead of Node's filesystem loader.
const source=readFileSync('../sync-server/src/domain.mjs','utf8')
const domain=source.slice(source.indexOf('export const registry')).replace('export const { Catalog } = catalogMod;', '')
const modules={protocol:'protocol',v3Protocol:'v3-protocol',sharedRecords:'shared-records',sharedTypesMod:'shared-types',sharedColors:'shared-course-colors',sharedProductivity:'shared-productivity',productivityMod:'productivity',projection:'projection',importMod:'import',icsExport:'ics-export',mergeMod:'merge'}
await build({entryPoints:['Bridge/entry.js'],outfile:'Generated/Domain.js',bundle:true,platform:'browser',
  target:'safari18',nodePaths:[resolve('node_modules')],alias:{'node:crypto':resolve('Bridge/runtime.js'),'node:util':resolve('Bridge/runtime.js'),'node:fs/promises':resolve('Bridge/runtime.js'),'node:path':resolve('Bridge/runtime.js')},
  plugins:[{name:'static-domain',setup(b){
    b.onLoad({filter:/sync-server\/src\/domain\.mjs$/},()=>({contents:Object.entries(modules).map(([id,name])=>'import * as '+id+' from "../../fnos-app/src/'+name+'.mjs"').join('\n')+'\n'+domain,loader:'js'}))
  }}]})
