/* How two devices find each other through the QR code, and move files over a direct, encrypted link.
   The same steps are in Go for the Mac app (mac/guest.go).

   The code holds a secret. One side waits (Host), the other scans and comes in (Guest). They leave each other
   one locked note each in /api/box, and from then on they talk directly.

   On the link, text messages are JSON and everything else is a piece of the file that was announced last:
     hi    {name}                       who is there
     files {id, files, more}            a list of files that is about to come, in parts when it is long
     go    {id, i, at}                  the other side is ready, from this file and byte on
     file  {id, i, at}                  the pieces that follow belong to this file
     got   {id, n}                      so many bytes are saved
     done  {id}                         everything is saved
     stop  {id, why}                    either side ends it
     bye   {}                           the page is closing                                                      */
'use strict';
const Peer = (() => {
  const PIECE = 60 * 1024, BLOCK = 2 << 20, AHEAD = 8 << 20, FULL = 4 << 20;
  const ICE = [{ urls: ['stun:stun.l.google.com:19302', 'stun:stun.cloudflare.com:3478'] }];
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('');
  const b64 = b => { let s = ''; for (const x of new Uint8Array(b)) s += String.fromCharCode(x); return btoa(s).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', ''); };
  const un64 = s => Uint8Array.from(atob(s.replaceAll('-', '+').replaceAll('_', '/')), c => c.charCodeAt(0));
  const random = n => crypto.getRandomValues(new Uint8Array(n));
  const sha = s => crypto.subtle.digest('SHA-256', new TextEncoder().encode(s));

  /* ---- locked notes ---- */
  class Box {
    constructor(secret) { this.secret = secret; this.key = sha('hop key ' + secret).then(k => crypto.subtle.importKey('raw', k, 'AES-GCM', false, ['encrypt', 'decrypt'])); }
    async place(name) { return '/api/box?id=' + hex(await sha(`hop box ${this.secret} ${name}`)).slice(0, 32); }
    async put(name, v) {
      const iv = random(12), body = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, await this.key, new TextEncoder().encode(JSON.stringify(v)));
      const all = new Uint8Array(12 + body.byteLength); all.set(iv); all.set(new Uint8Array(body), 12);
      const r = await fetch(await this.place(name), { method: 'POST', body: b64(all) });
      if (!r.ok) throw Error('box ' + r.status);
    }
    async get(name) {
      const r = await fetch(await this.place(name), { cache: 'no-store' });
      if (r.status === 204) return null;
      if (!r.ok) throw Error('box ' + r.status);
      const b = un64(await r.text());
      try { return JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: b.slice(0, 12) }, await this.key, b.slice(12)))); }
      catch { return null; } // not from someone who has the code
    }
  }

  /* A description of this side with all its addresses in it, so one note is enough. */
  async function whole(pc, desc) {
    await pc.setLocalDescription(desc);
    await new Promise(r => {
      if (pc.iceGatheringState === 'complete') return r();
      pc.addEventListener('icegatheringstatechange', () => pc.iceGatheringState === 'complete' && r());
      setTimeout(r, 2500);
    });
    return pc.localDescription.sdp;
  }

  /* Runs `then` when a connection has ended. One that has gone quiet gets seven seconds to come back. */
  function ended(pc, then) {
    let t; pc.addEventListener('connectionstatechange', () => {
      clearTimeout(t);
      if (pc.connectionState === 'failed' || pc.connectionState === 'closed') then();
      else if (pc.connectionState === 'disconnected') t = setTimeout(then, 7000);
    });
  }

  /* ---- one device on the other side. It outlives a lost link: a new one picks up where the last one stopped. ---- */
  class Friend extends EventTarget {
    constructor(sinks, name = '') { super(); this.sinks = sinks; this.name = name; this.on = false; this.out = []; this.in = new Map(); this.busy = false; }
    tell() { this.dispatchEvent(new Event('change')); }
    get all() { return [...this.out, ...this.in.values()]; }
    say(m) { if (this.dc?.readyState === 'open') this.dc.send(JSON.stringify(m)); }

    use(dc, mine) {
      const old = this.dc; this.dc = dc; dc.binaryType = 'arraybuffer'; dc.bufferedAmountLowThreshold = FULL / 4;
      if (old) old.onclose = old.onmessage = null;
      this.now = null; this.line = Promise.resolve();
      const up = () => {
        this.on = true; this.say({ t: 'hi', name: mine });
        for (const o of this.out) if (o.state === 'moving') { o.state = 'waiting'; o.at = null; }
        this.tell(); this.next();
      };
      dc.onmessage = e => { this.line = this.line.then(() => dc === this.dc && this.hear(e.data)).catch(x => console.warn(x)); };
      dc.onclose = () => this.cut();
      if (dc.readyState === 'open') up(); else dc.onopen = up;
    }
    cut() {
      if (!this.on) return;
      this.on = false; this.wake?.(); this.tell(); this.dispatchEvent(new Event('lost'));
    }

    async hear(d) {
      if (typeof d !== 'string') return this.piece(d);
      const m = JSON.parse(d), o = this.out.find(x => x.id === m.id), n = this.in.get(m.id);
      switch (m.t) {
        case 'hi': this.name = String(m.name || '').slice(0, 60) || this.name; break;
        case 'bye': this.left = true; this.cut(); break;
        case 'files': await this.announced(m, n); break;
        case 'file': if (n?.state === 'moving') await this.begin(n, m.i, m.at); break;
        case 'go': if (o) { o.at = [m.i, m.at]; o.saved = o.sent = o.before(m.i) + m.at; o.go?.(); } break;
        case 'got': if (o) { o.saved = m.n; this.wake?.(); } break;
        case 'done': if (o) { o.state = 'done'; o.saved = o.size; o.took = (Date.now() - o.began) / 1000; o.go?.(); this.wake?.(); } break;
        case 'stop': {
          const x = o || n;
          if (x && x.live) { x.state = 'stopped'; x.why = String(m.why || '').slice(0, 200) || 'Cancelled on the other device'; x.go?.(); this.wake?.(); if (n) await this.clean(n); }
        }
      }
      this.tell();
    }

    /* -- what comes in -- */
    async announced(m, n) {
      if (!n) {
        if (typeof m.id !== 'string' || m.id.length > 40) return;
        n = new Transfer(m.id, 'in', []); this.in.set(m.id, n);
      }
      if (!n.known) {
        for (const f of m.files) {
          if (n.files.length >= 20000) break;
          n.files.push({ name: tidy(f.name), rel: String(f.rel || ''), size: Math.max(0, Number(f.size) || 0), mtime: Number(f.mtime) || 0, got: 0 });
        }
        if (m.more) return;
        n.known = true; n.sum();
      } else if (m.more) return;
      if (n.state === 'done') return this.say({ t: 'done', id: n.id });
      if (n.state === 'stopped') return this.say({ t: 'stop', id: n.id, why: n.why });
      const i = n.files.findIndex(f => !f.done);
      this.say({ t: 'go', id: n.id, i, at: n.files[i].got });
    }
    async begin(n, i, at) {
      const f = n.files[i];
      if (!f || f.done || at !== f.got) return this.end(n, 'The two devices lost count. Send it again.');
      this.now = [n, f];
      try { f.sink ??= await this.sinks(f); if (!f.size) await this.finish(n, f); }
      catch (e) { await this.end(n, room(e)); }
    }
    async piece(b) {
      if (!this.now) return;
      const [n, f] = this.now;
      if (n.state !== 'moving' || f.done) return;
      const size = b.byteLength; // the sink may take the buffer away
      if (f.got + size > f.size) return this.end(n, 'The file is longer than announced');
      try {
        await f.sink.write(b); f.got += size; n.saved += size;
        if (f.got === f.size) await this.finish(n, f);
        else if (n.saved - n.told >= 1 << 20) { n.told = n.saved; this.say({ t: 'got', id: n.id, n: n.saved }); }
      } catch (e) { await this.end(n, room(e)); }
      this.soon();
    }
    async finish(n, f) {
      f.result = await f.sink.close(); f.done = true; f.sink = null; n.told = n.saved;
      this.say({ t: 'got', id: n.id, n: n.saved });
      if (n.files.every(x => x.done)) {
        n.state = 'done'; n.took = (Date.now() - n.began) / 1000; this.say({ t: 'done', id: n.id });
        this.dispatchEvent(new CustomEvent('landed', { detail: n }));
      }
      this.tell();
    }
    soon() { this.timer ??= setTimeout(() => { this.timer = null; this.tell(); }, 100); }
    async end(n, why) { if (!n.live) return; n.state = 'stopped'; n.why = why; this.say({ t: 'stop', id: n.id, why }); await this.clean(n); this.tell(); }
    async clean(n) { for (const f of n.files) if (f.sink) { const s = f.sink; f.sink = null; try { await s.drop(); } catch { /* gone already */ } } }

    cancel(x) {
      if (!x.live) return;
      x.state = 'stopped'; x.why = 'Cancelled'; this.say({ t: 'stop', id: x.id, why: 'Cancelled on the other device' });
      x.go?.(); this.wake?.(); if (x.dir === 'in') this.line = (this.line || Promise.resolve()).then(() => this.clean(x));
      this.tell();
    }

    /* -- what goes out -- */
    send(files) {
      const o = new Transfer(hex(random(8)), 'out', files.map(f => ({ file: f, name: f.name, rel: f.webkitRelativePath || '', size: f.size, mtime: f.lastModified })));
      o.known = true; o.sum(); o.state = 'waiting'; this.out.push(o); this.tell(); this.next(); return o;
    }
    async next() {
      if (this.busy || !this.on) return;
      const o = this.out.find(x => x.state === 'waiting'); if (!o) return;
      this.busy = true; o.state = 'moving'; o.at = null;
      try { await this.push(o, this.dc); }
      catch (e) {
        if (e === LOST) { if (o.live) o.state = 'waiting'; }
        else if (o.live) { o.state = 'stopped'; o.why = e.name === 'NotReadableError' || e.name === 'NotFoundError' ? 'A file was moved or changed. Send it again.' : 'That did not work. Send it again.'; this.say({ t: 'stop', id: o.id, why: 'The other device could not read a file' }); console.warn(e); }
      }
      this.busy = false; this.tell(); this.next();
    }
    async push(o, dc) {
      const lost = () => { if (this.dc !== dc || dc.readyState !== 'open' || !this.on) throw LOST; };
      const pause = until => new Promise(r => { if (until() || !o.live || !this.on || dc !== this.dc) return r(); const t = setInterval(() => (until() || !this.on || dc !== this.dc) && w(), 1000), w = () => { if (until() || !o.live || !this.on || dc !== this.dc) { clearInterval(t); this.wake = null; dc.onbufferedamountlow = null; r(); } }; this.wake = o.go = dc.onbufferedamountlow = w; });
      for (let i = 0; i < o.files.length; i += 100) {
        this.say({ t: 'files', id: o.id, more: i + 100 < o.files.length, files: o.files.slice(i, i + 100).map(({ name, rel, size, mtime }) => ({ name, rel, size, mtime })) });
      }
      await pause(() => o.at); lost(); if (!o.live) return;
      let [i, at] = o.at;
      for (; i < o.files.length; i++, at = 0) {
        const f = o.files[i]; this.say({ t: 'file', id: o.id, i, at });
        while (at < f.size) {
          const b = await f.file.slice(at, Math.min(f.size, at + BLOCK)).arrayBuffer();
          if (!b.byteLength) throw new DOMException('', 'NotReadableError');
          for (let p = 0; p < b.byteLength; p += PIECE) {
            if (o.sent - o.saved > AHEAD || dc.bufferedAmount > FULL) await pause(() => o.sent - o.saved <= AHEAD && dc.bufferedAmount <= FULL);
            lost(); if (!o.live) return;
            const x = new Uint8Array(b, p, Math.min(PIECE, b.byteLength - p)); dc.send(x); o.sent += x.length;
          }
          at += b.byteLength; this.soon();
        }
      }
      await pause(() => o.state === 'done'); if (o.live) lost();
    }
  }
  const LOST = Symbol('lost');

  class Transfer {
    constructor(id, dir, files) { Object.assign(this, { id, dir, files, state: 'moving', saved: 0, sent: 0, told: 0, size: 0, began: Date.now(), why: '' }); }
    sum() { this.size = this.files.reduce((a, f) => a + f.size, 0); }
    before(i) { let n = 0; for (let k = 0; k < i; k++) n += this.files[k].size; return n; }
    get live() { return this.state === 'moving' || this.state === 'waiting'; }
  }
  const tidy = s => String(s || '').replace(/[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069\/\\:]/g, ' ').trim().replace(/^\.+/, '').slice(0, 200) || 'file';
  const room = e => e && e.name === 'QuotaExceededError' ? 'There is not enough free space here' : 'It could not be saved: ' + (e && e.message || 'unknown reason');

  /* ---- coming in with the code ---- */
  function guest(secret, name, sinks) {
    const f = new Friend(sinks), box = new Box(secret), g = hex(random(8)); let n = 0, over = false;
    const run = async () => {
      for (let quick = 0; !over; quick++) {
        f.trouble = ''; f.tell();
        const pc = new RTCPeerConnection({ iceServers: ICE }); let ok = false;
        try {
          const dc = pc.createDataChannel('hop'); const mine = ++n;
          const opened = new Promise(r => { dc.addEventListener('open', () => r(true)); pc.addEventListener('connectionstatechange', () => ['failed', 'closed'].includes(pc.connectionState) && r(false)); });
          const sdp = await whole(pc, await pc.createOffer()); let answer = null;
          for (let k = 0; !answer && !over && k < 40; k++) {
            if (k % 5 === 0) await box.put('offer', { g, n: mine, k, name, sdp }); // again, as another guest may have replaced it
            await sleep(k < 10 ? 700 : 1500); answer = await box.get(`answer ${g} ${mine}`);
          }
          if (over) return;
          if (!answer) throw 'nobody';
          if (answer.no) { f.trouble = 'closed'; f.tell(); return; }
          await pc.setRemoteDescription({ type: 'answer', sdp: answer.sdp });
          f.name = answer.name || f.name; f.tell();
          ok = await Promise.race([opened, sleep(20000).then(() => false)]);
          if (!ok) throw 'blocked';
          quick = 0; f.left = false; f.use(dc, name);
          await new Promise(r => {
            const gone = () => { pc.close(); f.cut(); r(); }; f.addEventListener('lost', gone, { once: true });
            ended(pc, gone);
          });
          if (f.left) { f.trouble = 'closed'; f.tell(); return; }
        } catch (e) {
          pc.close(); if (over) return;
          f.trouble = typeof e === 'string' ? e : 'offline'; f.tell();
          if (typeof e !== 'string') console.warn(e);
          await sleep(Math.min(8000, 1500 * (quick + 1)));
        }
      }
    };
    f.close = () => { over = true; f.say({ t: 'bye' }); };
    f.start = () => { over = false; run(); }; run();
    return f;
  }

  /* ---- showing the code and letting guests in ---- */
  class Host extends EventTarget {
    constructor(secret, name, sinks) { super(); Object.assign(this, { secret, name, sinks, friends: new Map(), box: new Box(secret), open: true, trouble: '', since: Date.now() }); this.run(); }
    tell() { this.dispatchEvent(new Event('change')); }
    async run() {
      if (this.running) return; this.running = true;
      while (this.open) {
        let o = null;
        try { o = await this.box.get('offer'); if (this.trouble) { this.trouble = ''; this.tell(); } }
        catch { if (!this.trouble) { this.trouble = 'offline'; this.tell(); } }
        if (o && this.open) this.answer(o).catch(e => console.warn(e));
        const age = Date.now() - this.since; // a forgotten page should not ask for ever
        if (age > 20 * 60e3 && ![...this.friends.values()].some(f => f.on)) { this.open = false; this.asleep = true; this.tell(); break; }
        await sleep(age < 180e3 ? 1100 : 3000);
      }
      this.running = false;
    }
    again() { this.since = Date.now(); this.open = true; this.asleep = false; this.tell(); this.run(); }
    async answer(o) {
      let f = this.friends.get(o.g);
      if (f && f.n === o.n) { if (f.k !== o.k && f.note) { f.k = o.k; await this.box.put(`answer ${o.g} ${o.n}`, f.note); } return; }
      if (f && f.n > o.n) return; // an old note
      if (!f) { if (this.friends.size > 30) return; f = new Friend(this.sinks, String(o.name || 'Someone').slice(0, 60)); f.addEventListener('change', () => this.tell()); this.friends.set(o.g, f); }
      f.n = o.n; f.k = o.k; f.note = null; f.pc?.close(); this.since = Date.now();
      const pc = f.pc = new RTCPeerConnection({ iceServers: ICE });
      pc.ondatachannel = e => { if (f.pc === pc) f.use(e.channel, this.name); };
      ended(pc, () => { if (f.pc === pc) f.cut(); });
      await pc.setRemoteDescription({ type: 'offer', sdp: o.sdp });
      const sdp = await whole(pc, await pc.createAnswer());
      if (f.pc !== pc) return;
      f.note = { name: this.name, sdp }; await this.box.put(`answer ${o.g} ${o.n}`, f.note);
    }
    close() { this.open = false; for (const f of this.friends.values()) f.say({ t: 'bye' }); }
  }

  /* ---- where files that arrive are kept until they are saved ----
     On disk, in the page's own private storage, so a film does not have to fit in memory. */
  const worker = `let hs={},d;onmessage=async({data:m})=>{try{let r;
    if(m.do==='open'){d??=await(await navigator.storage.getDirectory()).getDirectoryHandle('hop',{create:true});const f=await d.getFileHandle(m.id,{create:true});hs[m.id]=await f.createSyncAccessHandle();await hs[m.id].truncate(0)}
    if(m.do==='write'){let b=new Uint8Array(m.b),at=m.at;while(b.length){const n=hs[m.id].write(b,{at});if(!n)throw new DOMException('full','QuotaExceededError');at+=n;b=b.subarray(n)}}
    if(m.do==='close'){await hs[m.id].flush();await hs[m.id].close();delete hs[m.id]}
    if(m.do==='drop'){await hs[m.id]?.close();delete hs[m.id];await d.removeEntry(m.id)}
    postMessage({k:m.k})}catch(e){postMessage({k:m.k,name:e.name,message:e.message})}}`;
  let w, calls = new Map(), k = 0, disk;
  const ask = (m, move = []) => new Promise((a, b) => { calls.set(++k, [a, b]); w.postMessage({ ...m, k }, move); });
  const ready = () => disk ??= (async () => {
    try {
      const root = await navigator.storage.getDirectory();
      const url = URL.createObjectURL(new Blob([worker])); w = new Worker(url);
      w.onmessage = ({ data: m }) => { const [a, b] = calls.get(m.k); calls.delete(m.k); m.name ? b(new DOMException(m.message, m.name)) : a(); };
      await ask({ do: 'open', id: 'try' }); await ask({ do: 'drop', id: 'try' });
      const dir = await root.getDirectoryHandle('hop');
      for await (const [name, h] of dir.entries()) { try { if (Date.now() - (await h.getFile()).lastModified > 864e5) await dir.removeEntry(name); } catch { /* in use in another tab */ } }
      return dir;
    } catch { return null; }
  })();
  async function pageSink(f) {
    const dir = await ready(), type = kind(f.name);
    if (!dir) { // a private window: memory is all there is
      const parts = [];
      return { write: async b => { parts.push(b.slice(0)); }, close: async () => new File(parts, f.name, { type, lastModified: f.mtime || Date.now() }), drop: async () => { parts.length = 0; } };
    }
    const id = hex(random(8)); let at = 0; await ask({ do: 'open', id });
    return {
      write: async b => { const n = b.byteLength; await ask({ do: 'write', id, b, at }, [b]); at += n; },
      close: async () => { await ask({ do: 'close', id }); const x = await (await dir.getFileHandle(id)).getFile(); return new File([x], f.name, { type, lastModified: f.mtime || Date.now() }); },
      drop: () => ask({ do: 'drop', id }),
    };
  }
  const kinds = { jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', heic: 'image/heic', mp4: 'video/mp4', mov: 'video/quicktime', pdf: 'application/pdf', mp3: 'audio/mpeg', m4a: 'audio/mp4', txt: 'text/plain' };
  const kind = n => kinds[n.split('.').pop().toLowerCase()] || 'application/octet-stream';

  /* ---- without internet: a Mac on the same Wi-Fi hands out this page itself and takes the files ---- */
  function near(name) {
    const f = new Friend(null), post = (p, b) => fetch(p, { method: 'POST', headers: { 'X-Hop': '1' }, body: JSON.stringify(b) });
    f.on = false; f.near = true;
    const look = async () => { try { const r = await fetch('/api/guest/here', { cache: 'no-store' }); f.on = r.ok; f.trouble = r.ok ? '' : 'closed'; if (r.ok) { f.name = (await r.json()).name; f.next(); } } catch { f.on = false; f.trouble = 'offline'; } f.tell(); setTimeout(look, 4000); };
    f.push = async o => {
      const r = await post('/api/up', { from: name, files: o.files.map(({ name, rel, size, mtime }) => ({ name, rel, size, mtime })) });
      if (!r.ok) { const why = (await r.text()).trim(); if (r.status === 403) throw LOST; o.state = 'stopped'; o.why = why; return; }
      const q = await r.json(), jobs = []; o.batch = q.id; o.saved = 0;
      q.files.forEach((x, i) => { const s = o.files[i], have = new Set(x.have); for (let c = 0; c * q.chunk < s.size; c++) { const n = Math.min(q.chunk, s.size - c * q.chunk); if (x.done || have.has(c)) o.saved += n; else jobs.push([s, x.id, c, n]); } });
      const parts = new Map(), sum = o.saved; let done = 0, bad = null; o.xs = new Set();
      const one = async () => {
        for (let j; !bad && o.live && (j = jobs.shift());) {
          const [s, id, c, n] = j, at = c * q.chunk; await s.file.slice(at, at + 1).arrayBuffer();
          await new Promise((a, b) => {
            const x = new XMLHttpRequest(); o.xs.add(x); x.open('PUT', `/api/up/${q.id}/${id}/${c}`); x.setRequestHeader('X-Hop', '1');
            const count = v => { parts.set(j, v); o.saved = sum + done + [...parts.values()].reduce((p, y) => p + y, 0); f.soon(); };
            x.upload.onprogress = e => count(Math.min(n, e.loaded));
            x.onload = () => { o.xs.delete(x); if (x.status < 300) { parts.delete(j); done += n; count(0); a(); } else if (x.status === 410) { if (o.live) { o.state = 'stopped'; o.why = 'Cancelled on the Mac'; } a(); } else b(x.status < 500 ? LOST : Error(x.responseText)); };
            x.onerror = x.onabort = () => { o.xs.delete(x); b(LOST); }; x.send(s.file.slice(at, at + n));
          }).catch(e => { bad ??= e; });
        }
      };
      await Promise.all([one(), one(), one()]);
      if (!o.live) return;
      if (bad === LOST) { f.on = false; throw LOST; } if (bad) throw bad;
      o.state = 'done'; o.took = (Date.now() - o.began) / 1000;
    };
    f.cancel = o => { if (!o.live) return; o.state = 'stopped'; o.why = 'Cancelled'; for (const x of o.xs || []) x.abort(); if (o.batch) post('/api/guest/stop/' + o.batch).catch(() => {}); f.tell(); };
    f.start = f.close = () => {}; look();
    return f;
  }

  const secret = () => b64(random(16));
  return { Host, guest, near, secret, pageSink };
})();
