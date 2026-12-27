// Many small files from the Mac window: every one has to arrive whole, one by one and many at once. node pack.js [files]
const {chromium}=require(process.env.PW||'playwright');const {spawn}=require('child_process');const fs=require('fs'),https=require('https'),crypto=require('crypto'),os=require('os');
const W=fs.mkdtempSync(os.tmpdir()+'/hop-pack'),N=+process.argv[2]||600,sleep=ms=>new Promise(r=>setTimeout(r,ms));
const agent=new https.Agent({rejectUnauthorized:false,keepAlive:true,maxSockets:3});
(async()=>{
 const hop=spawn(process.env.HOP||'/tmp/hoplinux',['-serve','-data',W+'/c','-save',W+'/i']);await sleep(800);const k=JSON.parse(fs.readFileSync(W+'/c/config.json'));
 const get=p=>new Promise((ok,no)=>https.get({agent,host:'127.0.0.1',port:k.port,path:p,headers:{'X-Hop':'1',Cookie:'hop_phone='+k.token}},r=>{const b=[];r.on('data',d=>b.push(d));r.on('end',()=>ok({code:r.statusCode,b:Buffer.concat(b)}));r.on('error',no)}).on('error',no));
 fs.mkdirSync(W+'/Trip');const sum=b=>crypto.createHash('sha256').update(b).digest('hex'),want={};
 for(let i=0;i<N;i++){const b=crypto.randomBytes(i===7?0:20000+i*50),n=`p${i}.jpg`;fs.writeFileSync(`${W}/Trip/${n}`,b);want[n]=sum(b)}
 const br=await chromium.launch(),pg=await br.newPage(),errs=[];pg.on('pageerror',e=>errs.push(''+e));
 await pg.goto(`http://127.0.0.1:${k.port}/open?k=${k.admin}`);await sleep(500);
 await (await pg.$('input[type=file]')).setInputFiles(Object.keys(want).map(n=>`${W}/Trip/${n}`));await sleep(1500);
 const state=()=>pg.evaluate(()=>S.items),it=(await state())[0];if(!it)throw Error('nothing offered '+errs);
 const j=JSON.parse((await get('/api/batch/'+it.id)).b),work=async(q,f)=>{const t=Date.now();await Promise.all([1,2,3].map(async()=>{for(let x;(x=q.shift())!==undefined;)await f(x)}));return Date.now()-t};
 const bad=[],one=await work(j.files.map((f,i)=>i),async i=>{const f=j.files[i],r=await get(`/get/${it.id}/${f.id}`);if(r.code!==200||sum(r.b)!==want[f.name])bad.push(f.name)});
 const packs=[];for(let i=0;i<N;i+=100)packs.push(j.files.slice(i,i+100).map((f,n)=>i+n));let seen=0;
 const many=await work(packs,async p=>{const r=await get(`/get/${it.id}/pack?files=${p}`);if(r.code!==200)return bad.push('status '+r.code);for(let at=0;at<r.b.length;seen++){const f=j.files[r.b.readUInt32BE(at)],n=r.b.readUInt32BE(at+4);if(sum(r.b.subarray(at+8,at+8+n))!==want[f.name])bad.push(f.name);at+=8+n}});
 const end=(await state())[0].state;console.log(`${N} files one by one ${one} ms, together ${many} ms, ${end}`);
 console.log(bad.length||errs.length||seen!==N||end!=='done'?'FAILED '+[seen,...bad.slice(0,5),...errs]:'PASSED');await br.close();hop.kill();fs.rmSync(W,{recursive:true});process.exit()
})();
