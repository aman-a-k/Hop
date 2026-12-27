// Where two devices leave each other a note, so that they can connect directly. Files never come here.
//
//   POST /api/box?id=<32 hex digits>   leaves a note, replacing the last one
//   GET  /api/box?id=<32 hex digits>   reads it, or answers 204 when there is none
//   GET  /api/box?check=<32 hex digits> says whether notes last from one request to the next
//
// A note is locked with a key that only the QR code holds, and it is gone after two minutes. Both the
// place and the key come from the secret in the code, so this server can neither read nor guess one.
import { getCache } from '@vercel/functions';

const LIFE = 120; // seconds
const MOST = 24 * 1024;
const good = id => /^[0-9a-f]{32}$/.test(id || '');
const headers = { 'Cache-Control': 'no-store' };
const say = (status, text = null) => new Response(text, { status, headers });

export async function GET(request) {
  const q = new URL(request.url).searchParams;
  const notes = getCache({ namespace: 'hop-box' });
  if (q.has('check')) {
    if (!good(q.get('check'))) return say(400, 'bad id');
    const was = await notes.get('check' + q.get('check'));
    await notes.set('check' + q.get('check'), String(Date.now()), { ttl: LIFE });
    return Response.json({ before: was ?? null, region: process.env.VERCEL_REGION }, { headers });
  }
  if (!good(q.get('id'))) return say(400, 'bad id');
  const note = await notes.get(q.get('id'));
  return typeof note === 'string' ? say(200, note) : say(204);
}

export async function POST(request) {
  const id = new URL(request.url).searchParams.get('id');
  if (!good(id)) return say(400, 'bad id');
  if (Number(request.headers.get('content-length')) > MOST) return say(413, 'too long');
  const note = await request.text();
  if (!/^[\w-]+$/.test(note) || note.length > MOST) return say(400, 'bad note');
  await getCache({ namespace: 'hop-box' }).set(id, note, { ttl: LIFE });
  return say(204);
}
