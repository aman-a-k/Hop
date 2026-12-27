// The website on this computer, with the real api/box.js behind it and a plain map in place of Vercel's cache.
// node web.js [port] or require('./web.js').start(port)
const http=require('http'),fs=require('fs'),path=require('path');const root=path.join(__dirname,'../website');
const types={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css','.png':'image/png','.webp':'image/webp','.apk':'application/vnd.android.package-archive'};
exports.start=async(port=0)=>{
  const notes=new Map(),src=fs.readFileSync(root+'/api/box.js','utf8').replace(/^import .*$/m,'const getCache=()=>globalThis.hopNotes;');
  globalThis.hopNotes={get:async k=>notes.get(k)??null,set:async(k,v)=>{notes.set(k,v)}};
  const box=await import('data:text/javascript;base64,'+Buffer.from(src).toString('base64'));const s={notes,down:false};
  s.server=http.createServer(async(q,r)=>{
    const u=new URL(q.url,'http://x');
    if(u.pathname==='/api/box'){
      if(s.down){q.destroy();return}
      const body=[];for await(const c of q)body.push(c);
      const a=await box[q.method](new Request('http://x'+q.url,{method:q.method,headers:{'content-length':String(Buffer.concat(body).length)},body:q.method==='POST'?Buffer.concat(body):undefined}));
      r.writeHead(a.status,Object.fromEntries(a.headers));r.end(Buffer.from(await a.arrayBuffer()));return}
    let p=path.join(root,'public',path.normalize(u.pathname==='/'?'/index.html':u.pathname));if(!path.extname(p))p+='.html';
    if(!fs.existsSync(p)){r.writeHead(404);r.end();return}
    r.writeHead(200,{'Content-Type':types[path.extname(p)]||'application/octet-stream'});fs.createReadStream(p).pipe(r)});
  await new Promise(a=>s.server.listen(port,'127.0.0.1',a));s.url='http://127.0.0.1:'+s.server.address().port;return s};
if(require.main===module)exports.start(+process.argv[2]||8080).then(s=>console.log(s.url));
