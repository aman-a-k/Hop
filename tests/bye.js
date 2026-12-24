const {chromium}=require('playwright');const {spawn}=require('child_process');const fs=require('fs');const W='/tmp/byew';fs.rmSync(W,{recursive:true,force:true});fs.mkdirSync(W);const sleep=ms=>new Promise(r=>setTimeout(r,ms));
(async()=>{const hop=spawn('/tmp/hoplinux',['-serve','-data',W+'/c','-save',W+'/i']);await sleep(700);const k=JSON.parse(fs.readFileSync(W+'/c/config.json'));const u=`http://127.0.0.1:${k.port}/open?k=${k.admin}`;
const b=await chromium.launch(),c=await b.newContext();const a=await c.newPage();await a.goto(u);await sleep(400);const d=await c.newPage();await d.goto(u);await sleep(900);
console.log('first window:',a.isClosed()?'closed':await a.innerText('h1'),'| second:',await d.innerText('#ptitle'));
fs.writeFileSync(W+'/f.txt','x');await d.setInputFiles('#files',W+'/f.txt');await sleep(400);const e=await c.newPage();await e.goto(u);await sleep(900);console.log('window with files stays:',!d.isClosed()&&await d.locator('.row').count()===1);
await e.reload();await sleep(700);console.log('after reload:',await e.locator('#dtitle').innerText());hop.kill();await b.close()})()
