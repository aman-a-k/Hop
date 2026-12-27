/* What the page shows. It has four uses: a guest who scanned a code (/send#secret), anyone who shows a code (/send),
   the same inside the phone app (HopPhone is there), and a guest on the Mac's own Wi-Fi without internet (/guest). */
'use strict';
const $ = s => document.querySelector(s), show = (e, y) => { e.hidden = !y; };
const phone = window.HopPhone, local = location.pathname === '/guest', secret = location.hash.slice(1), scanned = !local && !phone && /^[\w-]{22}$/.test(secret);
const ua = navigator.userAgent, ios = /iPhone|iPad|iPod/.test(ua) || /Mac/.test(ua) && navigator.maxTouchPoints > 1, android = /Android/.test(ua), touch = ios || android;
const SHAPES = {
  phone: 'M8.500 3h7A1.500 1.500 0 0 1 17 4.500v15a1.500 1.500 0 0 1-1.500 1.500h-7A1.500 1.500 0 0 1 7 19.500v-15A1.500 1.500 0 0 1 8.500 3zM11 18.300h2',
  mac: 'M6 5.500h12A1.500 1.500 0 0 1 19.500 7v8.500h-15V7A1.500 1.500 0 0 1 6 5.500zM2.500 18.500h19', tick: 'M6 12.500l4 4 8-9',
  up: 'M12 18V6M7 11l5-5 5 5', down: 'M12 6v12M7 13l5 5 5-5',
};
const size = n => { let u = 0; while (n >= 1000 && u < 4) { n /= 1000; u++; } return (u < 2 || n >= 100 ? Math.round(n) : n.toFixed(1)) + ' ' + ['B', 'KB', 'MB', 'GB', 'TB'][u]; };
const left = s => !isFinite(s) || s > 86400 ? '' : s < 60 ? Math.ceil(s) + ' s left' : s < 3600 ? Math.ceil(s / 60) + ' min left' : Math.floor(s / 3600) + ' h ' + Math.ceil(s % 3600 / 60) + ' min left';
const took = s => s < 1 ? 'under a second' : s < 60 ? Math.round(s) + ' s' : Math.floor(s / 60) + ' min ' + Math.round(s % 60) + ' s';
const label = x => { const a = x.files[0], top = a && a.rel.includes('/') && a.rel.split('/')[0]; return !a ? 'Files' : top && x.files.every(f => f.rel.startsWith(top + '/')) ? top : x.files.length > 1 ? `${a.name} and ${x.files.length - 1} more` : a.name; };
let toastTimer; const toast = t => { $('#toast').textContent = t; show($('#toast'), true); clearTimeout(toastTimer); toastTimer = setTimeout(() => show($('#toast'), false), 5000); };

async function myName() {
  if (phone) return phone.name();
  if (ios) return /iPhone|iPod/.test(ua) ? 'iPhone' : 'iPad';
  try { const m = (await navigator.userAgentData.getHighEntropyValues(['model'])).model; if (m) return m; } catch { /* only some browsers tell */ }
  return android ? 'Android phone' : /Windows/.test(ua) ? 'Windows PC' : /Mac/.test(ua) ? 'Mac' : /CrOS/.test(ua) ? 'Chromebook' : 'Computer';
}
const shapeOf = n => /phone|pad|android|pixel|galaxy|^(sm|v|cph|rmx|m)[-\d]/i.test(n) || !/mac|book|pc|computer/i.test(n) ? 'phone' : 'mac';

/* In the phone app, files go straight into Downloads. */
const phoneSink = async f => {
  const id = phone.open(f.name, f.rel, f.size); if (!id) throw Error(phone.why());
  return {
    write: async b => { const u = new Uint8Array(b); let s = ''; for (let i = 0; i < u.length; i += 8192) s += String.fromCharCode.apply(null, u.subarray(i, i + 8192)); if (!phone.write(id, btoa(s))) throw Error(phone.why()); },
    close: async () => { if (!phone.close(id)) throw Error(phone.why()); return true; }, drop: async () => phone.drop(id),
  };
};

let host = null, me = null, pick = null, code = false, landed = null;
const friends = () => host ? [...host.friends.values()] : me ? [me] : [];
const seen = new Set();

function start(name) {
  const sinks = phone ? phoneSink : Peer.pageSink;
  if (local) { me = Peer.near(name); }
  else if (scanned) me = Peer.guest(secret, name, sinks);
  else {
    let s = ''; try { s = sessionStorage.hop; } catch { /* storage is off */ }
    if (!/^[\w-]{22}$/.test(s || '') || phone) s = Peer.secret();
    try { sessionStorage.hop = s; } catch { /* storage is off */ }
    host = new Peer.Host(s, name, sinks); host.addEventListener('change', draw); code = true;
    const q = qrcode(0, 'M');
    host.url = location.origin + '/send#' + s; q.addData(host.url); q.make(); $('#qr').innerHTML = q.createSvgTag({ cellSize: 4, margin: 0, scalable: true });
    $('#share').textContent = phone || navigator.share && touch ? 'Share link' : 'Copy link';
  }
  me?.addEventListener('change', draw); draw();
}

/* A few numbers per transfer, for a steady speed. */
const pace = new WeakMap();
function speed(x) {
  const now = Date.now(); let p = pace.get(x); if (!p) pace.set(x, p = { t: now, n: x.saved, v: 0 });
  if (now - p.t > 700) { const v = Math.max(0, x.saved - p.n) * 1000 / (now - p.t); p.v = p.v ? p.v * .6 + v * .4 : v; p.t = now; p.n = x.saved; }
  return p.v;
}
let queued = 0;
function draw() { queued ||= requestAnimationFrame(() => { queued = 0; paint(); }); if (document.hidden) { cancelAnimationFrame(queued); queued = 0; paint(); } }

function paint() {
  const fs = friends(), here = fs.filter(f => f.on), c = document.body.classList;
  for (const f of here) if (host && !seen.has(f)) { seen.add(f); pick = f; code = false; }
  if (!pick || !fs.includes(pick) || host && !pick.on && here.length && !pick.all.some(x => x.live)) pick = here[0] || pick || fs[0] || null;
  if (host && !here.length && !fs.some(f => f.all.some(x => x.live))) code = true;
  const f = pick, showing = !!host && code;
  show($('#code'), showing); show($('#with'), !showing && !!f);
  if (host) {
    const old = host.asleep;
    $('#ctitle').textContent = old ? 'This code is asleep' : 'Scan to send files here';
    $('#csub').textContent = old ? 'Nobody came for a while, so Hop stopped waiting.' : host.trouble ? 'No internet. The two devices need it to find each other. Hop keeps trying.' : 'Point the other phone’s camera at this code. It works on any phone, with nothing to install. For a computer, send it the link.';
    $('#qr').classList.toggle('old', old || !!host.trouble); show($('#back'), here.length > 0); show($('#cnote'), !old);
    if (old) $('#share').textContent = 'Wake it up';
  }
  if (!showing && f) {
    const live = f.all.filter(x => x.state === 'moving' && x.size), dir = live.some(x => x.dir === 'in') ? 'in' : 'out', set = live.filter(x => x.dir === dir);
    const all = set.reduce((a, x) => a + x.size, 0), n = set.reduce((a, x) => a + x.saved, 0), v = set.reduce((a, x) => a + speed(x), 0), busy = set.length > 0 && f.on;
    const last = f.all.filter(x => x.state === 'done').sort((a, b) => b.began + b.took * 1000 - a.began - a.took * 1000)[0], fresh = !busy && last && Date.now() - last.began - last.took * 1000 < 5000;
    if (fresh && landed !== last) { landed = last; setTimeout(draw, 5100); }
    c.toggle('busy', busy); c.toggle('done', !!fresh); c.toggle('off', !f.on); c.toggle('wait', !f.on && f.trouble !== 'closed');
    $('#orb').style.setProperty('--part', busy ? n / all : fresh ? 1 : 0);
    $('#shape').setAttribute('d', SHAPES[fresh ? 'tick' : shapeOf(f.name)]);
    const them = f.name || 'the other device', closed = f.trouble === 'closed';
    $('#title').textContent = busy ? Math.floor(n / all * 100) + '%' : fresh ? (last.dir === 'out' ? 'Sent' : 'Received') : f.on ? (host ? them + ' is here' : 'Send to ' + them) : closed ? 'This code is closed' : f.known ? 'Reconnecting to ' + them : 'Connecting';
    if (f.on) f.known = true;
    $('#sub').textContent = busy ? [`${size(n)} of ${size(all)}`, v > 1000 ? size(v) + '/s' : '', v > 1000 ? left((all - n) / v) : ''].filter(Boolean).join(', ')
      : fresh ? `${label(last)}, ${size(last.size)} in ${took(last.took)}`
      : f.on ? (local ? 'The files go straight to it over this Wi-Fi.' : 'The files go straight to it, encrypted. No server keeps them.')
      : closed ? 'Ask the other person to open their code again, then scan it.'
      : f.trouble === 'offline' ? (local ? 'The Mac is out of reach. Check that you are still on the same Wi-Fi.' : 'No internet right now. Hop keeps trying.')
      : f.trouble === 'nobody' ? 'The other device is not answering. Hop has to stay open there.'
      : f.trouble === 'blocked' ? 'These two networks do not let devices connect directly. Join the same Wi-Fi on both, and it goes on by itself.'
      : f.known ? 'Keep both pages open. It goes on where it stopped.' : 'This takes a few seconds.';
    for (const b of [$('#files'), $('#photos')]) b.disabled = !f.on && !f.known; show($('#picks'), !closed); show($('#photos'), touch || !!phone);
    show($('#retry'), closed && !local); show($('#more'), !!host);
  }
  show($('#who'), !!host && here.length > 1);
  if (here.length > 1) $('#who').replaceChildren(...here.map(f => { const b = document.createElement('button'); b.textContent = f.name; b.setAttribute('aria-pressed', f === pick); b.onclick = () => { pick = f; draw(); }; return b; }));

  const xs = fs.flatMap(f => f.all.map(x => [f, x])).filter(([, x]) => x.known).sort((a, b) => b[1].began - a[1].began);
  show($('#moves'), xs.length > 0); rows(xs);
  const got = xs.flatMap(([, x]) => x.dir === 'in' ? x.files.filter(y => y.done && y.result instanceof File) : []); show($('#all'), got.length > 1); $('#all').onclick = () => save(got.map(y => y.result));
  const cta = !phone && (scanned || local); show($('#app'), cta && f && (f.on || f.trouble === 'closed'));
  if (cta) {
    $('#atitle').textContent = android ? 'Install Hop on this phone' : ios ? 'On iPhone, Hop works right here' : 'Hop for Mac and Android';
    $('#atext').textContent = android ? 'It finds devices nearby by itself, keeps going with the screen off, and needs no internet.' : ios ? 'There is no iPhone app. You can show a code of your own, so others can send to you.' : 'With the app, your own devices find each other without a code.';
    const a = $('#alink'); a.textContent = android ? 'Install Hop' : ios ? 'Show my code' : 'Get Hop'; if (ios) a.href = '/send?mine'; if (local) { a.href = '/Hop.apk'; show($('#app'), android && f.on); }
  }
  awake(xs.some(([, x]) => x.live));
}
const drawn = new Map();
function rows(xs) {
  const ul = $('#list'), keep = new Set();
  xs.forEach(([f, x], at) => {
    keep.add(x); let r = drawn.get(x);
    if (!r) { const li = document.createElement('li'); li.className = x.dir; li.innerHTML = `<i><svg viewBox="0 0 24 24" aria-hidden="true"><path d="${SHAPES[x.dir === 'in' ? 'down' : 'up']}"/></svg></i><b></b><small></small><button></button><progress max="1"></progress>`; drawn.set(x, r = { li, b: li.children[1], s: li.children[2], act: li.children[3], p: li.children[4] }); }
    r.b.textContent = label(x); r.li.classList.toggle('bad', x.state === 'stopped'); show(r.p, x.live); r.p.value = x.size ? x.saved / x.size : 0; r.p.setAttribute('aria-label', label(x));
    const got = x.dir === 'in' ? x.files.filter(y => y.done && y.result instanceof File).map(y => y.result) : [];
    r.s.textContent = x.state === 'done' ? `${x.dir === 'out' ? 'Sent to' : 'From'} ${f.name || 'the other device'}, ${size(x.size)}${phone && x.dir === 'in' ? '. In Downloads, in the Hop folder' : ''}` : x.state === 'stopped' ? x.why : !f.on ? `Paused at ${size(x.saved)} of ${size(x.size)}` : x.state === 'waiting' ? `${size(x.size)}, waiting` : `${size(x.saved)} of ${size(x.size)}`;
    const act = x.live ? 'Cancel' : got.length ? got.length > 1 ? 'Save all' : 'Save' : ''; show(r.act, !!act); r.act.textContent = act; r.act.onclick = () => x.live ? f.cancel(x) : save(got);
    if (ul.children[at] !== r.li) ul.insertBefore(r.li, ul.children[at] || null);
  });
  for (const [x, r] of drawn) if (!keep.has(x)) { r.li.remove(); drawn.delete(x); }
}

/* On an iPhone the share sheet can put photos into Photos. Elsewhere files go to Downloads. */
async function save(fs) {
  if (ios && navigator.canShare?.({ files: fs })) { try { await navigator.share({ files: fs }); } catch (e) { if (e.name !== 'AbortError') toast('Could not save that. Try one file at a time.'); } return; }
  for (const f of fs) { const a = document.createElement('a'); a.href = URL.createObjectURL(f); a.download = f.name; document.body.append(a); a.click(); a.remove(); setTimeout(() => URL.revokeObjectURL(a.href), 600e3); await new Promise(r => setTimeout(r, 250)); }
}
function send(fs) { fs = [...fs]; if (!fs.length) return; if (!pick) return toast('Nobody is connected yet. Let someone scan the code first.'); if (pick.trouble === 'closed') return toast('This code is closed.'); code = false; pick.send(fs); draw(); }
let lock = null, asking = false;
async function awake(y) { phone?.busy(y); if (!navigator.wakeLock || asking || y === !!lock) return; asking = true; try { if (y) { lock = await navigator.wakeLock.request('screen'); lock.onrelease = () => { lock = null; }; } else { await lock.release(); lock = null; } } catch { /* the phone saves power */ } asking = false; }

$('#files').onclick = () => $('#pick').click(); $('#photos').onclick = () => $('#pickp').click();
for (const i of [$('#pick'), $('#pickp')]) i.onchange = () => { send(i.files); i.value = ''; };
$('#more').onclick = () => { code = true; draw(); }; $('#back').onclick = () => { code = false; draw(); }; $('#retry').onclick = () => { me.trouble = ''; me.start(); draw(); };
$('#share').onclick = async () => {
  if (host.asleep) { host.again(); $('#share').textContent = phone || navigator.share && touch ? 'Share link' : 'Copy link'; return; }
  if (phone) return phone.share(host.url);
  if (navigator.share && touch) { try { await navigator.share({ title: 'Send me files with Hop', url: host.url }); } catch { /* closed again */ } return; }
  try { await navigator.clipboard.writeText(host.url); toast('Link copied'); } catch { toast('Could not copy the link'); }
};
let depth = 0; const over = y => document.body.classList.toggle('over', y), hasFiles = e => [...(e.dataTransfer?.types || [])].includes('Files');
addEventListener('dragenter', e => { if (hasFiles(e)) { e.preventDefault(); depth++; over(true); } });
addEventListener('dragover', e => { if (hasFiles(e)) e.preventDefault(); });
addEventListener('dragleave', () => { if (--depth <= 0) { depth = 0; over(false); } });
addEventListener('drop', async e => {
  if (!hasFiles(e)) return; e.preventDefault(); depth = 0; over(false);
  const es = [...e.dataTransfer.items].map(i => [i.webkitGetAsEntry?.(), i.getAsFile()]), out = [];
  const walk = async (en, path) => { if (en.isFile) { const f = await new Promise((a, b) => en.file(a, b)); if (f.name !== '.DS_Store') { Object.defineProperty(f, 'webkitRelativePath', { value: path + f.name }); out.push(f); } return; } const rd = en.createReader(); for (;;) { const l = await new Promise((a, b) => rd.readEntries(a, b)); if (!l.length) break; for (const x of l) await walk(x, path + en.name + '/'); } };
  try { for (const [en, f] of es) if (en?.isDirectory) await walk(en, ''); else if (f) out.push(f); } catch { return toast('One of those could not be read.'); }
  send(out);
});
addEventListener('paste', e => { if (e.clipboardData?.files.length) send(e.clipboardData.files); });
addEventListener('beforeunload', e => { if (friends().some(f => f.all.some(x => x.live))) e.preventDefault(); });
addEventListener('pagehide', e => { if (!e.persisted) { host?.close(); me?.close(); } });
addEventListener('hashchange', () => location.reload());
document.addEventListener('visibilitychange', () => { if (!document.hidden) draw(); });
if (phone) { document.documentElement.classList.add('inapp'); show($('#get'), false); $('#home').removeAttribute('href'); window.hopLeave = () => host?.close(); }
if (local) { show($('#get'), false); $('#home').removeAttribute('href'); }
if (scanned) show($('#get'), false);
if (!local && !(window.RTCPeerConnection && crypto.subtle)) { show($('#code'), true); $('#ctitle').textContent = 'This browser is too old'; $('#csub').textContent = 'Open this page in an up-to-date Chrome, Safari, Edge or Firefox.'; for (const x of ['#qr', '#share', '#cnote']) show($(x), false); }
else myName().then(start);
