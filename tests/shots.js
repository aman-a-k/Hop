// Pictures of the Mac window in every state, light and dark. node shots.js [light|dark] [state,...]
const {chromium}=require('playwright');const {spawn}=require('child_process');const fs=require('fs');
const W='/tmp/shotw'+(process.argv[2]||'')+process.pid;fs.rmSync(W,{recursive:true,force:true});fs.mkdirSync(W);fs.mkdirSync('s',{recursive:true});const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const scheme=process.argv[2]||'light',only=(process.argv[3]||'').split(',').filter(Boolean),web=process.argv[4]==='web';
(async()=>{const hop=spawn('/tmp/hoplinux',['-serve','-data',W+'/c','-save',W+'/i']);await sleep(500);const k=JSON.parse(fs.readFileSync(W+'/c/config.json'));
const b=await chromium.launch({args:['--use-gl=angle','--use-angle=swiftshader','--enable-unsafe-swiftshader']});
const c=await b.newContext({viewport:{width:900,height:620},deviceScaleFactor:1.5,colorScheme:scheme});
if(!web)await c.addInitScript(()=>{window.webkit={messageHandlers:{hop:{postMessage:()=>{}}}}});
const p=await c.newPage();p.on('console',m=>{if(['error','warning'].includes(m.type()))console.log('page:',m.text().slice(0,300))});p.on('pageerror',e=>console.log('ERR',e.message));
await p.goto(`http://127.0.0.1:${k.port}/open?k=${k.admin}`);await sleep(500);
// What real window glass over a blue desktop would look like behind the page.
if(!web)await p.addStyleTag({content:scheme==='dark'?'html{background:linear-gradient(150deg,#26303f,#232329 55%,#2a2838)!important}':'html{background:linear-gradient(150deg,#e3ecf8,#f1f1f6 55%,#e8e6f6)!important}'});
const base={mac:'My MacBook',phone:false,pname:'V2151',near:[],asks:[],items:[],bluetooth:true,save:'Downloads',login:true,direct:{known:false,on:false,joining:false},blue:{state:''},band:5,pband:5,can:'wifi,direct,blue',addrs:['192.168.1.5'],port:4747,token:'abc',code:'123456'};
const done=[{id:'a',dir:'mac',state:'done',label:'cache',count:412,size:379e6,moved:379e6,took:41},{id:'b',dir:'phone',state:'done',label:'Holiday video.mp4',count:1,size:1.2e9,moved:1.2e9,took:130},{id:'c',dir:'mac',text:'https://x',state:'done',label:'https://example.com/a-long-link-to-read',count:1,size:30,moved:30,took:0},{id:'d',dir:'phone',state:'failed',err:'The phone went away',label:'Notes.pdf',count:1,size:3e6,moved:1e6}];
const mv=(dir,f)=>[{id:'m',dir,state:'moving',label:dir==='mac'?'dec 4':'Film.mkv',count:dir==='mac'?24:1,size:2.1e9,moved:2.1e9*f,speed:31e6,took:0},...done];
const st={
 first:{ever:false,pname:''},near:{ever:false,near:[{ip:'1.2.3.4',name:'vivo V2151'},{ip:'1.2.3.5',name:'Pixel 9'}]},looking:{ever:true,items:done},here:{phone:true,ever:true,items:done,direct:{known:true}},
 direct:{phone:true,ever:true,items:done,direct:{known:true,on:true}},over:{phone:true,ever:true,items:done,direct:{known:true}},sending:{phone:true,ever:true,items:mv('phone',.42)},receiving:{phone:true,ever:true,items:mv('mac',.71),direct:{known:true,on:true}},
 landed:{phone:true,ever:true,items:[]},settings:{phone:true,ever:true,items:done},ask:{ever:false,asks:[{rid:'r',name:'vivo V2151',num:'42'}]},pair:{ever:false},text:{phone:true,ever:true,items:done},bt:{phone:true,ever:true,items:done},dl:{ever:true,direct:{known:true,err:'macOS keeps your phone’s network from Hop. Allow Hop in Location Services, or join by hand.',fix:'location',name:'DIRECT-Hp-V2151-ab12',pass:'x'}},
 away:{ever:true,direct:{known:true,wifi:true}},joining:{ever:true,direct:{known:true,joining:true}},allow:{ever:true,direct:{known:true,joining:true,asking:true}},absent:{ever:true,direct:{known:true,wifi:true,fix:'retry',err:'Your phone’s network did not show up. Open Hop on the phone, with its Wi-Fi switched on.'}}};
Object.assign(st,{autoblue:{phone:true,ever:true,items:done,via:'blue',direct:{known:true,wifi:true}},noblue:{ever:true,items:done,bluetooth:false},ways:{phone:true,ever:true,items:done,picking:true},slow:{phone:true,ever:true,items:done,band:2,pband:2},todirect:{phone:true,ever:true,items:done,way:'direct',via:'wifi',direct:{known:true,wifi:true}},blue:{phone:true,ever:true,items:done,way:'blue',via:'blue',direct:{known:true,wifi:true}},
 bluelook:{ever:true,items:done,way:'blue',blue:{state:'look'}},bluelong:{ever:true,items:done,way:'blue',blue:{state:'look',long:true}},blueoff:{ever:true,items:done,way:'blue',blue:{state:'look',err:'Bluetooth is off on this Mac. Turn it on to use it.',fix:'bluetooth'}},blueask:{ever:true,way:'blue',blue:{state:'ask'}},bluemove:{phone:true,ever:true,way:'blue',via:'blue',items:mv('phone',.1).map((i,n)=>n?i:{...i,size:3e8,moved:3e7,speed:9e4,label:'Lecture.mp4'})}});
for(const [n,o] of Object.entries(st)){if(only.length&&!only.includes(n))continue;
 await p.evaluate(([base,o,n,done])=>{es.close();document.querySelectorAll('dialog[open]').forEach(d=>d.close());showCode=false;asking='';hover(false);ever=!!o.ever;S={...base,...o};S.direct={...base.direct,...o.direct};S.blue={...base.blue,...o.blue};S.via=o.via||(S.phone?S.direct.on?'direct':'wifi':'');S.way=o.way||'auto';if(S.direct.joining||S.direct.err)S.way='direct';landed=null;picking=!!o.picking;draw();
  if(n==='over')hover(true);if(n==='landed'){S.items=[{...done[0],state:'moving',moved:1e8,speed:9e6}];draw();S.items=[done[0]];draw()}
  if(n==='settings')hop('settings');if(n==='pair')$('#me').click();if(n==='text')hop('text');if(n==='bt')hop('bluetooth');if(n==='dl')byHand()},[base,o,n,done]);
 await sleep(n==='landed'?620:1500);await p.screenshot({path:`s/${scheme}-${n}.png`});}
hop.kill();await b.close()})()
