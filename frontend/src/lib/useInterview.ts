'use client';

// The microphone, the socket and the coach's voice. Half-duplex: the server needs a continuous
// stream, so while it is not the candidate's turn the mic sends silence instead of stopping.

import { useCallback, useLayoutEffect, useReducer, useRef } from 'react';
import { API_BASE } from './api';
import { initialState, markEnded, reduce, type InterviewEvent, type ServerFrame } from './interview';
import { endSession, getToken } from './session';

type Audio = {
  context: AudioContext;
  stream?: MediaStream;
  mic?: AudioWorkletNode;
  socket?: WebSocket;
  /** Reply frames queued or playing. */
  busy: number;
  nextStart: number;
  decoding: Promise<void>;
  thinking: boolean;
};

export function useInterview(questionSetId: string, onLevel: (level: number) => void) {
  const [state, dispatch] = useReducer(reduce, initialState);
  const current = useRef<Audio | null>(null);
  const failures = useRef(0);

  const release = useCallback(() => {
    const audio = current.current;
    current.current = null;
    if (!audio) return;
    if (audio.socket) {
      audio.socket.onmessage = audio.socket.onclose = null;
      audio.socket.close(1000);
    }
    audio.mic?.disconnect();
    audio.stream?.getTracks().forEach((track) => track.stop());
    void audio.context.close();
  }, []);

  const leave = useCallback(() => {
    release();
    dispatch({ type: 'reset' });
  }, [release]);

  // Next keeps a page alive after navigating away, so hang up whenever this one is hidden.
  useLayoutEffect(() => leave, [leave]);

  const connect = useCallback(async (delay: number) => {
    const token = getToken();
    if (!token) return;
    release();
    dispatch({ type: 'connect' });

    // Created and resumed inside the click, before any waiting, so the browser allows sound.
    const audio: Audio = { context: new AudioContext(), busy: 0, nextStart: 0, decoding: Promise.resolve(), thinking: false };
    current.current = audio;
    const stale = () => current.current !== audio;
    const send = (event: InterviewEvent) => {
      if (!stale()) dispatch(event);
    };
    const syncMute = () => audio.mic?.port.postMessage({ muted: audio.thinking || audio.busy > 0 });

    const fail = (problem: string) => {
      if (stale()) return;
      release();
      dispatch({ type: 'failed', problem });
    };

    try {
      const resumed = audio.context.resume();
      await new Promise((resolve) => setTimeout(resolve, delay));
      if (stale()) return;
      await resumed;
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true },
      });
      if (stale()) return stream.getTracks().forEach((track) => track.stop());
      audio.stream = stream;
      stream.getAudioTracks()[0].onended = () => fail('The microphone stopped. Reconnect it, then start again.');
      await audio.context.audioWorklet.addModule('/pcm-worklet.js');
      if (stale()) return;
      audio.mic = new AudioWorkletNode(audio.context, 'pcm-processor');
      audio.context.createMediaStreamSource(stream).connect(audio.mic);
      audio.mic.connect(audio.context.destination); // outputs silence; keeps the node being pulled
    } catch (error) {
      const blocked = error instanceof DOMException && (error.name === 'NotAllowedError' || error.name === 'SecurityError');
      return fail(blocked ? 'Microphone access is blocked. Allow it from the address bar, then start again.' : 'We could not use your microphone.');
    }

    const played = () => {
      audio.busy -= 1;
      syncMute();
      if (audio.busy === 0) send({ type: 'playing', playing: false });
    };

    const play = (frame: ArrayBuffer) => {
      audio.busy += 1;
      syncMute();
      send({ type: 'playing', playing: true });
      // Decode strictly in arrival order, then schedule back to back.
      audio.decoding = audio.decoding.then(async () => {
        try {
          const source = audio.context.createBufferSource();
          source.buffer = await audio.context.decodeAudioData(frame);
          source.connect(audio.context.destination);
          const at = Math.max(audio.context.currentTime + 0.02, audio.nextStart);
          audio.nextStart = at + source.buffer.duration;
          source.onended = played;
          source.start(at);
        } catch {
          played(); // an unplayable sentence; the caption still shows it
        }
      });
    };

    const url = `${API_BASE.replace(/^http/, 'ws')}/voice/session?token=${encodeURIComponent(token)}&questionSetId=${encodeURIComponent(questionSetId)}`;
    const socket = new WebSocket(url);
    socket.binaryType = 'arraybuffer';
    audio.socket = socket;
    socket.onopen = () => send({ type: 'open' });
    socket.onmessage = ({ data }) => {
      if (typeof data !== 'string') return play(data as ArrayBuffer);
      let frame: ServerFrame;
      try {
        frame = JSON.parse(data) as ServerFrame;
      } catch {
        return;
      }
      if (frame.type === 'progress') failures.current = 0;
      if (frame.type === 'state') audio.thinking = frame.state === 'thinking';
      if (frame.type === 'error') audio.thinking = false;
      syncMute();
      send({ type: 'frame', frame });
    };
    socket.onclose = ({ code, reason }) => {
      // Stop the mic, but keep the context so the closing remark can finish playing.
      audio.mic?.disconnect();
      audio.stream?.getTracks().forEach((track) => track.stop());
      if (code === 1008 && reason === 'invalid token') return endSession();
      if (code === 1000) markEnded();
      else failures.current += 1;
      send({ type: 'closed', code });
    };

    audio.mic.port.onmessage = ({ data }: MessageEvent<{ frame: ArrayBuffer; level: number }>) => {
      onLevel(data.level);
      if (socket.readyState === WebSocket.OPEN) socket.send(data.frame);
    };
  }, [questionSetId, onLevel, release]);

  const start = useCallback(() => void connect(0), [connect]);

  /** A refused handshake looks like a dropped one, so wait longer after each failure. */
  const reconnect = useCallback(
    () => void connect(Math.min(1000 * 2 ** Math.max(0, failures.current - 1), 8000)),
    [connect],
  );

  return { state, start, reconnect, leave };
}
