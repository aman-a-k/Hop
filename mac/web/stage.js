/* The light behind Hop's window: rings that spread from this Mac, a stream of light while files move, and a
   ripple when they land. It only draws while something is changing. */
function light(canvas){
  const gl=canvas.getContext('webgl',{alpha:true,premultipliedAlpha:true,antialias:false,powerPreference:'low-power'});
  const still=matchMedia('(prefers-reduced-motion:reduce)'),dark=matchMedia('(prefers-color-scheme:dark)');
  const now=()=>performance.now()/1000;
  /* where things are, in CSS pixels, and how strongly each effect shows. Every value eases towards its goal. */
  const is={look:0,near:0,flow:0,over:0,hue:0},to={...is};
  const at={me:[0,0],you:[0,0],r:64};let burst=-9,sent=0,raf=0,last=0,t=0,slow=0,scale=1;
  if(!gl)return {set(){},place(){},land(){},ok:false};
  const sh=(k,s)=>{const x=gl.createShader(k);gl.shaderSource(x,s);gl.compileShader(x);if(!gl.getShaderParameter(x,gl.COMPILE_STATUS))console.error(gl.getShaderInfoLog(x));return x};
  const p=gl.createProgram();gl.bindAttribLocation(p,0,'a');
  gl.attachShader(p,sh(gl.VERTEX_SHADER,'attribute vec2 a;void main(){gl_Position=vec4(a,0.,1.);}'));
  gl.attachShader(p,sh(gl.FRAGMENT_SHADER,`precision highp float;
uniform vec2 size,me,you;uniform float t,px,r,look,near,flow,over,hue,burst,dark,sent;
float line(float d,float w){return 1.-smoothstep(w,w+1.4,abs(d));}
float bell(float x,float w){return exp(-x*x/(w*w));}
void main(){
  vec2 q=vec2(gl_FragCoord.x,size.y-gl_FragCoord.y)/px;
  // The landing ripple bends everything it passes, like a drop falling into water.
  float by=distance(q,you),br=burst*760.,bf=exp(-burst*2.1)*step(0.,burst)*step(burst,2.6);
  float wave=bell(by-br,70.)*bf;
  q+=normalize(q-you+.001)*sin((by-br)*.05)*wave*26.;
  vec2 s=size/px;
  float d=distance(q,me),reach=distance(vec2(s.x*.5,0.),me)+80.;
  vec3 sky=mix(vec3(.04,.48,1.),vec3(0.,.70,.62),hue),deep=mix(vec3(.38,.30,1.),vec3(.10,.55,.95),hue),ice=mix(vec3(.35,.82,1.),vec3(.45,.95,.70),hue);
  float fade=1.-smoothstep(.25*reach,reach,d);
  // Rings around this Mac, and pulses that travel outwards while it looks for the phone.
  float gap=88.,ring=mod(d+gap*.5,gap)-gap*.5;
  float lines=line(ring,.35)*step(gap*.6,d);
  float puls=0.;for(int i=0;i<3;i++){float a=fract(t*.13+float(i)/3.);puls+=bell(d-a*reach,34.)*(1.-a)*smoothstep(0.,.08,a);}
  float a=lines*(.13+.10*near)*fade+puls*look*(.20+.55*lines);
  vec3 c=mix(sky,ice,clamp(d/reach,0.,1.))*a;
  // A quiet glow at this Mac and behind the phone.
  float g1=bell(d,230.)*(.16+.12*over+.10*flow),g2=bell(by,r*2.7)*(.20*near+.26*over+.20*flow);
  float sway=.5+.5*sin(t*.5+q.x*.006+q.y*.004);
  c+=mix(sky,deep,sway)*g1+mix(ice,sky,sway)*g2;a+=g1+g2;
  // Files on their way: beads of light on four strands that part around the words and meet again where they go.
  vec2 v=you-me;float L=length(v),u=clamp(dot(q-me,v)/(L*L),0.,1.);
  vec2 off=q-(me+v*u);float side=dot(off,vec2(-v.y,v.x)/L),way=mix(u,1.-u,hue);
  float body=smoothstep(.02,.16,u)*(1.-smoothstep(1.-(r+16.)/L,1.-(r-6.)/L,u));
  float bead=0.,trail=0.;
  for(int i=0;i<4;i++){
    float k=float(i),sgn=k<1.5?-1.:1.,wide=(mod(k,2.)<.5?min(190.,s.x*.21):min(150.,s.x*.165))+sin(t*.9+k*2.)*7.;
    float lane=sgn*wide*sin(u*3.1416),slope=sgn*wide*3.1416/L*cos(u*3.1416);
    float e=(side-lane)/sqrt(1.+slope*slope);
    float ph=fract(way*1.6-sent*(.8+k*.11)-k*.27);
    // A bright round head with a tail that thins out behind it.
    float head=smoothstep(1.,.96,ph)*pow(ph,16.);
    bead+=bell(e,1.4+3.2*head)*head*1.7;trail+=bell(e,1.5)*(.16+.75*pow(ph,3.)*smoothstep(1.,.97,ph));
  }
  float s1=(bead+trail*.75)*body*flow;
  c+=mix(sky,ice,clamp(bead+.25,0.,1.))*s1+vec3(1.)*bead*body*flow*.5*(.3+.7*dark);a+=s1;
  // The ripple's edge splits into colours.
  vec3 rim=vec3(bell(by-br-16.,26.),bell(by-br,26.),bell(by-br+16.,26.))*bf;
  c+=rim*mix(.55,.8,dark)+ice*wave*.30;a+=max(rim.r,max(rim.g,rim.b))*.5+wave*.30;
  float k=mix(.82,1.,dark);a=clamp(a*k,0.,.94);
  gl_FragColor=vec4(min(c*k,vec3(a)),a);
}`));
  gl.linkProgram(p);gl.useProgram(p);
  gl.bindBuffer(gl.ARRAY_BUFFER,gl.createBuffer());gl.bufferData(gl.ARRAY_BUFFER,new Float32Array([-1,-1,3,-1,-1,3]),gl.STATIC_DRAW);
  gl.enableVertexAttribArray(0);gl.vertexAttribPointer(0,2,gl.FLOAT,false,0,0);
  const U={};for(const n of ['size','me','you','t','px','r','look','near','flow','over','hue','burst','dark','sent'])U[n]=gl.getUniformLocation(p,n);
  function size(){
    const px=Math.min(devicePixelRatio||1,1.5)*scale,w=Math.round(canvas.clientWidth*px),h=Math.round(canvas.clientHeight*px);
    if(canvas.width!==w||canvas.height!==h){canvas.width=w;canvas.height=h;gl.viewport(0,0,w,h)}
    return px;
  }
  function frame(){
    raf=0;const n=now(),dt=Math.min(.05,n-last);
    // On a slow computer draw fewer dots rather than fewer frames.
    if(n-last>.045&&++slow>20&&scale>.5){scale*=.75;slow=0}
    last=n;if(!still.matches)t+=dt;
    let busy=false;
    for(const k in is){const d=to[k]-is[k];is[k]=still.matches||Math.abs(d)<.004?to[k]:is[k]+d*Math.min(1,dt*6);if(is[k]!==to[k])busy=true}
    sent+=dt*(.55+.6*is.flow);
    const px=size();
    gl.uniform2f(U.size,canvas.width,canvas.height);gl.uniform2fv(U.me,at.me);gl.uniform2fv(U.you,at.you);
    gl.uniform1f(U.t,t%3600);gl.uniform1f(U.px,px);gl.uniform1f(U.r,at.r);gl.uniform1f(U.sent,sent);gl.uniform1f(U.dark,dark.matches?1:0);
    for(const k in is)gl.uniform1f(U[k],is[k]);
    const b=n-burst;gl.uniform1f(U.burst,still.matches||b>2.6?-1:b);
    gl.drawArrays(gl.TRIANGLES,0,3);
    if(!still.matches&&(busy||is.look>0||is.flow>0||is.over>0||b<2.6)||still.matches&&busy)ask();
  }
  function ask(){if(!raf&&!document.hidden){if(now()-last>.2)last=now()-.016;raf=requestAnimationFrame(frame)}}
  for(const e of ['resize','focus'])addEventListener(e,ask);
  document.addEventListener('visibilitychange',ask);dark.addEventListener('change',ask);
  return {ok:true,
    set(v){let d=false;for(const k in v)if(to[k]!==v[k]){to[k]=v[k];d=true}if(d)ask()},
    place(me,you,r){if(me[0]!==at.me[0]||me[1]!==at.me[1]||you[0]!==at.you[0]||you[1]!==at.you[1]||r!==at.r){at.me=me;at.you=you;at.r=r;ask()}},
    land(){burst=now();ask()}};
}

/* Small file cards that fly into the phone when dropped, or out of it when they arrive. */
function fly(from,goal,pics){
  if(matchMedia('(prefers-reduced-motion:reduce)').matches)return;
  pics.slice(0,6).forEach((p,i)=>{
    const c=document.createElement('div');c.className='card';
    if(p){const m=new Image();m.src=p;m.alt='';c.append(m)}
    document.body.append(c);
    const a=(i-(Math.min(pics.length,6)-1)/2)*9,x0=from[0]+a*2.4,y0=from[1],x1=goal[0],y1=goal[1],mx=(x0+x1)/2+a*5,my=Math.min(y0,y1)-70;
    const at=(x,y,r,s,o)=>({transform:`translate(${x}px,${y}px) translate(-50%,-50%) rotate(${r}deg) scale(${s})`,opacity:o});
    const f=[];for(let n=0;n<=20;n++){const u=n/20,e=u*u*(3-2*u),k=1-e;f.push(at(k*k*x0+2*k*e*mx+e*e*x1,k*k*y0+2*k*e*my+e*e*y1,a*k,u<.15?.6+u*3:1.05-.85*e*e,u>.92?(1-u)/.08:1))}
    c.animate(f,{duration:760,delay:i*55,fill:'both',easing:'linear'}).onfinish=()=>c.remove();
  });
}
