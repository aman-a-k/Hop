// Two browsers send to each other through the online page, over a real WebRTC link. node online.js
const {chromium}=require('playwright');const fs=require('fs'),os=require('os'),path=require('path'),crypto=require('crypto');const web=require('./web.js');
const T=fs.mkdtempSync(os.tmpdir()+'/online'),sha=p=>crypto.createHash('sha1').update(fs.readFileSync(p)).digest('hex');let bad=0;
const ok=(n,y,x='')=>{console.log(y?'ok  ':'FAIL',n,x);if(!y)bad++};const make=(n,s)=>{const p=path.join(T,n);fs.writeFileSync(p,crypto.randomBytes(s));return p};
(async()=>{
  const s=await web.start(),b=await chromium.launch();const open=async(u,o={})=>{const c=await b.newContext({acceptDownloads:true,...o}),p=await c.newPage();p.on('pageerror',e=>{console.log('ERR',e.message);bad++});p.on('console',m=>{if(m.type()==='error'&&!/Failed to load/.test(m.text()))console.log('page:',m.text().slice(0,200))});await p.goto(s.url+u);return p};
  const h=await open('/send');await h.waitForFunction(()=>window.eval('host&&host.url'));const url=await h.evaluate('host.url');
  ok('the code holds a link with a secret',/\/send#[\w-]{22}$/.test(url));
  const g=await open('/send'+new URL(url).hash,{viewport:{width:390,height:844},userAgent:'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Version/18.0 Mobile/15E148 Safari/604.1'});
  await g.waitForFunction(()=>window.eval('me.on'),null,{timeout:20000});await h.waitForFunction(()=>document.querySelector('#title').textContent.includes('is here'));
  ok('the host sees who came',(await h.textContent('#title'))==='iPhone is here',await h.textContent('#title'));
  ok('nothing readable is left with the server',[...s.notes.values()].every(v=>/^[\w-]+$/.test(v)&&!Buffer.from(v,'base64url').toString().includes('candidate')));
  const A=make('film.mov',70e6),B=make('note.txt',1200),E=make('empty.txt',0);
  const state=(p,who,i=0)=>p.waitForFunction(([w,i])=>{const f=window.eval(w);const x=f&&f.all[i];return x&&!x.live&&x.state},[who,i],{timeout:90000}).then(x=>x.jsonValue());
  let t=Date.now();await g.setInputFiles('#pick',[A,B,E]);ok('guest sends three files',await state(g,'me')==='done',`${Math.round(70/((Date.now()-t)/1000))} MB/s`);
  ok('host has them',await state(h,'pick')==='done');
  const downs=[];h.on('download',d=>downs.push(d));await h.click('#all');await h.waitForTimeout(1500);
  const sums=[];for(const d of downs)sums.push([d.suggestedFilename(),sha(await d.path())]);
  ok('they are the same, byte by byte',sums.length===3&&sums.every(([n,x])=>x===sha(path.join(T,n))),sums.map(x=>x[0]).join());
  await h.setInputFiles('#pick',[B]);ok('host sends back',await state(g,'me',1)==='done'||await state(g,'me',0)==='done');
  // The link breaks in the middle of a big file and comes back.
  const C=make('big.bin',120e6);await g.setInputFiles('#pick',[C]);
  await h.waitForFunction(()=>{const x=[...window.eval('pick').in.values()].pop();return x.saved>15e6&&x.live});
  const at=await h.evaluate(()=>{const f=window.eval('pick'),x=[...f.in.values()].pop();f.pc.close();f.cut();return x.saved});
  await h.waitForFunction(()=>{const x=[...window.eval('pick').in.values()].pop();return x.state==='done'},null,{timeout:90000});
  ok('a broken link goes on where it stopped',at>0&&at<120e6,Math.round(at/1e6)+' MB were there');
  const same=await h.evaluate(async()=>{const x=[...window.eval('pick').in.values()].pop();const d=await crypto.subtle.digest('SHA-1',await x.files[0].result.arrayBuffer());return [...new Uint8Array(d)].map(b=>b.toString(16).padStart(2,'0')).join('')});ok('and the file is whole',same===sha(C));
  // Cancelling, from each side.
  await g.setInputFiles('#pick',[C]);await h.waitForFunction(()=>[...window.eval('pick').in.values()].pop().live);await h.evaluate(()=>{const f=window.eval('pick');f.cancel([...f.in.values()].pop())});
  await g.waitForFunction(()=>window.eval('me').out.at(-1).state==='stopped');ok('host cancels',true);
  await g.setInputFiles('#pick',[B]);await g.waitForFunction(()=>window.eval('me').out.at(-1).state==='done');ok('and the next one still works',true);
  // A second guest, at the same time.
  const g2=await open('/send'+new URL(url).hash);await g2.waitForFunction(()=>window.eval('me.on'),null,{timeout:20000});await g2.setInputFiles('#pick',[B]);await g2.waitForFunction(()=>window.eval('me').out[0].state==='done');ok('a second guest',await h.evaluate('friends().filter(f=>f.on).length')===2);
  // Someone with a wrong code gets nowhere.
  const g3=await open('/send#'+'A'.repeat(22));await g3.waitForTimeout(3000);ok('a wrong code does not get in',!(await g3.evaluate('me.on')));
  await h.close({runBeforeUnload:false});await g.waitForFunction(()=>document.querySelector('#title').textContent==='This code is closed',null,{timeout:30000});ok('closing the page closes the code',true);
  await b.close();s.server.close();fs.rmSync(T,{recursive:true});console.log(bad?bad+' failed':'all passed');process.exit(bad?1:0)})().catch(e=>{console.log('ERR',e);process.exit(1)});
