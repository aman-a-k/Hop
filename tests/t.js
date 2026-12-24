const {chromium,devices}=require(process.env.PW||'playwright');const {spawn}=require('child_process');const fs=require('fs'),https=require('https'),crypto=require('crypto'),os=require('os');
const W='/tmp/webw';fs.rmSync(W,{recursive:true,force:true});fs.mkdirSync(W);
const ip=Object.values(os.networkInterfaces()).flat().find(a=>a.family==='IPv4'&&!a.internal).address;
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const agent=new https.Agent({rejectUnauthorized:false});
const app=(m,p,b,h={})=>new Promise((ok,no)=>{const r=https.request({agent,host:ip,port:4747,path:p,method:m,headers:{'X-Hop':'1','X-Hop-Phone':'vivo V2193',...h}},x=>{const fp=crypto.createHash('sha256').update(x.socket.getPeerCertificate().raw||'').digest();let s='';x.on('data',d=>s+=d);x.on('end',()=>ok({code:x.statusCode,text:s,fp}))});r.on('error',no);if(b)r.write(JSON.stringify(b));r.end()});
(async()=>{
 const hop=spawn('/tmp/hoplinux',['-serve','-data',W+'/cfg','-save',W+'/in'],{stdio:['ignore',fs.openSync(W+'/log','w'),fs.openSync(W+'/log','a')]});await sleep(700);
 const cfg=JSON.parse(fs.readFileSync(W+'/cfg/config.json'));
 const br=await chromium.launch();const errs=[];
 const mac=await(await br.newContext({viewport:{width:920,height:720},deviceScaleFactor:1})).newPage();mac.on('pageerror',e=>errs.push('mac '+e));mac.on('console',m=>m.type()==='error'&&errs.push('mac '+m.text()));
 await mac.goto(`http://127.0.0.1:4747/open?k=${cfg.admin}`);await sleep(600);await mac.screenshot({path:'m1.png'});
 const who=await app('GET','/api/who');await sleep(500);await mac.screenshot({path:'m2.png'});
 await mac.click('#near button');const w2=JSON.parse((await app('GET','/api/who')).text);console.log('invited',w2.invite);
 const nonce=crypto.randomBytes(16);const h=JSON.parse((await app('POST','/api/hello',{name:'vivo V2193',commit:crypto.createHash('sha256').update(nonce).digest('hex')})).text);
 console.log('wrong nonce',(await app('POST','/api/hello/'+h.rid,{nonce:'00'})).code);
 console.log('show',(await app('POST','/api/hello/'+h.rid,{nonce:nonce.toString('hex')})).code);await sleep(500);
 await mac.screenshot({path:'m3.png'});await mac.click('#ask .push');await sleep(300);
 const st=JSON.parse((await app('GET','/api/hello/'+h.rid)).text);console.log(st.state,st.token===cfg.token,'again',(await app('GET','/api/hello/'+h.rid)).code);
 // plain http must not hand out a token
 console.log('hello over http',(await fetch(`http://${ip}:4747/api/hello`,{method:'POST',headers:{'X-Hop':'1'},body:'{}'})).status);
 const ctx=await br.newContext({...devices['Pixel 7'],colorScheme:'light'});const ph=await ctx.newPage();ph.on('pageerror',e=>errs.push('phone '+e));
 await ph.goto(`http://${ip}:4747/`);await sleep(300);await ph.screenshot({path:'p1.png'});
 await ph.goto(`http://${ip}:4747/p/${cfg.token}`);await sleep(800);await ph.screenshot({path:'p2.png',fullPage:true});
 const [d]=await Promise.all([ph.waitForEvent('download'),ph.click('#getapp')]);console.log('apk',d.suggestedFilename(),fs.readFileSync(await d.path()).equals(fs.readFileSync('/root/work/android/out/Hop.apk')));
 fs.writeFileSync(W+'/Lecture 12.pdf',Buffer.alloc(3e6,1));
 await ph.setInputFiles('#f2',W+'/Lecture 12.pdf');await sleep(1500);
 await mac.setInputFiles('#files',[W+'/Lecture 12.pdf']);await sleep(700);await mac.screenshot({path:'m4.png'});
 await mac.click('#prefs');await sleep(300);await mac.screenshot({path:'m5.png'});await mac.click('#set [data-close]');
 await mac.evaluate(()=>hop('bluetooth'));await sleep(300);await mac.screenshot({path:'m6.png'});await mac.click('#bt [data-close]');
 await mac.emulateMedia({colorScheme:'dark'});await mac.click('#show');await app('GET','/api/who');await sleep(600);await mac.screenshot({path:'m7.png'});
 // decline
 await app('GET','/api/who');const h2=JSON.parse((await app('POST','/api/hello',{name:'x',commit:crypto.createHash('sha256').update(nonce).digest('hex')})).text);await app('POST','/api/hello/'+h2.rid,{nonce:nonce.toString('hex')});await sleep(500);
 await mac.keyboard.press('Escape');await sleep(300);console.log('escape means',(await app('GET','/api/hello/'+h2.rid)).text,'then',(await app('POST','/api/hello',{name:'x',commit:'00'.repeat(32)})).code);
 // restart keeps history
 hop.kill('SIGTERM');await sleep(1500);const hop2=spawn('/tmp/hoplinux',['-serve','-data',W+'/cfg','-save',W+'/in']);await sleep(4000);console.log('rows after restart',await mac.locator('.row').count(),await mac.locator('.row').first().innerText());
 console.log('errors',errs);hop2.kill();await br.close();
})().catch(e=>{console.error(e);process.exit(1)});
