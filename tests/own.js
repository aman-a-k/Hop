// An old browser window must never take over from Hop's own window.
const {chromium}=require('playwright');const {spawn}=require('child_process');const fs=require('fs');const W='/tmp/ownw';fs.rmSync(W,{recursive:true,force:true});fs.mkdirSync(W);const sleep=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{const hop=spawn('/tmp/hoplinux',['-serve','-data',W+'/c','-save',W+'/i']);await sleep(700);const k=JSON.parse(fs.readFileSync(W+'/c/config.json'));const u=`http://127.0.0.1:${k.port}/open?k=${k.admin}`;
const b=await chromium.launch(),c=await b.newContext(),oc=await b.newContext();await oc.addInitScript(()=>{window.msgs=[];window.webkit={messageHandlers:{hop:{postMessage:m=>msgs.push(m)}}}});
const old=await c.newPage();await old.goto(u);await sleep(300);const own=await oc.newPage();await own.goto(u);await sleep(900);
const t=async p=>p.isClosed()?'closed':(await p.innerText('body')).slice(0,34).replace(/\n/g,' ');
console.log('own opens:  old =',await t(old),'| own =',await t(own));
const late=await c.newPage();await late.goto(u);await sleep(900);console.log('late browser window:',await t(late),'| own =',await t(own));
await own.reload();await sleep(900);console.log('own reloaded:',await t(own));console.log('told the window:',JSON.stringify(await own.evaluate(()=>msgs)));
hop.kill();await b.close()})()
