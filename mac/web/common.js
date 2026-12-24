const $ = s => document.querySelector(s);
const ICON = {
  phone:'<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 12h9M9.5 8l4 4-4 4"/><rect x="13" y="3" width="8" height="18" rx="2"/></svg>',
  text:'<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h9"/></svg>',
  mac:'<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 2.5v9M8.5 8l3.5 3.5L15.5 8"/><path d="M6 6H4v10h16V6h-2M2 20h20"/></svg>',
};
function size(n){let u=0;while(n>=1000&&u<4){n/=1000;u++}return (u<2||n>=100?Math.round(n):n.toFixed(1))+' '+['B','KB','MB','GB','TB'][u]}
function left(s){if(!isFinite(s)||s>86400)return '';s=Math.ceil(s);if(s<60)return s+' s left';const m=Math.ceil(s/60);return m<60?m+' min left':Math.floor(m/60)+' h '+m%60+' min left'}
function title(i){return i.zip?i.label:i.count>1?`${i.label} and ${i.count-1} more`:i.label}
function api(path,body,method='POST'){
  return fetch(path,{method,headers:{'X-Hop':'1'},body:body===undefined?undefined:JSON.stringify(body)});
}
let toastTimer;
function toast(t){const e=$('#toast');e.textContent=t;e.hidden=false;clearTimeout(toastTimer);toastTimer=setTimeout(()=>e.hidden=true,6000)}

const rows=new Map();
/* Keeps one element per transfer and only changes what is different, so progress stays smooth. */
function drawList(ul,items,info,actions){
  const seen=new Set();
  items.forEach((i,n)=>{
    seen.add(i.id);
    let r=rows.get(i.id);
    if(!r){
      const li=document.createElement('li');li.className='row';li.dataset.dir=i.dir;
      li.innerHTML='<div class="flood"></div><div class="mark"></div><div class="who"><div class="name"></div><div class="info"></div></div><div class="act"></div>';
      r={li,flood:li.children[0],mark:li.children[1],name:li.querySelector('.name'),info:li.querySelector('.info'),act:li.querySelector('.act'),key:'',pic:null};
      r.mark.innerHTML=ICON[i.text?'text':i.dir];
      rows.set(i.id,r);
    }
    const live=['offered','moving','paused'].includes(i.state);
    r.li.classList.toggle('live',live);
    r.flood.style.transform=`scaleX(${i.size?i.moved/i.size:0})`;
    const t=title(i);if(r.name.textContent!==t){r.name.textContent=t;r.name.title=t}
    const s=info(i);if(r.info.textContent!==s)r.info.textContent=s;
    if(i.pic&&!r.pic){r.pic=new Image();r.pic.alt='';r.pic.src=i.pic;r.pic.onload=()=>{r.mark.replaceChildren(r.pic);r.mark.classList.add('pic')}}
    const a=actions(i),key=a.map(x=>x[0]).join();
    if(key!==r.key){
      r.key=key;
      r.act.replaceChildren(...a.map(([label,fn])=>{const b=document.createElement('button');b.textContent=label;b.setAttribute('aria-label',label+' '+t);b.onclick=()=>fn(i);return b}));
    }
    if(ul.children[n]!==r.li)ul.insertBefore(r.li,ul.children[n]||null);
  });
  for(const [id,r] of rows)if(!seen.has(id)){r.li.remove();rows.delete(id)}
}
function moving(i){
  const p=[`${size(i.moved)} of ${size(i.size)}`];
  if(i.speed>1000){p.push(size(i.speed)+'/s');const l=left((i.size-i.moved)/i.speed);if(l)p.push(l)}
  return p.join(', ');
}

function took(s){return s<1?'under a second':s<60?Math.round(s)+' s':Math.floor(s/60)+' min '+Math.round(s%60)+' s'}

/* ---- the hop ---- */
function scene(el){
  el.innerHTML=`<svg class="scene none" viewBox="0 0 380 190" aria-hidden="true">
<g class="dev"><rect x="26" y="98" width="112" height="70" rx="9"/><path d="M8 182h148"/><rect x="292" y="84" width="60" height="100" rx="12"/><path d="M315 170h14"/></g>
<path class="way" d="M82 76C104 -14 300 -20 322 60"/><path class="gone" d="M82 76C104 -14 300 -20 322 60"/><circle class="ball" r="15"/></svg>`;
  const svg=el.firstChild,gone=svg.querySelector('.gone'),ball=svg.querySelector('.ball'),L=gone.getTotalLength();
  let at=0,to=0,dir='',raf=0;
  const still=matchMedia('(prefers-reduced-motion:reduce)');
  const paint=()=>{
    const p=gone.getPointAtLength(dir==='phone'?at*L:(1-at)*L);ball.setAttribute('cx',p.x);ball.setAttribute('cy',p.y);
    gone.style.strokeDasharray=`${at*L} ${L*2}`;gone.style.strokeDashoffset=dir==='phone'?0:-(1-at)*L;
  };
  const step=()=>{raf=0;const d=to-at;at=Math.abs(d)<.002||still.matches?to:at+d*.12;paint();if(at!==to)raf=requestAnimationFrame(step)};
  return (d,f)=>{ // d: 'phone', 'mac' or '' for nothing moving
    svg.classList.toggle('none',!d);if(!d){dir='';return}
    if(d!==dir||f<to-.05){dir=d;at=0}
    to=Math.min(1,f);if(!raf)raf=requestAnimationFrame(step);
  };
}
/* What the big panel shows: everything on the move, else the transfer that has just landed. */
let landed=null,primed=false;const was=new Map();
function headline(items){
  for(const i of items){
    if(i.state==='done'&&!i.text&&primed&&was.get(i.id)!=='done'&&!(landed&&landed.i.id===i.id)){landed={i,until:Date.now()+5000};setTimeout(()=>draw(),5100)}
    was.set(i.id,i.state);
  }
  primed=true;
  const act=items.filter(i=>i.state==='moving'&&i.size);
  if(act.length){
    const d=act[0].dir,set=act.filter(i=>i.dir===d),t=set.reduce((a,i)=>a+i.size,0),m=set.reduce((a,i)=>a+i.moved,0),v=set.reduce((a,i)=>a+i.speed,0);
    const l=v>1000?left((t-m)/v):'';
    return {dir:d,f:m/t,big:Math.floor(m/t*100)+'%',what:set.length>1?`${set.length} transfers`:title(set[0]),how:[v>1000?size(v)+'/s':'',l].filter(Boolean).join(', ')};
  }
  if(landed&&Date.now()<landed.until){const i=landed.i;return {dir:i.dir,f:1,big:'Landed',what:title(i),how:`${size(i.size)} in ${took(i.took||0)}`}}
  return null;
}

/* ---- small previews, drawn on the sending side ---- */
async function thumb(file){
  if(!file)return '';
  const stop=new Promise(r=>setTimeout(()=>r(''),1500));
  const make=async()=>{
    let src,w,h,url;
    try{
      if(/^image\//.test(file.type)&&file.size<6e7){src=await createImageBitmap(file);w=src.width;h=src.height}
      else if(/^video\//.test(file.type)){
        const v=document.createElement('video');v.muted=true;v.playsInline=true;v.preload='auto';v.src=url=URL.createObjectURL(file);
        await new Promise((a,b)=>{v.onloadeddata=a;v.onerror=b});
        v.currentTime=Math.min(1,(v.duration||0)/4);await new Promise(a=>{v.onseeked=a});
        src=v;w=v.videoWidth;h=v.videoHeight;
      }else return '';
      const c=document.createElement('canvas'),n=c.width=c.height=240,k=Math.max(n/w,n/h);
      c.getContext('2d').drawImage(src,(n-w*k)/2,(n-h*k)/2,w*k,h*k);
      return c.toDataURL('image/jpeg',.72);
    }catch{return ''}finally{if(url)URL.revokeObjectURL(url)}
  };
  return Promise.race([make(),stop]);
}
async function copyText(i){
  try{
    const t=await(await fetch('/api/text/'+i.id)).text();
    if(navigator.clipboard)await navigator.clipboard.writeText(t);
    else{const a=document.createElement('textarea');a.value=t;a.style.cssText='position:fixed;opacity:0';document.body.append(a);a.select();const ok=document.execCommand('copy');a.remove();if(!ok)throw 0}
    toast('Copied');
  }catch{toast('Could not copy. Try again.')}
}
function textActs(i){const a=[['Copy',copyText]];if(i.link)a.unshift(['Open link',i=>open(i.link,'_blank','noopener')]);return a}
function askText(){$('#text').showModal();$('#words').focus()}
async function sendWords(t){
  if(!t.trim())return;
  try{const r=await api('/api/text',{text:t});if(r.ok){$('#words').value='';toast('Text sent')}else toast(await r.text())}catch{toast('Could not send. Try again.')}
}
