// A guest's browser against the real Mac program: over the code that works anywhere, and over this Mac's own page.
// Build first: cd ../mac && go generate && go build -o /tmp/hoplinux . Then node guest.js
const {chromium}=require('playwright');const {spawn}=require('child_process');const fs=require('fs'),os=require('os'),path=require('path'),crypto=require('crypto');const web=require('./web.js');
const T=fs.mkdtempSync(os.tmpdir()+'/guest'),IN=T+'/in',sleep=ms=>new Promise(r=>setTimeout(r,ms)),sha=p=>crypto.createHash('sha1').update(fs.readFileSync(p)).digest('hex');let bad=0;
const ok=(n,y,x='')=>{console.log(y?'ok  ':'FAIL',n,x);if(!y)bad++};const make=(n,s)=>{const p=path.join(T,n);fs.writeFileSync(p,crypto.randomBytes(s));return p};
const till=async(f,ms=30000)=>{for(const t=Date.now();Date.now()-t<ms;await sleep(60)){const x=await f();if(x)return x}throw Error('waited too long for '+f)};
(async()=>{
  const s=await web.start(),hop=spawn('/tmp/hoplinux',['-serve','-data',T+'/c','-save',IN],{env:{...process.env,HOP_SITE:s.url}});let log='';hop.stderr.on('data',d=>log+=d);
  await till(()=>fs.existsSync(T+'/c/config.json')&&/on port/.test(log));const k=JSON.parse(fs.readFileSync(T+'/c/config.json'));
  const b=await chromium.launch(),open=async(u,o={})=>{const c=await b.newContext({acceptDownloads:true,...o}),p=await c.newPage();p.on('pageerror',e=>{console.log('ERR',e.message);bad++});await p.goto(u);return p};
  const m=await open(`http://127.0.0.1:${k.port}/open?k=${k.admin}`,{viewport:{width:900,height:620},deviceScaleFactor:1.5});await m.waitForFunction(()=>window.eval('S'));
  const S=()=>m.evaluate('S'),item=async(i=0)=>(await S()).items[i];
  await m.click('#guestb');const link=(await till(async()=>(await S()).guest.link));ok('the Mac shows a code',link.startsWith(s.url+'/send#'));
  const phone={viewport:{width:390,height:780},userAgent:'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Safari/604.1'};
  const g=await open(link,phone);await g.waitForFunction(()=>window.eval('me.on'));await till(async()=>(await S()).guest.people.length===1);
  ok('the Mac sees who came',(await m.textContent('#gwho')).startsWith('iPhone is here'),await m.textContent('#gwho'));if(process.argv[2])await m.screenshot({path:process.argv[2]+'/guest-here.png'});
  const A=make('film.mov',120e6),B=make('note.txt',1200),E=make('empty.txt',0),st=(i)=>g.waitForFunction(i=>{const x=window.eval('me').all.at(i);return x&&!x.live&&x.state},i,{timeout:60000}).then(x=>x.jsonValue());
  let t=Date.now();await g.setInputFiles('#pick',[A,B,E]);ok('three files arrive',await st(-1)==='done',Math.round(120/((Date.now()-t)/1000))+' MB/s');
  ok('byte by byte',['film.mov','note.txt','empty.txt'].every(n=>sha(IN+'/'+n)===sha(T+'/'+n)));let i=await item();ok('the list says from whom',i.from==='iPhone'&&i.state==='done');
  await m.setInputFiles('#gpick',[A,B]);await g.waitForFunction(()=>{const x=[...window.eval('me').in.values()][0];return x&&x.state==='done'},null,{timeout:60000});
  const same=await g.evaluate(async()=>{const x=[...window.eval('me').in.values()][0],d=await crypto.subtle.digest('SHA-1',await x.files[0].result.arrayBuffer());return [...new Uint8Array(d)].map(b=>b.toString(16).padStart(2,'0')).join('')});ok('the Mac sends back, whole',same===sha(A));
  await till(async()=>(await item()).state==='done');ok('and sees that it arrived',(await item()).dir==='phone');
  // The link breaks in the middle, each way.
  const C=make('big.bin',150e6);await g.setInputFiles('#pick',[C]);await till(async()=>{const x=await item();return x.dir==='mac'&&x.moved>10e6});await g.evaluate(()=>{const f=window.eval('me');f.dc.close();f.cut()});
  await till(async()=>(await item()).state==='done',60000);ok('a broken link goes on',sha(IN+'/big.bin')===sha(C));
  await m.setInputFiles('#gpick',[C]);await g.waitForFunction(()=>{const x=[...window.eval('me').in.values()][1];return x&&x.saved>10e6});await g.evaluate(()=>{const f=window.eval('me');f.dc.close();f.cut()});
  await g.waitForFunction(()=>[...window.eval('me').in.values()][1].state==='done',null,{timeout:60000});
  const same2=await g.evaluate(async()=>{const x=[...window.eval('me').in.values()][1],d=await crypto.subtle.digest('SHA-1',await x.files[0].result.arrayBuffer());return [...new Uint8Array(d)].map(b=>b.toString(16).padStart(2,'0')).join('')});ok('also from the Mac',same2===sha(C));
  // Cancelling.
  await g.setInputFiles('#pick',[C]);await till(async()=>{const x=await item();return x.dir==='mac'&&x.moved>5e6});await m.evaluate(()=>window.eval("post('/api/cancel/'+S.items[0].id)"));await g.waitForFunction(()=>window.eval('me').out.at(-1).state==='stopped');await till(async()=>(await item()).state==='cancelled');ok('the Mac cancels',true);
  await g.setInputFiles('#pick',[C]);await till(async()=>{const x=await item();return x.state==='moving'&&x.moved>5e6});await g.evaluate(()=>{const f=window.eval('me');f.cancel(f.out.at(-1))});await till(async()=>(await item()).state==='cancelled');ok('the guest cancels',true,(await item()).err);
  ok('nothing half is left',!fs.readdirSync(IN).some(n=>n.endsWith('hop-part')));
  // Someone else’s phone cannot see any of it, and a guest cannot do what the phone can.
  const r=await fetch(`http://127.0.0.1:${k.port}/api/events`,{headers:{Cookie:'hop_guest='+(await S()).guest.near}});ok('a guest is not a phone',r.status===403);
  // Without internet the Mac hands out the page itself.
  s.down=true;await till(async()=>(await S()).guest.offline);await sleep(300);const u=await m.evaluate('qrGuest');ok('without internet the code changes by itself',/^http:\/\/[\d.]+:\d+\/g\/[0-9a-f]{32}$/.test(u),u.replace(/[0-9a-f]{32}/,'…'));if(process.argv[2])await m.screenshot({path:process.argv[2]+'/guest-near.png'});
  const n=await open(u,{...phone,userAgent:phone.userAgent.replace('iPhone;','iPhone;')});await till(()=>n.evaluate('me.on'));const D=make('near.bin',90e6);t=Date.now();await n.setInputFiles('#pick',[D,B]);
  await till(()=>n.evaluate('!me.out[0].live'),60000);ok('files over the same Wi-Fi only',await n.evaluate("me.out[0].state")==='done'&&sha(IN+'/near.bin')===sha(D),Math.round(90/((Date.now()-t)/1000))+' MB/s');if(process.argv[2])await n.screenshot({path:process.argv[2]+'/near-page.png'});
  ok('a second copy gets a name of its own',fs.existsSync(IN+'/note (1).txt'));
  s.down=false;await m.click('#guest [data-close]');await till(()=>n.evaluate("me.trouble==='closed'"),15000);ok('closing it ends both',!(await S()).guest.open);
  await g.waitForFunction(()=>window.eval('me').trouble==='closed',null,{timeout:15000});
  await b.close();hop.kill();s.server.close();if(bad)console.log(log.slice(-2000));fs.rmSync(T,{recursive:true});console.log(bad?bad+' failed':'all passed');process.exit(bad?1:0)})().catch(e=>{console.log('ERR',e);process.exit(1)});
