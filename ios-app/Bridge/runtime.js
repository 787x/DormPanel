import {Buffer} from 'buffer'
import {sha256} from '@noble/hashes/sha2.js'
globalThis.Buffer=Buffer
globalThis.performance ??= {now:()=>Date.now()}
globalThis.structuredClone ??= function copy(x){
 if(!x||typeof x!=='object')return x
 if(x instanceof Uint8Array)return Buffer.from(x)
 return Array.isArray(x)?x.map(copy):Object.fromEntries(Object.entries(x).map(([k,v])=>[k,copy(v)]))
}
globalThis.TextEncoder ??= class {encode(s){return Buffer.from(s)}}
globalThis.TextDecoder ??= class {
 constructor(enc='utf-8',options={}){this.enc=enc;this.options=options}
 decode(bytes){
  const buf=Buffer.from(bytes)
  let text=buf.toString('utf8')
  if(this.enc==='gb18030')text=nativeGB(buf.toString('base64'))
  else if(this.options.fatal&&!Buffer.from(text).equals(buf))throw Error('非法 UTF-8')
  if(text==null)throw Error('无法识别文件编码')
  return this.options.ignoreBOM?text:text.replace(/^\uFEFF/,'')
 }
}
export const TextDecoder=globalThis.TextDecoder
export const randomUUID=()=>nativeUUID()
export function createHash(name){
 if(name!=='sha256')throw Error(name)
 const h=sha256.create()
 return {update(v,enc){h.update(Buffer.from(v,enc));return this},digest(enc){const b=Buffer.from(h.digest());return enc?b.toString(enc):b}}
}
const unsupportedFS=()=>{throw Error('文件系统操作在浏览器/JSC 运行时不可用')}
export const stat=unsupportedFS,mkdir=unsupportedFS,readFile=unsupportedFS,rename=unsupportedFS,open=unsupportedFS,unlink=unsupportedFS,realpath=unsupportedFS
export const join=(...parts)=>parts.filter(Boolean).join('/')
export const dirname=p=>String(p).split('/').slice(0,-1).join('/')||'.'
export const resolve=(...parts)=>parts.filter(Boolean).join('/')

