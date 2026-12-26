'use client';

// Throwaway voice spike (Phase 1). Goal: one full spoken interview in the browser.
// Not production UI. The real interview room is built from what this proves.

import { useEffect, useRef, useState } from 'react';

const API = process.env.NEXT_PUBLIC_API_BASE ?? 'http://localhost:8080';
const WS_BASE = API.replace(/^http/, 'ws');

type QuestionSet = { id: string; jdId: string; createdAt: string; questions: { category: string; questionText: string }[] };
type Conn = 'idle' | 'connecting' | 'open' | 'closed';
type Progress = { exchange: number; questionIndex: number; questionCount: number; followUps: number };
type Line = { who: 'coach' | 'you'; text: string };
type ServerMsg = { type?: string; [key: string]: unknown };

export default function VoiceSpike() {
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [token, setToken] = useState<string | null>(null);
  const [sets, setSets] = useState<QuestionSet[]>([]);
  const [setId, setSetId] = useState('');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const [conn, setConn] = useState<Conn>('idle');
  const [serverState, setServerState] = useState<'thinking' | 'listening'>('listening');
  const [playing, setPlaying] = useState(false);
  const [progress, setProgress] = useState<Progress | null>(null);
  const [caption, setCaption] = useState('');
  const [heard, setHeard] = useState('');
  const [lines, setLines] = useState<Line[]>([]);
  const [level, setLevel] = useState(0);
  const [log, setLog] = useState<string[]>([]);

  const wsRef = useRef<WebSocket | null>(null);
  const ctxRef = useRef<AudioContext | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const nodeRef = useRef<AudioWorkletNode | null>(null);
  const serverStateRef = useRef<'thinking' | 'listening'>('listening');
  const busyAudioRef = useRef(0);
  const nextStartRef = useRef(0);
  const decodeChainRef = useRef<Promise<void>>(Promise.resolve());
  const pendingTurnRef = useRef<{ heard: string; reply: string } | null>(null);
  const lastReplyRef = useRef('');
  const wavLoggedRef = useRef(false);

  const addLog = (msg: string) => setLog((l) => [...l.slice(-199), `${new Date().toLocaleTimeString()}  ${msg}`]);

  // Mic frames are zeros unless it is the candidate's turn and no coach audio is queued or playing.
  const syncMute = () => {
    const muted = serverStateRef.current !== 'listening' || busyAudioRef.current > 0;
    nodeRef.current?.port.postMessage({ muted });
  };

  const commitPendingTurn = () => {
    const turn = pendingTurnRef.current;
    if (!turn) return;
    pendingTurnRef.current = null;
    lastReplyRef.current = turn.reply;
    setLines((l) => [...l, { who: 'you', text: turn.heard }, { who: 'coach', text: turn.reply }]);
  };

  const setServer = (s: 'thinking' | 'listening') => {
    serverStateRef.current = s;
    setServerState(s);
    syncMute();
  };

  const audioDone = () => {
    busyAudioRef.current = Math.max(0, busyAudioRef.current - 1);
    syncMute();
    if (busyAudioRef.current === 0) setPlaying(false);
  };

  const enqueueAudio = (buf: ArrayBuffer) => {
    if (!wavLoggedRef.current && buf.byteLength >= 28) {
      wavLoggedRef.current = true;
      addLog(`first audio frame: ${buf.byteLength} bytes, ${new DataView(buf).getUint32(24, true)} Hz`);
    }
    busyAudioRef.current += 1;
    setPlaying(true);
    syncMute();
    // Decode strictly in arrival order, then schedule back to back.
    decodeChainRef.current = decodeChainRef.current.then(async () => {
      const ctx = ctxRef.current;
      if (!ctx) return audioDone();
      try {
        const audio = await ctx.decodeAudioData(buf);
        const src = ctx.createBufferSource();
        src.buffer = audio;
        src.connect(ctx.destination);
        const startAt = Math.max(ctx.currentTime + 0.02, nextStartRef.current);
        src.start(startAt);
        nextStartRef.current = startAt + audio.duration;
        src.onended = audioDone;
      } catch (e) {
        addLog(`could not decode audio frame: ${String(e)}`);
        audioDone();
      }
    });
  };

  const handleText = (raw: string) => {
    let m: ServerMsg;
    try {
      m = JSON.parse(raw) as ServerMsg;
    } catch {
      addLog(`non-JSON text frame: ${raw.slice(0, 80)}`);
      return;
    }
    const progressOf = (): Progress => ({
      exchange: Number(m.exchange ?? 0),
      questionIndex: Number(m.questionIndex ?? 0),
      questionCount: Number(m.questionCount ?? 0),
      followUps: Number(m.followUps ?? 0),
    });
    switch (m.type) {
      case 'session':
        addLog('frame: session'); // sessionId contains the email, so it is not logged
        break;
      case 'progress':
        setProgress(progressOf());
        if (typeof m.lastReply === 'string' && m.lastReply) {
          lastReplyRef.current = m.lastReply;
          setCaption(m.lastReply);
        }
        addLog(`frame: progress ${JSON.stringify({ ...m, lastReply: m.lastReply ? '…' : null })}`);
        break;
      case 'state':
        addLog(`frame: state ${String(m.state)}`);
        if (m.state === 'thinking') setServer('thinking');
        if (m.state === 'listening') {
          commitPendingTurn();
          setServer('listening');
        }
        break;
      case 'turn':
        pendingTurnRef.current = { heard: String(m.heard ?? ''), reply: String(m.reply ?? '') };
        setProgress(progressOf());
        setHeard(String(m.heard ?? ''));
        setCaption(String(m.reply ?? ''));
        addLog(`frame: turn action=${String(m.action)} exchange=${String(m.exchange)}`);
        break;
      case 'error':
        // The turn was not committed: drop it and go back to the candidate's turn.
        pendingTurnRef.current = null;
        setCaption(lastReplyRef.current);
        setHeard('');
        setNotice(String(m.message ?? 'Something went wrong. Please say that again.'));
        setServer('listening');
        addLog('frame: error');
        break;
      default:
        addLog(`unknown text frame type: ${String(m.type)}`);
    }
  };

  const teardown = () => {
    nodeRef.current?.disconnect();
    nodeRef.current = null;
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
  };

  const stop = () => {
    wsRef.current?.close(1000);
    wsRef.current = null;
    teardown();
    void ctxRef.current?.close();
    ctxRef.current = null;
    busyAudioRef.current = 0;
    setPlaying(false);
  };

  useEffect(() => () => stop(), []); // eslint-disable-line react-hooks/exhaustive-deps

  const authFetch = (path: string, init: RequestInit = {}, t = token) =>
    fetch(`${API}${path}`, {
      ...init,
      headers: { ...(init.headers ?? {}), Authorization: `Bearer ${t}`, ...(init.body ? { 'Content-Type': 'application/json' } : {}) },
    });

  const loadSets = async (t: string) => {
    const r = await authFetch('/questions', {}, t);
    if (!r.ok) return setNotice(`Could not load question sets (${r.status}).`);
    const data = (await r.json()) as QuestionSet[];
    data.sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt));
    setSets(data);
    setSetId(data[0]?.id ?? '');
  };

  const signIn = async (register = false) => {
    setBusy(true);
    setNotice(null);
    try {
      const json = { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ email, password }) };
      if (register) {
        const r = await fetch(`${API}/auth/register`, json);
        if (r.status === 409) return setNotice('That email is already registered. Sign in instead.');
        if (!r.ok) return setNotice(`Could not register (${r.status}). Use a valid email and a password of 8 or more characters.`);
      }
      const r = await fetch(`${API}/auth/login`, json);
      if (!r.ok) return setNotice(r.status === 401 ? 'Wrong email or password.' : `Could not sign in (${r.status}).`);
      const { token: t } = (await r.json()) as { token: string };
      setToken(t);
      await loadSets(t);
    } catch {
      setNotice('Could not reach the server at ' + API + '. Is the Docker stack running?');
    } finally {
      setBusy(false);
    }
  };

  const createTestSet = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const jd = await authFetch('/jd', {
        method: 'POST',
        body: JSON.stringify({
          role: 'Backend Engineer',
          company: 'Spike Test',
          rawText: 'We are hiring a Backend Engineer. Requirements: Java 21, Spring Boot, Kafka, PostgreSQL, REST API design, on-call experience.',
        }),
      });
      if (!jd.ok) return setNotice(`Could not create the job description (${jd.status}).`);
      const { id } = (await jd.json()) as { id: string };
      const gen = await authFetch('/questions/generate', { method: 'POST', body: JSON.stringify({ jdId: id }) });
      if (!gen.ok) return setNotice(`Could not generate questions (${gen.status}).`);
      await loadSets(token!);
    } finally {
      setBusy(false);
    }
  };

  const start = async () => {
    if (!token || !setId) return;
    setNotice(null);
    setLines([]);
    setCaption('');
    setHeard('');
    setProgress(null);
    setLog([]);
    wavLoggedRef.current = false;
    pendingTurnRef.current = null;
    lastReplyRef.current = '';
    nextStartRef.current = 0;
    setConn('connecting');

    // Created inside the click handler so the browser allows audio.
    const ctx = new AudioContext();
    ctxRef.current = ctx;
    await ctx.resume();
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true },
      });
      streamRef.current = stream;
      await ctx.audioWorklet.addModule('/pcm-worklet.js');
      const node = new AudioWorkletNode(ctx, 'pcm-processor');
      nodeRef.current = node;
      ctx.createMediaStreamSource(stream).connect(node);
      node.connect(ctx.destination); // outputs silence; keeps the node being pulled
      addLog(`mic ready, context rate ${ctx.sampleRate} Hz, sending 16000 Hz s16le in 100 ms frames`);
    } catch (e) {
      const denied = e instanceof DOMException && (e.name === 'NotAllowedError' || e.name === 'SecurityError');
      setNotice(denied ? 'Microphone access was blocked. Allow it in the browser address bar, then start again.' : `Could not start the microphone: ${String(e)}`);
      stop();
      setConn('idle');
      return;
    }

    const ws = new WebSocket(`${WS_BASE}/voice/session?token=${encodeURIComponent(token)}&questionSetId=${encodeURIComponent(setId)}`);
    ws.binaryType = 'arraybuffer';
    wsRef.current = ws;
    ws.onopen = () => {
      setConn('open');
      setServer('listening');
      addLog('socket open');
    };
    ws.onmessage = (ev) => (typeof ev.data === 'string' ? handleText(ev.data) : enqueueAudio(ev.data as ArrayBuffer));
    ws.onerror = () => addLog('socket error (a refused handshake looks the same as a dropped connection)');
    ws.onclose = (ev) => {
      addLog(`socket closed: code ${ev.code} reason "${ev.reason}"`);
      if (ev.code === 1000) commitPendingTurn();
      setConn('closed');
      teardown(); // keep the audio context so queued coach audio can finish
      if (ev.code === 1008) setNotice(ev.reason === 'invalid token' ? 'Your session expired. Sign in again.' : `The server refused the interview: ${ev.reason}.`);
      else if (ev.code === 1006) setNotice('The connection failed or dropped. It may be the rate limit: wait a few seconds and start again.');
      else if (ev.code !== 1000) setNotice(`The connection closed unexpectedly (code ${ev.code}). Try again in a moment.`);
    };

    (nodeRef.current as AudioWorkletNode).port.onmessage = (ev: MessageEvent<{ frame: ArrayBuffer; level: number }>) => {
      setLevel(ev.data.level);
      if (ws.readyState === WebSocket.OPEN) ws.send(ev.data.frame);
    };
  };

  const label =
    conn === 'idle' ? 'Not started'
    : conn === 'connecting' ? 'Connecting'
    : conn === 'closed' ? (playing ? 'Coach speaking' : 'Interview ended')
    : playing ? 'Coach speaking'
    : serverState === 'thinking' ? 'Thinking'
    : progress && progress.exchange > 0 ? 'Your turn' : 'Say hello to begin';

  return (
    <main className="mx-auto max-w-2xl space-y-6 p-6 text-sm">
      <h1 className="text-xl font-semibold">Voice spike (throwaway)</h1>

      {!token ? (
        <section className="space-y-2">
          <input className="w-full border p-2" placeholder="Email" value={email} onChange={(e) => setEmail(e.target.value)} />
          <input className="w-full border p-2" type="password" placeholder="Password (8 or more characters)" value={password} onChange={(e) => setPassword(e.target.value)} />
          <div className="flex gap-2">
            <button className="border px-3 py-2" disabled={busy} onClick={() => signIn(false)}>Sign in</button>
            <button className="border px-3 py-2" disabled={busy} onClick={() => signIn(true)}>Register and sign in</button>
          </div>
        </section>
      ) : (
        <section className="space-y-2">
          <div className="flex items-center gap-2">
            <select className="flex-1 border p-2" value={setId} onChange={(e) => setSetId(e.target.value)} disabled={conn === 'open' || conn === 'connecting'}>
              {sets.length === 0 && <option value="">No question sets yet</option>}
              {sets.map((s) => (
                <option key={s.id} value={s.id}>{new Date(s.createdAt).toLocaleString()} · {s.questions.length} questions · {s.questions[0]?.questionText.slice(0, 40)}…</option>
              ))}
            </select>
            <button className="border px-3 py-2" disabled={busy} onClick={createTestSet}>Create test set</button>
          </div>
          <div className="flex gap-2">
            <button className="border px-3 py-2" disabled={!setId || conn === 'open' || conn === 'connecting'} onClick={start}>Start interview</button>
            <button className="border px-3 py-2" disabled={conn === 'idle'} onClick={() => { stop(); setConn('idle'); }}>Stop</button>
          </div>
        </section>
      )}

      {notice && <p role="alert" className="border border-red-700 p-2 text-red-800">{notice}</p>}

      <section className="space-y-2">
        <p aria-live="polite" className="text-base font-medium">{label}</p>
        {progress && progress.questionCount > 0 && (
          <p>Question {progress.questionIndex + 1} of {progress.questionCount} · follow-ups on this question: {progress.followUps} · exchange {progress.exchange}</p>
        )}
        <div className="h-2 w-full bg-neutral-200"><div className="h-2 bg-neutral-700" style={{ width: `${Math.min(100, level * 400)}%` }} /></div>
        <p className="text-neutral-500">{serverState !== 'listening' || playing ? 'Microphone is sending silence while the coach talks.' : 'Microphone is live.'}</p>
        {caption && <p className="font-serif text-lg">{caption}</p>}
        {heard && <p className="text-neutral-500">We heard: {heard}</p>}
      </section>

      {lines.length > 0 && (
        <section className="space-y-1">
          {lines.map((l, i) => (<p key={i}><b>{l.who === 'coach' ? 'Coach' : 'You'}:</b> {l.text}</p>))}
        </section>
      )}

      <pre className="max-h-64 overflow-auto bg-neutral-100 p-2 text-xs">{log.join('\n')}</pre>
    </main>
  );
}
