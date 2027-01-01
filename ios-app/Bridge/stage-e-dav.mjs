// Loopback only. No filesystem mapping, external credentials or writable
// production namespace. Duplicate PUT is always rejected.
import {createServer} from 'node:http'
import {writeFileSync} from 'node:fs'
import {join} from 'node:path'

const files=new Map(), folders=new Set()
const server=createServer(async(req,res)=>{
 const path=req.url
 const respond=(code,body)=>{res.writeHead(code);res.end(body)}
 if(!/^\/dormpanel-sync-v3(-shared)?\/[a-z0-9./-]*$/.test(path))return respond(400)
 if(req.method==='MKCOL'){
  if(folders.has(path))return respond(405)
  folders.add(path)
  return respond(201)
 }
 if(req.method==='GET')return files.has(path)?respond(200,files.get(path)):respond(404)
 if(req.method==='PUT'){
  if(!folders.has(path.slice(0,path.lastIndexOf('/')+1)))return respond(409)
  const data=[]
  for await(const chunk of req)data.push(chunk)
  if(files.has(path))return respond(412)
  files.set(path,Buffer.concat(data))
  return respond(201)
 }
 if(req.method!=='PROPFIND'||!folders.has(path))return respond(404)
 const responses=[]
 for(const key of [...folders,...files.keys()]){
  if(!key.startsWith(path)||key.slice(path.length).replace(/\/$/,'').includes('/'))continue
  const type=folders.has(key)?'<d:collection/>':''
  responses.push('<d:response><d:href>'+key+'</d:href><d:propstat><d:prop><d:resourcetype>'+
   type+'</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>')
 }
 res.setHeader('Content-Type','application/xml')
 respond(207,'<d:multistatus xmlns:d="DAV:">'+responses.join('')+'</d:multistatus>')
})
server.listen(0,'127.0.0.1',()=>{
 writeFileSync(join(process.env.IOS_INTEROP_DIR,'port'),String(server.address().port),{flag:'wx'})
})
