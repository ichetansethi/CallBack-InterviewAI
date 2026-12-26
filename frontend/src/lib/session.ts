// The signed-in token, kept in localStorage (see FRONTEND_NOTES.md, decision 4).
// A tiny external store so React re-renders when the token is set, cleared or expires.

const KEY = 'callback.session';

type Session = { token: string; expiresAt: string };

const listeners = new Set<() => void>();
let ended = false;
let expiryTimer: ReturnType<typeof setTimeout> | undefined;

function read(): Session | null {
  try {
    const session = JSON.parse(localStorage.getItem(KEY) ?? 'null') as Session | null;
    return session && Date.parse(session.expiresAt) > Date.now() ? session : null;
  } catch {
    return null;
  }
}

function emit() {
  listeners.forEach((listener) => listener());
}

/** There is no refresh endpoint, so sign out the moment the token expires. */
function watchExpiry() {
  clearTimeout(expiryTimer);
  const session = read();
  if (session) expiryTimer = setTimeout(endSession, Date.parse(session.expiresAt) - Date.now());
}

export function getToken(): string | null {
  return read()?.token ?? null;
}

/** The signed-in email, read from the token. For naming things stored in this browser. */
export function getUser(): string | null {
  const payload = getToken()?.split('.')[1];
  if (!payload) return null;
  try {
    return (JSON.parse(atob(payload.replace(/-/g, '+').replace(/_/g, '/'))) as { sub: string }).sub;
  } catch {
    return null;
  }
}

export function startSession(session: Session) {
  ended = false;
  localStorage.setItem(KEY, JSON.stringify(session));
  watchExpiry();
  emit();
}

/** The person chose to sign out. */
export function signOut() {
  ended = false;
  localStorage.removeItem(KEY);
  clearTimeout(expiryTimer);
  emit();
}

/** The token was refused or expired: sign-in explains why they are back there. */
export function endSession() {
  signOut();
  ended = true;
  emit();
}

export function sessionEnded(): boolean {
  return ended;
}

export function subscribe(listener: () => void): () => void {
  if (listeners.size === 0) watchExpiry();
  listeners.add(listener);
  window.addEventListener('storage', listener); // sign in or out in another tab
  return () => {
    listeners.delete(listener);
    window.removeEventListener('storage', listener);
  };
}
