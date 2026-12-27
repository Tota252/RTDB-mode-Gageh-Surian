/* ============================================================================
 * GAGEH SURIAN — Supabase Compatibility Layer (Zero External Dependency)
 * Drop-in replacement for Firebase Firestore, RTDB, Auth & Storage.
 * - Uses Supabase PostgREST + Phoenix Realtime WebSocket + Storage + Auth
 * - Works offline-friendly inside Android WebView (no CDN required)
 * - Syncs Google Sign-In session with native AndroidBridge
 * - Supports Google OAuth redirect for standalone Admin Kontrol HTML
 * ============================================================================ */
(function (global) {
  'use strict';

  const DEFAULT_SUPABASE_URL = 'https://okjabddqnquodfobqtoj.supabase.co';
  const STORAGE_URL_KEY = 'gageh_supabase_url_v1';
  const STORAGE_KEY_KEY = 'gageh_supabase_publishable_key_v1';
  const STORAGE_SESSION_KEY = 'gageh_supabase_session_v1';
  const PUBLIC_BUCKET = 'gageh-public';
  const PRIVATE_BUCKET = 'gageh-private';

  const KNOWN_TABLES = new Set([
    'users',
    'drivers',
    'passengers',
    'merchants',
    'food_menus',
    'orders',
    'order_messages',
    'topups',
    'account_locations',
    'device_locations',
    'cs_reports',
    'app_config',
    'app_stats',
    'server_configs',
    'status_notifications',
    'broadcasts',
    'deleted_accounts',
    'calls',
    'call_candidates',
    'admin_users',
  ]);

  const PRIVATE_FIELD_RE = /ktp|sim|stnk|proof|bukti|verif|forwardedpayment/i;
  const PRIVATE_PATH_PREFIXES = ['migrated/', 'admin/', 'pax/', 'anon/', 'topups/', 'orders/', 'order_messages/', 'gageh-private/', 'sb-private://'];

  const isUuidPrefix = (s) => /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\//i.test(s);

  function hasNativeBridge() {
    return !!(global.AndroidBridge && typeof global.AndroidBridge.isNativeAndroidApp === 'function');
  }

  function safeGetStorage(key) {
    try { return String(localStorage.getItem(key) || '').trim(); } catch (_) { return ''; }
  }
  function safeSetStorage(key, val) {
    try {
      if (val === null || val === undefined || val === '') localStorage.removeItem(key);
      else localStorage.setItem(key, String(val));
    } catch (_) {}
  }

  function getConfig() {
    let url = '';
    let key = '';
    if (global.__GAGEH_SUPABASE_CONFIG__) {
      url = String(global.__GAGEH_SUPABASE_CONFIG__.url || '').trim();
      key = String(global.__GAGEH_SUPABASE_CONFIG__.publishableKey || global.__GAGEH_SUPABASE_CONFIG__.anonKey || '').trim();
    }
    if (!url && hasNativeBridge() && typeof global.AndroidBridge.getSupabaseUrl === 'function') {
      try { url = String(global.AndroidBridge.getSupabaseUrl() || '').trim(); } catch (_) {}
    }
    if (!key && hasNativeBridge() && typeof global.AndroidBridge.getSupabasePublishableKey === 'function') {
      try { key = String(global.AndroidBridge.getSupabasePublishableKey() || '').trim(); } catch (_) {}
    }
    if (!url) url = safeGetStorage(STORAGE_URL_KEY) || DEFAULT_SUPABASE_URL;
    if (!key) key = safeGetStorage(STORAGE_KEY_KEY);
    return {
      url: url.replace(/\/+$/, ''),
      publishableKey: key,
    };
  }

  function sanitizeConfigKey(rawKey) {
    return String(rawKey || '').trim().replace(/^['"]+|['"]+$/g, '').replace(/\s+/g, '');
  }

  function inspectApiKey(rawKey) {
    const k = sanitizeConfigKey(rawKey);
    if (!k) return { valid: false, isSecretKey: false, kind: 'empty', key: '' };
    if (/^sb_secret_/i.test(k)) {
      return { valid: false, isSecretKey: true, kind: 'sb_secret', key: k };
    }
    if (isJwtToken(k)) {
      const payload = parseJwtPayload(k) || {};
      const role = String(payload.role || '').toLowerCase();
      if (role === 'service_role') {
        return { valid: false, isSecretKey: true, kind: 'service_role', key: k };
      }
      return { valid: true, isSecretKey: false, kind: role || 'jwt', key: k };
    }
    if (/^sb_publishable_/i.test(k)) {
      return { valid: true, isSecretKey: false, kind: 'sb_publishable', key: k };
    }
    return { valid: true, isSecretKey: false, kind: 'custom', key: k };
  }

  function setConfig(url, publishableKey) {
    if (url) safeSetStorage(STORAGE_URL_KEY, String(url).trim().replace(/^['"]+|['"]+$/g, '').replace(/\/+$/, ''));
    if (publishableKey !== undefined) safeSetStorage(STORAGE_KEY_KEY, sanitizeConfigKey(publishableKey));
    if (realtimeSocket) {
      try { realtimeSocket.close(); } catch (_) {}
      realtimeSocket = null;
    }
    if (isConfigured()) {
      setTimeout(() => { try { reconnectRealtimeForAuthChange(); } catch (_) {} }, 50);
    }
    return isConfigured();
  }

  function isConfigured() {
    const c = getConfig();
    return Boolean(c.url && c.url.startsWith('https://') && c.publishableKey);
  }

  // -------------------------------------------------------------------------
  // AUTH & SESSION
  // -------------------------------------------------------------------------
  let memorySession = null;
  let refreshPromise = null;
  const authListeners = new Set();

  function parseJwtPayload(token) {
    try {
      const part = String(token || '').split('.')[1];
      if (!part) return null;
      const b64 = part.replace(/-/g, '+').replace(/_/g, '/');
      const json = decodeURIComponent(atob(b64).split('').map(c => '%' + ('00' + c.charCodeAt(0).toString(16)).slice(-2)).join(''));
      return JSON.parse(json);
    } catch (_) {
      return null;
    }
  }

  function normalizeSession(raw) {
    if (!raw || typeof raw !== 'object') return null;
    const accessToken = String(raw.accessToken || raw.access_token || '').trim();
    const refreshToken = String(raw.refreshToken || raw.refresh_token || '').trim();
    if (!accessToken) return null;
    const jwt = parseJwtPayload(accessToken) || {};
    const expiresAtMs = Number(
      raw.expiresAtMs ||
      (raw.expires_at ? Number(raw.expires_at) * 1000 : 0) ||
      (raw.expires_in ? Date.now() + Number(raw.expires_in) * 1000 : 0) ||
      (jwt.exp ? Number(jwt.exp) * 1000 : Date.now() + 3600000)
    );
    const userObj = raw.user || {};
    const userId = String(raw.userId || userObj.id || jwt.sub || '').trim();
    const email = String(raw.email || userObj.email || jwt.email || '').trim().toLowerCase();
    const displayName = String(
      raw.displayName || userObj.user_metadata?.full_name || userObj.user_metadata?.name || jwt.user_metadata?.full_name || ''
    ).trim();
    const photoUrl = String(
      raw.photoUrl || userObj.user_metadata?.avatar_url || userObj.user_metadata?.picture || jwt.user_metadata?.avatar_url || ''
    ).trim();
    return {
      accessToken,
      refreshToken,
      expiresAtMs,
      userId,
      email,
      displayName,
      photoUrl,
    };
  }

  function loadSession() {
    const nowMs = Date.now();
    if (memorySession && memorySession.accessToken && memorySession.expiresAtMs - nowMs > 60000) {
      return memorySession;
    }
    let best = (memorySession && memorySession.accessToken) ? memorySession : null;
    if (hasNativeBridge() && typeof global.AndroidBridge.getSupabaseSessionJson === 'function') {
      try {
        const raw = global.AndroidBridge.getSupabaseSessionJson();
        if (raw) {
          const norm = normalizeSession(JSON.parse(raw));
          if (norm && (!best || norm.expiresAtMs >= best.expiresAtMs)) {
            best = norm;
          }
        }
      } catch (_) {}
    }
    const stored = safeGetStorage(STORAGE_SESSION_KEY);
    if (stored) {
      try {
        const norm = normalizeSession(JSON.parse(stored));
        if (norm && (!best || norm.expiresAtMs >= best.expiresAtMs)) {
          best = norm;
        }
      } catch (_) {}
    }
    if (best) {
      memorySession = best;
      return best;
    }
    return null;
  }

  function isJwtToken(tok) {
    return typeof tok === 'string' && tok.split('.').length === 3;
  }

  function persistSession(sess) {
    const prevUid = memorySession?.userId || '';
    memorySession = sess ? normalizeSession(sess) : null;
    const nextUid = memorySession?.userId || '';
    if (!memorySession) {
      safeSetStorage(STORAGE_SESSION_KEY, '');
      if (hasNativeBridge() && typeof global.AndroidBridge.clearSupabaseSession === 'function') {
        try { global.AndroidBridge.clearSupabaseSession(); } catch (_) {}
      }
      emitAuthState();
      if (prevUid) reconnectRealtimeForAuthChange();
      return null;
    }
    const json = JSON.stringify(memorySession);
    safeSetStorage(STORAGE_SESSION_KEY, json);
    if (hasNativeBridge() && typeof global.AndroidBridge.saveSupabaseSessionJson === 'function') {
      try { global.AndroidBridge.saveSupabaseSessionJson(json); } catch (_) {}
    }
    emitAuthState();
    if (prevUid !== nextUid) reconnectRealtimeForAuthChange();
    else pushRealtimeAccessToken(memorySession.accessToken);
    return memorySession;
  }

  function consumeOAuthHashIfPresent() {
    try {
      const hash = String(global.location?.hash || '');
      if (!hash || (!hash.includes('access_token=') && !hash.includes('error_description='))) return null;
      const params = new URLSearchParams(hash.replace(/^#/, ''));
      const errDesc = params.get('error_description') || params.get('error');
      if (errDesc) {
        console.warn('Supabase OAuth error:', errDesc);
        return { error: errDesc };
      }
      const accessToken = params.get('access_token');
      if (!accessToken) return null;
      const sess = persistSession({
        access_token: accessToken,
        refresh_token: params.get('refresh_token') || '',
        expires_in: Number(params.get('expires_in') || 3600),
      });
      try {
        global.history.replaceState(null, '', global.location.pathname + global.location.search);
      } catch (_) {}
      return sess;
    } catch (_) {
      return null;
    }
  }

  function toCompatUser(sess) {
    if (!sess) return null;
    return {
      uid: sess.userId,
      email: sess.email,
      displayName: sess.displayName,
      photoURL: sess.photoUrl,
      isAnonymous: false,
      emailVerified: true,
      getIdToken: async (forceRefresh) => {
        const tok = await getValidAccessToken(Boolean(forceRefresh));
        return tok || '';
      },
      providerData: [{
        providerId: 'google.com',
        uid: sess.userId,
        email: sess.email,
        displayName: sess.displayName,
        photoURL: sess.photoUrl,
      }],
    };
  }

  function emitAuthState() {
    const u = toCompatUser(loadSession());
    authListeners.forEach((cb) => {
      try { cb(u); } catch (_) {}
    });
  }

  async function refreshAccessToken() {
    const sess = loadSession();
    const cfg = getConfig();
    if (!sess || !sess.refreshToken || !cfg.url || !cfg.publishableKey) return null;
    if (refreshPromise) return refreshPromise;
    refreshPromise = (async () => {
      try {
        const resp = await fetch(`${cfg.url}/auth/v1/token?grant_type=refresh_token`, {
          method: 'POST',
          headers: {
            'apikey': cfg.publishableKey,
            'Content-Type': 'application/json',
          },
          body: JSON.stringify({ refresh_token: sess.refreshToken }),
        });
        if (!resp.ok) return null;
        const json = await resp.json();
        return persistSession({
          access_token: json.access_token,
          refresh_token: json.refresh_token || sess.refreshToken,
          expires_in: json.expires_in || 3600,
          user: json.user,
        });
      } catch (_) {
        return null;
      } finally {
        refreshPromise = null;
      }
    })();
    return refreshPromise;
  }

  async function getValidAccessToken(forceRefresh = false) {
    const sess = loadSession();
    if (!sess) return '';
    if (!forceRefresh && sess.expiresAtMs - Date.now() > 60000) return sess.accessToken;
    const refreshed = await refreshAccessToken();
    return refreshed ? refreshed.accessToken : (sess.expiresAtMs > Date.now() ? sess.accessToken : '');
  }

  function startGoogleOAuth(redirectTo) {
    const cfg = getConfig();
    if (!cfg.url) throw new Error('Supabase URL belum dikonfigurasi.');
    const target = redirectTo || (global.location.href.split('#')[0]);
    const authUrl = `${cfg.url}/auth/v1/authorize?provider=google&redirect_to=${encodeURIComponent(target)}`;
    global.location.href = authUrl;
  }

  async function signOut() {
    const sess = loadSession();
    const cfg = getConfig();
    if (sess && sess.accessToken && cfg.url && cfg.publishableKey) {
      try {
        await fetch(`${cfg.url}/auth/v1/logout`, {
          method: 'POST',
          headers: {
            'apikey': cfg.publishableKey,
            'Authorization': `Bearer ${sess.accessToken}`,
          },
        });
      } catch (_) {}
    }
    persistSession(null);
  }

  async function diagnoseAdminStatus() {
    const cfg = getConfig();
    if (!cfg.url || !cfg.url.startsWith('https://')) {
      return { ok: false, reason: 'invalid_url', email: '', detail: 'URL Supabase tidak valid.' };
    }
    if (!cfg.publishableKey) {
      return { ok: false, reason: 'no_key', email: '', detail: 'Publishable Key belum diisi.' };
    }
    const keyInfo = inspectApiKey(cfg.publishableKey);
    if (keyInfo.isSecretKey) {
      return {
        ok: false,
        reason: 'secret_key_in_browser',
        email: loadSession()?.email || '',
        detail: 'Anda memasukkan Secret Key / service_role. Browser wajib memakai Publishable Key (sb_publishable_...) atau anon public.',
      };
    }
    const sess = loadSession();
    if (!sess) {
      return { ok: false, reason: 'no_session', email: '', detail: 'Belum login Google Admin.' };
    }
    const tok = await getValidAccessToken();
    if (!tok) {
      return {
        ok: false,
        reason: 'token_expired',
        email: sess.email || '',
        detail: 'Sesi login Google sudah kedaluwarsa. Klik Masuk Google Admin lagi.',
      };
    }
    try {
      const res = await restFetch('rpc/is_admin', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: '{}',
        noRetry: true,
        noAnonFallback: true,
      }, 9000);
      if (res === true) {
        return { ok: true, reason: 'admin', email: sess.email || '', detail: '' };
      }
      return {
        ok: false,
        reason: 'not_admin',
        email: sess.email || '',
        detail: 'Email tidak terdaftar di tabel public.admin_users atau login bukan via Google.',
      };
    } catch (err) {
      const st = Number(err?.httpStatus || 0);
      const msg = String(err?.message || '');
      const low = msg.toLowerCase();
      if (low.includes('secret api key') || low.includes('forbidden use of secret')) {
        return { ok: false, reason: 'secret_key_in_browser', email: sess.email || '', httpStatus: st, detail: msg };
      }
      if ((st === 401 || st === 403) && (low.includes('api key') || low.includes('apikey'))) {
        return { ok: false, reason: 'invalid_api_key', email: sess.email || '', httpStatus: st, detail: msg };
      }
      if (st === 401 || /jwt|expired|session_not_found|session from session_id|invalid claim|bad_jwt/i.test(low)) {
        return { ok: false, reason: 'jwt_invalid', email: sess.email || '', httpStatus: st, detail: msg };
      }
      if (st === 404 || err?.pgCode === 'PGRST202' || low.includes('could not find the function')) {
        return { ok: false, reason: 'missing_rpc', email: sess.email || '', httpStatus: st, detail: msg };
      }
      if (!st) {
        return { ok: false, reason: 'network_error', email: sess.email || '', httpStatus: 0, detail: msg };
      }
      return { ok: false, reason: 'rpc_error', email: sess.email || '', httpStatus: st, detail: msg };
    }
  }

  async function checkIsAdmin() {
    const diag = await diagnoseAdminStatus().catch(() => ({ ok: false }));
    return Boolean(diag && diag.ok);
  }

  async function linkAuthUidBestEffort(email) {
    const sess = loadSession();
    const targetEmail = String(email || sess?.email || '').trim().toLowerCase();
    if (!sess?.userId || !targetEmail) return;
    const tok = await getValidAccessToken();
    if (!tok) return;
    const cfg = getConfig();
    const hdr = {
      'apikey': cfg.publishableKey,
      'Authorization': `Bearer ${tok}`,
      'Content-Type': 'application/json',
      'Prefer': 'return=minimal',
    };
    for (const tbl of ['drivers', 'passengers', 'merchants']) {
      try {
        await fetch(`${cfg.url}/rest/v1/${tbl}?email=ilike.${encodeURIComponent(targetEmail)}&auth_uid=is.null`, {
          method: 'PATCH',
          headers: hdr,
          body: JSON.stringify({ auth_uid: sess.userId }),
        });
      } catch (_) {}
    }
  }

  // -------------------------------------------------------------------------
  // LOW-LEVEL REST / RPC / STORAGE
  // -------------------------------------------------------------------------
  async function apiHeaders(extra = {}, requireAuth = false) {
    const cfg = getConfig();
    const tok = await getValidAccessToken();
    const validTok = isJwtToken(tok) ? tok : '';
    const fallbackBearer = (!requireAuth && isJwtToken(cfg.publishableKey)) ? cfg.publishableKey : '';
    const authBearer = validTok || fallbackBearer;
    const hdr = {
      'apikey': cfg.publishableKey,
      ...extra,
    };
    if (authBearer) hdr['Authorization'] = `Bearer ${authBearer}`;
    return hdr;
  }

  function extractTableFromRestPath(path) {
    return String(path || '').split('?')[0].split('/')[0].trim() || 'unknown';
  }

  async function restFetch(path, options = {}, timeoutMs = 9000) {
    const cfg = getConfig();
    if (!cfg.url || !cfg.publishableKey) {
      throw new Error('Konfigurasi Supabase (URL / Publishable Key) belum diatur.');
    }
    const tableName = extractTableFromRestPath(path);
    const maxAttempts = options.noRetry ? 1 : 3;
    let refreshedAuthOnce = false;
    let anonFallbackUsed = false;

    for (let attempt = 0; attempt < maxAttempts; attempt++) {
      const hdr = anonFallbackUsed
        ? (() => {
            const h = { 'apikey': cfg.publishableKey, ...(options.headers || {}) };
            if (isJwtToken(cfg.publishableKey)) h['Authorization'] = `Bearer ${cfg.publishableKey}`;
            return h;
          })()
        : await apiHeaders(options.headers || {});
      const ac = typeof AbortController !== 'undefined' ? new AbortController() : null;
      const tid = ac ? setTimeout(() => { try { ac.abort(); } catch (_) {} }, timeoutMs) : null;
      try {
        const resp = await fetch(`${cfg.url}/rest/v1/${path}`, {
          ...options,
          headers: hdr,
          signal: ac ? ac.signal : undefined,
          cache: 'no-store',
        });
        if (!resp.ok) {
          let msg = `Supabase HTTP ${resp.status}`;
          let pgCode = '';
          let pgDetails = '';
          let pgHint = '';
          try {
            const errBody = await resp.json();
            pgCode = String(errBody?.code || '');
            pgDetails = String(errBody?.details || '');
            pgHint = String(errBody?.hint || '');
            if (errBody?.message) msg = errBody.message;
            else if (pgHint) msg = pgHint;
          } catch (_) {}

          const methodUpper = String(options.method || 'GET').toUpperCase();
          const isRlsMsg = pgCode === '42501' || /row-level security/i.test(msg);
          if ((resp.status === 401 || resp.status === 403 || isRlsMsg) && !refreshedAuthOnce && loadSession()?.refreshToken) {
            refreshedAuthOnce = true;
            const renewed = await refreshAccessToken().catch(() => null);
            if (renewed?.accessToken) continue;
          }

          const isStaleJwtMsg = /jwt|expired|session_not_found|session from session_id|invalid claim|bad_jwt/i.test(msg)
            && !/api key|apikey|secret/i.test(msg);
          if (resp.status === 401 && isStaleJwtMsg && methodUpper === 'GET' && !options.noAnonFallback && !anonFallbackUsed && attempt < maxAttempts - 1) {
            anonFallbackUsed = true;
            continue;
          }

          const isRetryableHttp = resp.status === 408 || resp.status === 429 || (resp.status >= 500 && resp.status <= 599);
          if (isRetryableHttp && attempt < maxAttempts - 1) {
            await new Promise(r => setTimeout(r, 320 * (attempt + 1)));
            continue;
          }

          const isPerm = resp.status === 401 || resp.status === 403 || isRlsMsg || /permission denied/i.test(msg);
          if (isPerm) {
            console.error(`[Supabase Permission Error][table=${tableName}][HTTP ${resp.status}][code=${pgCode || '-'}] ${msg}${pgHint ? ' | hint: ' + pgHint : ''}`);
          }
          let finalMsg = isPerm && !msg.toLowerCase().includes(tableName.toLowerCase())
            ? `${msg} (table: ${tableName})`
            : msg;
          if (isPerm && isRlsMsg && methodUpper !== 'GET' && (tableName === 'merchants' || tableName === 'food_menus')) {
            finalMsg = `${finalMsg} — Sesi Google akun Merchant tidak cocok atau sudah kedaluwarsa. Silakan Logout lalu Login ulang menggunakan Akun Google gerai Anda.`;
          }
          const err = new Error(finalMsg);
          err.httpStatus = resp.status;
          err.table = tableName;
          err.pgCode = pgCode;
          err.pgDetails = pgDetails;
          err.isPermissionError = isPerm;
          throw err;
        }
        if (resp.status === 204) return null;
        const text = await resp.text();
        return text ? JSON.parse(text) : null;
      } catch (err) {
        const isTransientNet = !err?.httpStatus && (err?.name === 'AbortError' || err instanceof TypeError || /failed to fetch|network|timeout|load failed/i.test(String(err?.message || '')));
        if (isTransientNet && attempt < maxAttempts - 1) {
          await new Promise(r => setTimeout(r, 350 * (attempt + 1)));
          continue;
        }
        if (err && !err.table) err.table = tableName;
        throw err;
      } finally {
        if (tid) clearTimeout(tid);
      }
    }
  }

  async function rpc(fnName, args = {}, timeoutMs = 10000) {
    return await restFetch(`rpc/${encodeURIComponent(fnName)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(args || {}),
    }, timeoutMs);
  }

  // Storage helpers with signed URL cache
  const signedUrlCache = new Map(); // path -> { url, expMs }

  function sanitizeStorageSegment(s) {
    return String(s || 'item').replace(/[^a-zA-Z0-9._-]/g, '_').slice(0, 80);
  }

  function dataUrlToBlob(dataUrl) {
    const m = String(dataUrl || '').match(/^data:(image\/(?:jpeg|jpg|png|webp|gif));base64,([A-Za-z0-9+/=\s]+)$/i);
    if (!m) return null;
    const mimeRaw = m[1].toLowerCase();
    const mime = mimeRaw === 'image/jpg' ? 'image/jpeg' : mimeRaw;
    const ext = mime === 'image/png' ? 'png' : mime === 'image/webp' ? 'webp' : mime === 'image/gif' ? 'gif' : 'jpg';
    const bin = atob(m[2].replace(/\s+/g, ''));
    const arr = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
    return { blob: new Blob([arr], { type: mime }), mime, ext };
  }

  function getJwtSubjectIfValid(tok) {
    if (!isJwtToken(tok)) return '';
    const payload = parseJwtPayload(tok);
    if (!payload) return '';
    if (payload.exp && Number(payload.exp) * 1000 <= Date.now() + 5000) return '';
    return String(payload.sub || '').trim();
  }

  async function uploadDataUrl(dataUrl, bucket, objectPath, opts = {}) {
    const parsed = dataUrlToBlob(dataUrl);
    if (!parsed) throw new Error('Format data gambar tidak valid untuk diunggah.');
    const cfg = getConfig();
    if (!cfg.url || !cfg.publishableKey) {
      throw new Error('Konfigurasi server penyimpanan (Supabase URL / Key) belum lengkap.');
    }
    const cleanPath = String(objectPath || '').replace(/^\/+/, '');
    const baseFullPath = cleanPath.endsWith(`.${parsed.ext}`) ? cleanPath : `${cleanPath}.${parsed.ext}`;
    const useUpsertInitial = opts.upsert !== false;
    let activePath = baseFullPath;
    let useUpsert = useUpsertInitial;
    let refreshedOnce = false;
    let triedAnonPublicFallback = false;

    for (let attempt = 0; attempt < 3; attempt++) {
      const tok = await getValidAccessToken(false);
      const jwtSub = getJwtSubjectIfValid(tok);
      const pathParts = activePath.split('/');
      const firstSeg = pathParts[0] || '';
      const isUuidPrefix = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(firstSeg);
      const isKnownBucketPrefix = isUuidPrefix || firstSeg === 'anon' || firstSeg === 'pax';
      const restPath = pathParts.slice(1).join('/');
      const targetRelPath = isKnownBucketPrefix ? restPath : activePath;

      if (bucket === PUBLIC_BUCKET && isUuidPrefix && restPath && jwtSub !== firstSeg) {
        activePath = jwtSub ? `${jwtSub}/${restPath}` : `anon/${restPath}`;
      }

      const bearer = jwtSub ? tok : (isJwtToken(cfg.publishableKey) ? cfg.publishableKey : '');
      const hdr = {
        'apikey': cfg.publishableKey,
        'Content-Type': parsed.mime,
        'cache-control': bucket === PUBLIC_BUCKET ? '31536000' : '3600',
      };
      if (useUpsert) hdr['x-upsert'] = 'true';
      if (bearer && !(bucket === PUBLIC_BUCKET && activePath.startsWith('anon/'))) {
        hdr['Authorization'] = `Bearer ${bearer}`;
      } else if (isJwtToken(cfg.publishableKey)) {
        hdr['Authorization'] = `Bearer ${cfg.publishableKey}`;
      }
      const ac = typeof AbortController !== 'undefined' ? new AbortController() : null;
      const tid = ac ? setTimeout(() => { try { ac.abort(); } catch (_) {} }, 25000) : null;
      try {
        const resp = await fetch(`${cfg.url}/storage/v1/object/${bucket}/${activePath}`, {
          method: 'POST',
          headers: hdr,
          body: parsed.blob,
          signal: ac ? ac.signal : undefined,
        });
        if (!resp.ok) {
          const txt = await resp.text().catch(() => '');
          let errMsg = txt;
          try {
            const j = txt ? JSON.parse(txt) : null;
            if (j && (j.message || j.error)) errMsg = j.message || j.error;
          } catch (_) {}
          const isRlsErr = (resp.status === 400 || resp.status === 403) && /row-level security|unauthorized|policy/i.test(String(errMsg || ''));
          if ((resp.status === 401 || isRlsErr) && !refreshedOnce && loadSession()?.refreshToken) {
            refreshedOnce = true;
            const renewed = await refreshAccessToken().catch(() => null);
            if (renewed?.accessToken) {
              const newSub = getJwtSubjectIfValid(renewed.accessToken);
              if (bucket === PUBLIC_BUCKET && newSub && targetRelPath) {
                activePath = `${newSub}/${targetRelPath}`;
              }
              continue;
            }
          }
          if (isRlsErr && bucket === PUBLIC_BUCKET && !triedAnonPublicFallback && targetRelPath && firstSeg !== 'anon') {
            triedAnonPublicFallback = true;
            useUpsert = false;
            activePath = `anon/${targetRelPath}`;
            continue;
          }
          const detail = String(errMsg || resp.statusText || 'Unknown error').slice(0, 140);
          throw new Error(`Upload foto gagal [HTTP ${resp.status}] (${bucket}/${activePath}): ${detail}`);
        }
        const rawText = await resp.text().catch(() => '');
        if (rawText) {
          try {
            const resJson = JSON.parse(rawText);
            if (resJson && resJson.error) {
              throw new Error(`Upload foto ditolak (${bucket}): ${resJson.message || resJson.error}`);
            }
          } catch (parseErr) {
            if (parseErr?.message?.startsWith('Upload foto ditolak')) throw parseErr;
          }
        }
        if (bucket === PUBLIC_BUCKET) {
          return `${cfg.url}/storage/v1/object/public/${PUBLIC_BUCKET}/${activePath}`;
        }
        return activePath;
      } catch (err) {
        if (err?.name === 'AbortError') {
          throw new Error('Upload foto timeout (koneksi lambat). Silakan coba lagi.');
        }
        if (err instanceof TypeError && /failed to fetch|network/i.test(String(err.message || ''))) {
          throw new Error('Upload foto gagal karena jaringan/CORS terblokir. Periksa koneksi internet Anda.');
        }
        throw err;
      } finally {
        if (tid) clearTimeout(tid);
      }
    }
  }

  function encodeObjectPathSegments(p) {
    return String(p || '')
      .split('/')
      .filter((seg) => seg.length > 0)
      .map((seg) => {
        try { return encodeURIComponent(decodeURIComponent(seg)); } catch (_) { return encodeURIComponent(seg); }
      })
      .join('/');
  }

  function isExpiredSupabaseSignedUrl(val) {
    if (typeof val !== 'string') return false;
    const s = val.trim();
    if (!s.includes('/storage/v1/object/sign/')) return false;
    const m = s.match(/[?&]token=([^&#]+)/i);
    if (!m) return true;
    try {
      const payload = parseJwtPayload(decodeURIComponent(m[1]));
      if (!payload || !payload.exp) return false;
      return (Number(payload.exp) * 1000) <= (Date.now() + 60000);
    } catch (_) {
      return false;
    }
  }

  function extractPrivateStorageObjectPath(val, fieldName = '') {
    if (typeof val !== 'string') return '';
    const s = val.trim();
    if (!s || s.startsWith('data:') || s.startsWith('blob:')) return '';
    if (s.startsWith('sb-private://')) {
      return s.slice('sb-private://'.length).replace(/^\/+/, '');
    }
    if (/^https?:\/\//i.test(s)) {
      const m = s.match(/\/storage\/v1\/object\/(?:sign|public|authenticated)\/gageh-private\/([^?#]+)/i);
      if (m && m[1]) {
        try { return decodeURIComponent(m[1]).replace(/^\/+/, ''); } catch (_) { return m[1].replace(/^\/+/, ''); }
      }
      return '';
    }
    if (s.startsWith(`${PRIVATE_BUCKET}/`)) {
      return s.slice(PRIVATE_BUCKET.length + 1).replace(/^\/+/, '');
    }
    const clean = s.replace(/^\/+/, '');
    const hasPrivatePrefix = PRIVATE_PATH_PREFIXES.some((p) => p !== 'sb-private://' && clean.startsWith(p));
    const hasPrivateSegment = clean.includes('/orders/') || clean.includes('/topups/') || clean.includes('/proof') || clean.includes('/messages/') || clean.includes('/order_messages/');
    if (hasPrivatePrefix || isUuidPrefix(clean)) {
      if (PRIVATE_FIELD_RE.test(fieldName) || hasPrivateSegment || clean.startsWith('migrated/') || clean.startsWith('topups/') || clean.startsWith('orders/') || clean.startsWith('order_messages/')) {
        return clean;
      }
    }
    return '';
  }

  function invalidateSignedUrl(val) {
    const cleanPath = extractPrivateStorageObjectPath(val, 'proof');
    if (cleanPath) signedUrlCache.delete(cleanPath);
  }

  function normalizeStoredProofPath(rawVal, currentVal) {
    const fromRaw = extractPrivateStorageObjectPath(rawVal, 'proof');
    if (fromRaw) return fromRaw;
    if (typeof rawVal === 'string' && rawVal.trim() && !rawVal.includes('/sign/')) return rawVal.trim();
    const fromCur = extractPrivateStorageObjectPath(currentVal, 'proof');
    if (fromCur) return fromCur;
    if (typeof currentVal === 'string' && currentVal.trim() && !currentVal.includes('/sign/')) return currentVal.trim();
    return null;
  }

  async function signPrivatePath(objectPath, expiresIn = 3600, opts = {}) {
    const rawStr = String(objectPath || '').trim();
    if (!rawStr) return '';
    if (rawStr.startsWith('data:image/')) return rawStr;
    const extracted = extractPrivateStorageObjectPath(rawStr, 'proof');
    const cleanPath = extracted || (/^https?:\/\//i.test(rawStr) ? '' : rawStr.replace(/^\/+/, '').replace(/^sb-private:\/\//, ''));
    if (!cleanPath) {
      if (/^https?:\/\//i.test(rawStr) && !rawStr.includes(`/object/sign/${PRIVATE_BUCKET}/`) && !rawStr.includes(`/object/public/${PRIVATE_BUCKET}/`)) {
        return rawStr;
      }
      return '';
    }
    const forceRefresh = Boolean(opts && opts.forceRefresh);
    if (!forceRefresh) {
      const cached = signedUrlCache.get(cleanPath);
      if (cached && cached.expMs > Date.now() + 60000) return cached.url;
    } else {
      signedUrlCache.delete(cleanPath);
    }
    const cfg = getConfig();
    if (!cfg.url || !cfg.publishableKey) return '';
    const encodedPath = encodeObjectPathSegments(cleanPath);
    const trySignOnce = async (bearerToken) => {
      const ac = typeof AbortController !== 'undefined' ? new AbortController() : null;
      const tid = ac ? setTimeout(() => { try { ac.abort(); } catch (_) {} }, 9000) : null;
      try {
        const signHeaders = {
          'apikey': cfg.publishableKey,
          'Content-Type': 'application/json',
        };
        if (bearerToken) signHeaders['Authorization'] = `Bearer ${bearerToken}`;
        const resp = await fetch(`${cfg.url}/storage/v1/object/sign/${PRIVATE_BUCKET}/${encodedPath}`, {
          method: 'POST',
          headers: signHeaders,
          body: JSON.stringify({ expiresIn }),
          signal: ac ? ac.signal : undefined,
        });
        if (!resp.ok) return { ok: false, status: resp.status, url: '' };
        const rawText = await resp.text().catch(() => '');
        if (!rawText) return { ok: false, status: resp.status, url: '' };
        const json = JSON.parse(rawText);
        const signedPath = String(json?.signedURL || json?.signedUrl || '');
        if (!signedPath) return { ok: false, status: resp.status, url: '' };
        const fullUrl = signedPath.startsWith('http')
          ? signedPath
          : `${cfg.url}/storage/v1${signedPath.startsWith('/') ? '' : '/'}${signedPath}`;
        signedUrlCache.set(cleanPath, { url: fullUrl, expMs: Date.now() + (expiresIn - 120) * 1000 });
        return { ok: true, status: resp.status, url: fullUrl };
      } catch (_) {
        return { ok: false, status: 0, url: '' };
      } finally {
        if (tid) clearTimeout(tid);
      }
    };

    const tok = await getValidAccessToken();
    const userBearer = isJwtToken(tok) ? tok : '';
    const anonBearer = isJwtToken(cfg.publishableKey) ? cfg.publishableKey : '';
    let res = await trySignOnce(userBearer || anonBearer);
    if (res.ok && res.url) return res.url;

    // Bila token JWT kedaluwarsa, refresh sekali lalu coba ulang
    if ((res.status === 401 || res.status === 403 || res.status === 400) && loadSession()?.refreshToken) {
      const renewed = await refreshAccessToken().catch(() => null);
      if (renewed?.accessToken && isJwtToken(renewed.accessToken) && renewed.accessToken !== userBearer) {
        res = await trySignOnce(renewed.accessToken);
        if (res.ok && res.url) return res.url;
      }
    }
    // Fallback terakhir dengan kunci anon/publishable jika objek berada di folder publik-order/pax/anon/topups
    if (anonBearer && anonBearer !== userBearer) {
      res = await trySignOnce(anonBearer);
      if (res.ok && res.url) return res.url;
    }
    return '';
  }

  function looksLikePrivateStoragePath(val, fieldName = '') {
    if (typeof val !== 'string') return false;
    const s = val.trim();
    if (!s || s.startsWith('data:') || s.startsWith('blob:')) return false;
    if (/^https?:\/\//i.test(s)) {
      if (/\/storage\/v1\/object\/(?:public|authenticated)\/gageh-private\//i.test(s)) return true;
      if (/\/storage\/v1\/object\/sign\/gageh-private\//i.test(s) && isExpiredSupabaseSignedUrl(s)) return true;
      return false;
    }
    return Boolean(extractPrivateStorageObjectPath(s, fieldName));
  }

  async function resolveMediaUrl(val, fieldName = '', opts = {}) {
    if (typeof val !== 'string') return '';
    const s = val.trim();
    if (!s) return '';
    if (s.startsWith('data:image/')) return s;
    const forceRefresh = Boolean(opts && opts.forceRefresh);
    const privPath = extractPrivateStorageObjectPath(s, fieldName);
    if (privPath && (forceRefresh || looksLikePrivateStoragePath(s, fieldName))) {
      const signed = await signPrivatePath(privPath, 3600, { forceRefresh });
      if (signed) return signed;
      return '';
    }
    if (/^https?:\/\//i.test(s)) return s;
    if (PRIVATE_FIELD_RE.test(fieldName)) {
      const signed = await signPrivatePath(s, 3600, { forceRefresh });
      if (signed) return signed;
      return '';
    }
    return s;
  }

  async function scrubDataUrlsForWrite(table, docId, obj, prefix = '', uploadDedup = new Map()) {
    if (obj === null || obj === undefined) return obj;
    if (typeof obj === 'string') {
      if (obj.startsWith('data:image/')) {
        if (uploadDedup.has(obj)) return uploadDedup.get(obj);
        const tok = await getValidAccessToken().catch(() => '');
        const jwtSub = getJwtSubjectIfValid(tok);
        const sensitive = PRIVATE_FIELD_RE.test(prefix) || table === 'topups' || table === 'order_messages' || (table === 'orders' && /proof|bukti/i.test(prefix));
        const folder = jwtSub || (sensitive ? 'pax' : 'anon');
        const bucket = sensitive ? PRIVATE_BUCKET : PUBLIC_BUCKET;
        const cleanField = sanitizeStorageSegment(prefix || 'img');
        const randSuffix = Math.random().toString(36).slice(2, 6);
        const path = `${folder}/${sanitizeStorageSegment(table)}/${sanitizeStorageSegment(docId)}/${cleanField}_${Date.now()}_${randSuffix}`;
        const uploaded = await uploadDataUrl(obj, bucket, path, { upsert: false });
        uploadDedup.set(obj, uploaded);
        return uploaded;
      }
      return obj;
    }
    if (Array.isArray(obj)) {
      const out = [];
      for (let i = 0; i < obj.length; i++) {
        out.push(await scrubDataUrlsForWrite(table, docId, obj[i], `${prefix}_${i}`, uploadDedup));
      }
      return out;
    }
    if (typeof obj === 'object' && obj.constructor === Object) {
      const out = {};
      for (const [k, v] of Object.entries(obj)) {
        out[k] = await scrubDataUrlsForWrite(table, docId, v, prefix ? `${prefix}_${k}` : k, uploadDedup);
      }
      return out;
    }
    return obj;
  }

  async function hydratePrivateMediaInDoc(table, doc) {
    if (!doc || typeof doc !== 'object') return doc;
    const targets = [];
    if (table === 'topups') {
      const fallbackTopup = doc.proofImage || doc.proofUrl || doc.buktiTransfer || doc.transferProof || doc.proof_path || '';
      if (fallbackTopup && !doc.proofImage) doc.proofImage = fallbackTopup;
      targets.push('proofImage', 'proof_path', 'proofUrl', 'buktiTransfer', 'transferProof');
    }
    if (table === 'orders') {
      const buyerRaw = doc.buyerPaymentProofUrl || doc.buyer_payment_proof_path || '';
      if (buyerRaw && !doc.buyerPaymentProofUrl) doc.buyerPaymentProofUrl = buyerRaw;
      const merchRaw = doc.adminToMerchantProofUrl || doc.admin_to_merchant_proof_path || (doc.forwardedPaymentProofUrl && doc.forwardedPaymentProofUrl !== doc.buyerPaymentProofUrl ? doc.forwardedPaymentProofUrl : '');
      if (merchRaw && !doc.adminToMerchantProofUrl) doc.adminToMerchantProofUrl = merchRaw;
      if (merchRaw && !doc.forwardedPaymentProofUrl) doc.forwardedPaymentProofUrl = merchRaw;
      targets.push('buyerPaymentProofUrl', 'adminToMerchantProofUrl', 'forwardedPaymentProofUrl', 'buyer_payment_proof_path', 'admin_to_merchant_proof_path');
    }
    if (table === 'order_messages') targets.push('image', 'imageData', 'imageUrl', 'photo', 'photoUrl', 'mediaUrl', 'image_path');
    if (table === 'drivers' || table === 'merchants') targets.push('ktpPhoto', 'simPhoto', 'stnkPhoto');
    await Promise.all(targets.map(async (f) => {
      const val = doc[f];
      if (!val || typeof val !== 'string') return;
      const privPath = extractPrivateStorageObjectPath(val, f);
      if (privPath && !doc[`__raw_${f}`]) {
        doc[`__raw_${f}`] = privPath;
      }
      if (looksLikePrivateStoragePath(val, f)) {
        const signed = await signPrivatePath(privPath || val);
        if (signed) {
          doc[`__raw_${f}`] = privPath || val;
          doc[f] = signed;
        }
      }
    }));
    // Sinkronkan URL signed yang sudah berhasil antar alias field
    if (table === 'topups') {
      const best = doc.proofImage || doc.proofUrl || doc.proof_path || '';
      if (best && !doc.proofImage) doc.proofImage = best;
      const bestRaw = doc.__raw_proofImage || doc.__raw_proofUrl || doc.__raw_proof_path || '';
      if (bestRaw && !doc.__raw_proofImage) doc.__raw_proofImage = bestRaw;
    }
    if (table === 'orders') {
      if (doc.adminToMerchantProofUrl && doc.forwardedPaymentProofUrl && extractPrivateStorageObjectPath(doc.adminToMerchantProofUrl, 'proof') === extractPrivateStorageObjectPath(doc.forwardedPaymentProofUrl, 'proof')) {
        if (/^https?:\/\//i.test(doc.adminToMerchantProofUrl) && !/^https?:\/\//i.test(doc.forwardedPaymentProofUrl)) {
          doc.forwardedPaymentProofUrl = doc.adminToMerchantProofUrl;
        }
      }
    }
    return doc;
  }

  // -------------------------------------------------------------------------
  // FIELD VALUE SENTINELS & PATH HELPERS
  // -------------------------------------------------------------------------
  const SENTINEL_KEY = '__sbFv';

  const FieldValue = {
    serverTimestamp: () => ({ [SENTINEL_KEY]: 'serverTimestamp' }),
    delete: () => ({ [SENTINEL_KEY]: 'delete' }),
    increment: (n) => ({ [SENTINEL_KEY]: 'increment', n: Number(n) || 0 }),
    arrayUnion: (...els) => ({ [SENTINEL_KEY]: 'arrayUnion', els }),
    arrayRemove: (...els) => ({ [SENTINEL_KEY]: 'arrayRemove', els }),
  };

  function makeTimestamp(ms) {
    const t = Number.isFinite(Number(ms)) ? Number(ms) : Date.now();
    return {
      seconds: Math.floor(t / 1000),
      nanoseconds: (t % 1000) * 1e6,
      toMillis: () => t,
      toDate: () => new Date(t),
      valueOf: () => t,
    };
  }
  const Timestamp = {
    now: () => makeTimestamp(Date.now()),
    fromMillis: (ms) => makeTimestamp(ms),
    fromDate: (d) => makeTimestamp(d instanceof Date ? d.getTime() : Date.now()),
  };

  function setDotPath(target, path, value) {
    const parts = String(path || '').split('.');
    let cur = target;
    for (let i = 0; i < parts.length - 1; i++) {
      const k = parts[i];
      if (!cur[k] || typeof cur[k] !== 'object' || Array.isArray(cur[k])) cur[k] = {};
      cur = cur[k];
    }
    const leaf = parts[parts.length - 1];
    applySentinelValue(cur, leaf, value);
  }

  function applySentinelValue(obj, key, val) {
    if (val && typeof val === 'object' && val[SENTINEL_KEY]) {
      const kind = val[SENTINEL_KEY];
      if (kind === 'serverTimestamp') obj[key] = Date.now();
      else if (kind === 'delete') delete obj[key];
      else if (kind === 'increment') obj[key] = (Number(obj[key]) || 0) + val.n;
      else if (kind === 'arrayUnion') {
        const base = Array.isArray(obj[key]) ? obj[key].slice() : [];
        val.els.forEach((e) => {
          const sig = JSON.stringify(e);
          if (!base.some(x => JSON.stringify(x) === sig)) base.push(e);
        });
        obj[key] = base;
      } else if (kind === 'arrayRemove') {
        const rem = new Set(val.els.map(e => JSON.stringify(e)));
        obj[key] = (Array.isArray(obj[key]) ? obj[key] : []).filter(x => !rem.has(JSON.stringify(x)));
      }
      return;
    }
    if (val && typeof val === 'object' && typeof val.toMillis === 'function') {
      obj[key] = val.toMillis();
      return;
    }
    if (val instanceof Date) {
      obj[key] = val.getTime();
      return;
    }
    if (Array.isArray(val)) {
      obj[key] = val.map((v) => {
        if (v && typeof v === 'object' && v[SENTINEL_KEY] === 'serverTimestamp') return Date.now();
        if (v && typeof v === 'object' && typeof v.toMillis === 'function') return v.toMillis();
        return v;
      });
      return;
    }
    if (val && typeof val === 'object' && val.constructor === Object) {
      const merged = (obj[key] && typeof obj[key] === 'object' && !Array.isArray(obj[key])) ? { ...obj[key] } : {};
      for (const [k, v] of Object.entries(val)) applySentinelValue(merged, k, v);
      obj[key] = merged;
      return;
    }
    obj[key] = val;
  }

  function mergeDocData(base, patch, merge = true) {
    const out = merge && base && typeof base === 'object' ? JSON.parse(JSON.stringify(base)) : {};
    if (!patch || typeof patch !== 'object') return out;
    for (const [k, v] of Object.entries(patch)) {
      if (k.includes('.')) setDotPath(out, k, v);
      else applySentinelValue(out, k, v);
    }
    return out;
  }

  function getByPath(obj, fieldPath) {
    if (!obj || !fieldPath) return undefined;
    if (fieldPath === '__name__') return obj.id;
    const parts = String(fieldPath).split('.');
    let cur = obj;
    for (const p of parts) {
      if (cur === null || cur === undefined || typeof cur !== 'object') return undefined;
      cur = cur[p];
    }
    return cur;
  }

  // -------------------------------------------------------------------------
  // COLLECTION / PATH MAPPING & ROW <-> DOC HYDRATION
  // -------------------------------------------------------------------------
  function parseFirestorePath(rawPath) {
    const segs = String(rawPath || '').replace(/^\/+|\/+$/g, '').split('/').filter(Boolean);
    if (segs.length === 0) return { table: '', docId: '', parentCol: '', parentId: '' };
    if (segs[0] === 'orders' && segs[2] === 'messages') {
      return { table: 'order_messages', docId: segs[3] || '', parentCol: 'orders', parentId: segs[1] || '' };
    }
    if (segs[0] === 'calls' && (segs[2] === 'candidates' || segs[2] === 'callerCandidates' || segs[2] === 'calleeCandidates')) {
      const bucket = segs[2] === 'candidates' ? '' : segs[2];
      return { table: 'call_candidates', docId: segs[3] || '', parentCol: 'calls', parentId: segs[1] || '', candidateBucket: bucket };
    }
    if (segs[0] === 'device_locations') {
      return { table: 'account_locations', docId: segs[1] || '', parentCol: '', parentId: '' };
    }
    return { table: segs[0], docId: segs[1] || '', parentCol: '', parentId: '' };
  }

  function toIso(v) {
    if (!v) return new Date().toISOString();
    if (typeof v === 'string' && !Number.isNaN(Date.parse(v))) return new Date(v).toISOString();
    const n = Number(v);
    if (Number.isFinite(n) && n > 0) return new Date(n < 1e12 ? n * 1000 : n).toISOString();
    return new Date().toISOString();
  }

  function toMs(v) {
    if (!v) return 0;
    if (typeof v === 'number' && Number.isFinite(v)) return v < 1e12 ? v * 1000 : v;
    if (typeof v === 'string') {
      const t = Date.parse(v);
      return Number.isNaN(t) ? 0 : t;
    }
    if (typeof v?.toMillis === 'function') return v.toMillis();
    return 0;
  }

  function parseLooseBalance(v) {
    if (typeof v === 'number' && Number.isFinite(v)) return v;
    if (typeof v === 'string') {
      const cleaned = v.replace(/[^\d-]/g, '');
      const n = Number(cleaned);
      return Number.isFinite(n) ? n : 0;
    }
    return 0;
  }

  function mapRowToDoc(table, row) {
    if (!row || typeof row !== 'object') return null;
    let rawData = row.data;
    if (typeof rawData === 'string') {
      try { rawData = JSON.parse(rawData); } catch (_) { rawData = null; }
    }
    const d = (rawData && typeof rawData === 'object' && !Array.isArray(rawData)) ? { ...rawData } : {};
    d.id = row.id || d.id || '';
    if (table === 'drivers') {
      const rowStatusLower = String(row.status || '').trim().toLowerCase();
      const dataStatusLower = String(d.status || '').trim().toLowerCase();
      if (row.email && !d.email) d.email = row.email;
      const resolvedName = String(d.name || d.fullName || d.driverName || row.name || '').trim();
      if (resolvedName) d.name = resolvedName;
      const resolvedPhone = String(d.wa || d.phone || d.no_hp || row.phone || '').trim();
      if (resolvedPhone) {
        if (!d.phone) d.phone = resolvedPhone;
        if (!d.wa) d.wa = resolvedPhone;
      }
      if (!d.plat) {
        const resolvedPlat = String(d.plate || d.no_pol || d.nopol || '').trim().toUpperCase();
        if (resolvedPlat) d.plat = resolvedPlat;
      }
      if (!d.vehicle) {
        const resolvedVehicle = String(d.vehicleType || d.vehicle_type || d.armada || '').trim();
        if (resolvedVehicle) d.vehicle = resolvedVehicle;
      }
      const isDrvSusp = Boolean(
        d.isSuspended === true || String(d.isSuspended).toLowerCase() === 'true' ||
        d.suspended === true || String(d.suspended).toLowerCase() === 'true' ||
        d.suspendedByAdmin === true || String(d.suspendedByAdmin).toLowerCase() === 'true' ||
        rowStatusLower === 'suspended' || rowStatusLower === 'suspend' ||
        String(d.server || row.server || '').trim().toUpperCase() === 'SUSPEND'
      );
      if (row.status !== undefined && row.status !== null && row.status !== '') {
        d.rowStatus = row.status;
        // Jangan timpa status 'online' dari JSONB dengan status kolom 'active'
        if (isDrvSusp) {
          d.isSuspended = true;
          d.status = 'suspended';
        } else if (dataStatusLower !== 'online' || rowStatusLower === 'deleted') {
          d.status = row.status;
        }
      } else if (isDrvSusp) {
        d.isSuspended = true;
        d.status = 'suspended';
      }
      if (d.activationStatus === undefined && d.activation_status !== undefined) {
        d.activationStatus = d.activation_status;
      }
      if (d.isActivated === undefined && d.is_activated !== undefined) {
        d.isActivated = Boolean(d.is_activated);
      }
      const actLower = String(d.activationStatus || '').trim().toLowerCase();
      if (!isDrvSusp && actLower !== 'pending' && actLower !== 'rejected') {
        if (actLower === 'approved' || actLower === 'active' || rowStatusLower === 'active' || rowStatusLower === 'approved' || dataStatusLower === 'active' || dataStatusLower === 'approved') {
          if (d.isActivated !== true) d.isActivated = true;
          if (!d.activationStatus) d.activationStatus = 'approved';
        }
      }
      if (row.is_online !== undefined && row.is_online !== null) {
        d.isOnline = Boolean(row.is_online);
        d.is_online = d.isOnline;
      } else if (d.isOnline === undefined && d.is_online !== undefined) {
        d.isOnline = Boolean(d.is_online);
      } else if (d.isOnline === undefined && dataStatusLower === 'online') {
        d.isOnline = true;
        d.is_online = true;
      }
      const rawSrv = d.server_id || d.server || row.server_id || row.server || '';
      if (rawSrv) {
        const cleanSrv = String(rawSrv).replace(/^server\s+/i, '').trim();
        d.server = cleanSrv;
        d.server_id = cleanSrv.toLowerCase();
      }
      const seenMs = toMs(d.lastSeen || d.last_seen || row.updated_at);
      if (seenMs > 0) {
        if (!d.lastSeen) d.lastSeen = seenMs;
        if (!d.last_seen) d.last_seen = seenMs;
      }
      if (row.balance !== undefined && row.balance !== null) {
        d.balance = parseLooseBalance(row.balance);
      } else if (d.balance !== undefined && d.balance !== null) {
        d.balance = parseLooseBalance(d.balance);
      } else if (d.saldo !== undefined && d.saldo !== null) {
        d.balance = parseLooseBalance(d.saldo);
      }
      if (row.suspended_balance !== undefined) d.suspendedBalance = parseLooseBalance(row.suspended_balance);
      const reuploadPending = Boolean(d.formalPhotoReuploadRequested === true && !String(d.formalPhoto || '').trim());
      if (reuploadPending) {
        d.formalPhoto = '';
        d.formal_photo = '';
        d.photoUrl = '';
        d.photo_url = '';
        d.photo = '';
        d.hasFormalPhotoCached = false;
      } else {
        const anyPhoto = row.photo_url || d.formalPhoto || d.formal_photo || d.photoUrl || d.photo_url || d.photo || '';
        if (anyPhoto) {
          if (row.photo_url) {
            d.photo = d.photo || row.photo_url;
            d.photoUrl = d.photoUrl || row.photo_url;
            d.formalPhoto = d.formalPhoto || row.photo_url;
          } else if (!d.formalPhoto) {
            d.formalPhoto = anyPhoto;
          }
          if (anyPhoto !== '[CACHED_PHOTO]' || d.hasFormalPhotoCached) {
            d.hasFormalPhotoCached = true;
          }
        }
      }
      if (row.fcm_token) d.fcmToken = row.fcm_token;
      if (row.auth_uid) d.authUid = row.auth_uid;
    } else if (table === 'passengers') {
      const pRowStatusLower = String(row.status || '').trim().toLowerCase();
      if (row.email && !d.email) d.email = row.email;
      if (row.name && !d.name) d.name = row.name;
      if (row.phone && !d.phone && !d.wa) d.phone = row.phone;
      const isPaxSusp = Boolean(
        d.isSuspended === true || String(d.isSuspended).toLowerCase() === 'true' ||
        d.suspended === true || String(d.suspended).toLowerCase() === 'true' ||
        d.suspendedByAdmin === true || String(d.suspendedByAdmin).toLowerCase() === 'true' ||
        pRowStatusLower === 'suspended' || pRowStatusLower === 'suspend' ||
        String(d.server || '').trim().toUpperCase() === 'SUSPEND'
      );
      if (row.status !== undefined) {
        d.rowStatus = row.status;
        d.status = isPaxSusp ? 'suspended' : row.status;
      }
      if (isPaxSusp) {
        d.isSuspended = true;
        d.status = 'suspended';
      }
      if (row.photo_url) { d.photo = d.photo || row.photo_url; d.photoUrl = d.photoUrl || row.photo_url; }
      if (row.fcm_token) d.fcmToken = row.fcm_token;
      if (row.auth_uid) d.authUid = row.auth_uid;
    } else if (table === 'merchants') {
      const mRowStatusLower = String(row.status || '').trim().toLowerCase();
      const mDataStatusLower = String(d.status || '').trim().toLowerCase();
      if (row.email && !d.email) d.email = row.email;
      if (row.name && !d.name) d.name = row.name;
      if (row.store_name && !d.storeName && !d.merchantName) { d.storeName = row.store_name; d.merchantName = row.store_name; }
      if (row.phone && !d.phone && !d.wa) d.phone = row.phone;
      const isMerchSusp = Boolean(
        d.isSuspended === true || String(d.isSuspended).toLowerCase() === 'true' ||
        d.suspended === true || String(d.suspended).toLowerCase() === 'true' ||
        d.suspendedByAdmin === true || String(d.suspendedByAdmin).toLowerCase() === 'true' ||
        mRowStatusLower === 'suspended' || mRowStatusLower === 'suspend' ||
        String(d.server || '').trim().toUpperCase() === 'SUSPEND'
      );
      if (row.status !== undefined && row.status !== null && row.status !== '') {
        d.rowStatus = row.status;
        d.status = isMerchSusp ? 'suspended' : row.status;
      }
      if (isMerchSusp) {
        d.isSuspended = true;
        d.status = 'suspended';
      }
      if (d.activationStatus === undefined && d.activation_status !== undefined) {
        d.activationStatus = d.activation_status;
      }
      if (d.isActivated === undefined && d.is_activated !== undefined) {
        d.isActivated = Boolean(d.is_activated);
      }
      const mActLower = String(d.activationStatus || '').trim().toLowerCase();
      if (!isMerchSusp && mActLower !== 'pending' && mActLower !== 'rejected' && mRowStatusLower !== 'deleted' && mRowStatusLower !== 'rejected') {
        if (mActLower === 'approved' || mActLower === 'active' || mRowStatusLower === 'active' || mRowStatusLower === 'approved' || mDataStatusLower === 'active' || mDataStatusLower === 'approved' || d.isActivated === true) {
          d.isActivated = true;
          if (!d.activationStatus) d.activationStatus = 'approved';
        }
      }
      if (row.is_online !== undefined && row.is_online !== null) {
        d.isOnline = Boolean(row.is_online);
        d.is_online = d.isOnline;
      } else if (d.isOnline === undefined && d.is_online !== undefined) {
        d.isOnline = Boolean(d.is_online);
        d.is_online = d.isOnline;
      }
      if (row.balance !== undefined && row.balance !== null) {
        d.balance = parseLooseBalance(row.balance);
      } else if (d.balance !== undefined && d.balance !== null) {
        d.balance = parseLooseBalance(d.balance);
      } else if (d.saldo !== undefined && d.saldo !== null) {
        d.balance = parseLooseBalance(d.saldo);
      }
      if (row.suspended_balance !== undefined && row.suspended_balance !== null) d.suspendedBalance = parseLooseBalance(row.suspended_balance);
      if (row.owner_photo_url) { d.ownerPhoto = d.ownerPhoto || row.owner_photo_url; d.photo = d.photo || row.owner_photo_url; }
      if (row.store_front_photo_url) { d.storeFrontPhoto = d.storeFrontPhoto || row.store_front_photo_url; d.frontPhoto = d.frontPhoto || row.store_front_photo_url; }
      if (row.store_side_photo_url) { d.storeSidePhoto = d.storeSidePhoto || row.store_side_photo_url; d.sidePhoto = d.sidePhoto || row.store_side_photo_url; }
      if (row.fcm_token) d.fcmToken = row.fcm_token;
      if (row.auth_uid) d.authUid = row.auth_uid;
    } else if (table === 'food_menus') {
      d.docId = d.docId || row.id;
      if (row.merchant_id) d.merchantId = row.merchant_id;
      if (row.name !== undefined && !d.name) d.name = row.name;
      if (row.category !== undefined && !d.category) d.category = row.category;
      if (row.price !== undefined) d.price = Number(row.price) || 0;
      if (row.description !== undefined && !d.description) d.description = row.description;
      if (row.status !== undefined) d.status = row.status;
      const fmRowSt = String(row.status || '').trim().toLowerCase();
      const fmApprSt = String(d.approvalStatus || '').trim().toLowerCase();
      if (fmRowSt === 'deleted') {
        d.deletedByAdmin = true;
      } else if (fmRowSt === 'rejected') {
        d.approvalStatus = 'rejected';
      } else if (fmRowSt === 'approved') {
        d.approvalStatus = 'approved';
      } else if (fmRowSt === 'pending' && fmApprSt === 'approved') {
        // Legacy row whose SQL status column was not backfilled yet
        d.status = 'approved';
      } else if (fmRowSt === 'pending') {
        d.approvalStatus = 'pending';
      } else if (['approved', 'rejected', 'pending'].includes(fmApprSt)) {
        d.status = fmApprSt;
      }
      if (row.is_available !== undefined) {
        d.isAvailable = Boolean(row.is_available);
        d.is_available = d.isAvailable;
      }
      if (Array.isArray(row.photo_urls) && row.photo_urls.length) d.photos = row.photo_urls;
    } else if (table === 'orders') {
      d.trxId = d.trxId || row.id;
      if (row.service_type && !d.serviceType) d.serviceType = row.service_type;
      if (row.status !== undefined) d.status = row.status;
      if (row.passenger_id) { d.passengerId = d.passengerId || row.passenger_id; d.paxId = d.paxId || row.passenger_id; }
      else if (d.passenger_id && !d.paxId) { d.paxId = d.passenger_id; d.passengerId = d.passengerId || d.passenger_id; }
      if (row.driver_id !== undefined && row.driver_id !== null && String(row.driver_id).trim() !== '') d.driverId = row.driver_id;
      else if (row.driver_id === null && String(row.status || '').trim().toLowerCase() === 'searching') d.driverId = null;
      else if (!d.driverId && d.driver_id && String(d.driver_id).trim() !== '') d.driverId = d.driver_id;
      if (row.merchant_id !== undefined && row.merchant_id !== null && String(row.merchant_id).trim() !== '') d.merchantId = row.merchant_id;
      else if (!d.merchantId && d.merchant_id && String(d.merchant_id).trim() !== '') d.merchantId = d.merchant_id;
      if (row.target_driver_id !== undefined && row.target_driver_id !== null && String(row.target_driver_id).trim() !== '') d.targetDriverId = row.target_driver_id;
      else if (row.target_driver_id === null) d.targetDriverId = null;
      if (row.total_price !== undefined && d.totalPrice === undefined) d.totalPrice = Number(row.total_price) || 0;
      if (row.buyer_payment_proof_path && (!d.buyerPaymentProofUrl || isExpiredSupabaseSignedUrl(d.buyerPaymentProofUrl))) {
        d.buyerPaymentProofUrl = row.buyer_payment_proof_path;
      }
      if (row.buyer_payment_proof_path && !d.buyer_payment_proof_path) d.buyer_payment_proof_path = row.buyer_payment_proof_path;
      if (row.admin_to_merchant_proof_path && (!d.adminToMerchantProofUrl || isExpiredSupabaseSignedUrl(d.adminToMerchantProofUrl))) {
        d.adminToMerchantProofUrl = row.admin_to_merchant_proof_path;
      }
      if (row.admin_to_merchant_proof_path && (!d.forwardedPaymentProofUrl || isExpiredSupabaseSignedUrl(d.forwardedPaymentProofUrl))) {
        d.forwardedPaymentProofUrl = row.admin_to_merchant_proof_path;
      }
      if (row.admin_to_merchant_proof_path && !d.admin_to_merchant_proof_path) d.admin_to_merchant_proof_path = row.admin_to_merchant_proof_path;
    } else if (table === 'order_messages') {
      if (row.order_id) d.orderId = row.order_id;
      if (row.sender_id && !d.senderId) d.senderId = row.sender_id;
      if (row.sender_role && !d.senderRole) d.senderRole = row.sender_role;
      if (row.text !== undefined && !d.text) d.text = row.text;
      if (row.image_path) {
        if (!d.image && !d.imageUrl) d.image = row.image_path;
        if (!d.imageData) d.imageData = row.image_path;
      }
    } else if (table === 'topups') {
      d.trxId = d.trxId || row.id;
      if (row.account_role) d.accountRole = row.account_role;
      if (row.account_id) {
        d.accountId = row.account_id;
        if (row.account_role === 'merchant') d.merchantId = d.merchantId || row.account_id;
        else d.driverId = d.driverId || row.account_id;
      }
      if (row.account_name && !d.accountName) d.accountName = row.account_name;
      if (row.amount !== undefined) d.amount = Number(row.amount) || 0;
      const topupProofFallback = row.proof_path || d.proofUrl || d.buktiTransfer || d.transferProof || '';
      if (topupProofFallback && (!d.proofImage || isExpiredSupabaseSignedUrl(d.proofImage))) d.proofImage = topupProofFallback;
      if (row.proof_path && !d.proof_path) d.proof_path = row.proof_path;
      if (row.status !== undefined) d.status = row.status;
      if (row.reject_reason && !d.rejectReason) d.rejectReason = row.reject_reason;
    } else if (table === 'account_locations' || table === 'device_locations') {
      if (row.account_role && !d.role) d.role = row.account_role;
      if (row.lat !== null && row.lat !== undefined) d.lat = Number(row.lat);
      if (row.lng !== null && row.lng !== undefined) d.lng = Number(row.lng);
    } else if (table === 'users') {
      if (row.email && !d.email) d.email = row.email;
      if (row.name && !d.name) d.name = row.name;
      if (row.phone && !d.phone && !d.wa) d.phone = row.phone;
      if (row.role && !d.role) d.role = row.role;
      if (row.status !== undefined) d.status = row.status;
      if (row.photo_url) { d.photo = d.photo || row.photo_url; d.photoUrl = d.photoUrl || row.photo_url; }
      if (row.fcm_token) d.fcmToken = row.fcm_token;
      if (row.auth_uid) d.authUid = row.auth_uid;
    } else if (table === 'cs_reports') {
      d.ticketId = d.ticketId || row.id;
      if (row.account_id && !d.accountId) d.accountId = row.account_id;
      if (row.account_role && !d.accountRole) d.accountRole = row.account_role;
      if (row.status !== undefined) d.status = row.status;
    } else if (table === 'status_notifications') {
      if (row.target_id && !d.targetId) d.targetId = row.target_id;
      if (row.target_role && !d.targetRole) d.targetRole = row.target_role;
      if (row.is_read !== undefined) d.isRead = Boolean(row.is_read);
    } else if (table === 'calls') {
      if (row.caller_id && !d.callerId) d.callerId = row.caller_id;
      if (row.callee_id) {
        if (!d.calleeId) d.calleeId = row.callee_id;
        if (!d.receiverId) d.receiverId = row.callee_id;
      }
      if (row.status !== undefined) d.status = row.status;
    } else if (table === 'call_candidates') {
      if (row.call_id) d.callId = row.call_id;
      if (row.sender_id && !d.senderId) d.senderId = row.sender_id;
    }
    if (row.updated_at && !d.updatedAt) d.updatedAt = toMs(row.updated_at);
    if (row.created_at && !d.createdAt) d.createdAt = toMs(row.created_at);
    return d;
  }

  function mapDocToRow(table, id, docData, extraMeta = {}) {
    const d = { ...(docData || {}) };
    const sess = loadSession();
    const nowIso = new Date().toISOString();
    const cleanEmail = (e) => {
      const s = String(e || '').trim().toLowerCase();
      return s || null;
    };
    if (table === 'drivers') {
      const onlineBool = Boolean(d.isOnline ?? d.is_online ?? false);
      const seenMs = toMs(d.lastSeen || d.last_seen || d.updatedAt || nowIso) || Date.now();
      d.isOnline = onlineBool;
      d.is_online = onlineBool;
      if (d.server !== undefined && d.server !== null) {
        d.server = String(d.server).replace(/^server\s+/i, '').trim();
        d.server_id = d.server.toLowerCase();
      } else if (d.server_id !== undefined && d.server_id !== null) {
        d.server_id = String(d.server_id).replace(/^server\s+/i, '').trim().toLowerCase();
        d.server = d.server_id;
      }
      d.lastSeen = seenMs;
      d.last_seen = seenMs;
      d.updatedAt = toMs(d.updatedAt || d.updated_at || nowIso) || seenMs;
      d.updated_at = toIso(d.updatedAt);
      const safeName = String(d.name || d.fullName || d.driverName || '').trim();
      if (safeName) {
        d.name = safeName;
        if (!d.fullName) d.fullName = safeName;
      }
      const safePhone = String(d.wa || d.phone || d.no_hp || '').trim();
      if (safePhone) {
        if (!d.wa) d.wa = safePhone;
        if (!d.phone) d.phone = safePhone;
      }
      const explicitClearDrvPhoto = Boolean(
        d.formalPhotoReuploadRequested === true ||
        (Object.prototype.hasOwnProperty.call(d, 'formalPhoto') && d.formalPhoto === '' && !d.photoUrl && !d.photo)
      );
      if (explicitClearDrvPhoto && !String(d.formalPhoto || '').trim()) {
        d.formalPhoto = '';
        d.formal_photo = '';
        d.photoUrl = '';
        d.photo_url = '';
        d.photo = '';
        d.hasFormalPhotoCached = false;
      }
      const safeStatus = String(d.status || (d.isActivated ? 'active' : (d.rowStatus || 'pending'))).trim() || 'pending';
      const row = {
        id,
        email: cleanEmail(d.email),
        name: safeName,
        phone: safePhone || null,
        status: safeStatus,
        is_online: onlineBool,
        balance: Math.round(parseLooseBalance(d.balance)),
        suspended_balance: Math.round(parseLooseBalance(d.suspendedBalance)),
        photo_url: explicitClearDrvPhoto && !String(d.formalPhoto || '').trim() ? null : (d.photoUrl || d.formalPhoto || d.photo || null),
        fcm_token: d.fcmToken || d.fcm_token || null,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
      const drvMail = cleanEmail(d.email);
      const sessMail = cleanEmail(sess?.email);
      if (d.authUid || (sess?.userId && drvMail && sessMail && drvMail === sessMail)) row.auth_uid = d.authUid || sess.userId;
      return row;
    }
    if (table === 'passengers') {
      const safeName = String(d.name || d.fullName || '').trim();
      if (safeName) d.name = safeName;
      const row = {
        id,
        email: cleanEmail(d.email),
        name: safeName,
        phone: d.phone || d.wa || d.no_hp || null,
        status: String(d.status || d.rowStatus || 'active'),
        photo_url: d.photoUrl || d.photo || null,
        fcm_token: d.fcmToken || d.fcm_token || null,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
      const paxMail = cleanEmail(d.email);
      const sessMail = cleanEmail(sess?.email);
      if (d.authUid || (sess?.userId && paxMail && sessMail && paxMail === sessMail)) row.auth_uid = d.authUid || sess.userId;
      return row;
    }
    if (table === 'merchants') {
      const mActLower = String(d.activationStatus || '').trim().toLowerCase();
      const mDelFlag = Boolean(d.deletedByAdmin === true || String(d.status || '').trim().toLowerCase() === 'deleted');
      const mSuspFlag = Boolean(d.isSuspended === true || d.suspended === true || d.suspendedByAdmin === true || String(d.server || '').trim().toUpperCase() === 'SUSPEND');
      let mSafeStatus = 'pending';
      if (mSuspFlag || mDelFlag) {
        mSafeStatus = 'deleted';
      } else if (mActLower === 'rejected') {
        mSafeStatus = 'rejected';
      } else if (mActLower === 'approved' || mActLower === 'active' || d.isActivated === true) {
        mSafeStatus = 'active';
      } else {
        mSafeStatus = String(d.status || d.rowStatus || 'pending').trim().toLowerCase() || 'pending';
      }
      const mOnlineBool = Boolean(d.isOnline ?? d.is_online ?? false);
      d.isOnline = mOnlineBool;
      d.is_online = mOnlineBool;
      d.status = mSafeStatus;
      const row = {
        id,
        email: cleanEmail(d.email),
        name: String(d.ownerName || d.name || '').trim(),
        store_name: String(d.storeName || d.merchantName || d.name || '').trim(),
        phone: d.phone || d.wa || d.no_hp || null,
        status: mSafeStatus,
        is_online: mOnlineBool,
        balance: Math.round(parseLooseBalance(d.balance)),
        suspended_balance: Math.round(parseLooseBalance(d.suspendedBalance)),
        owner_photo_url: d.ownerPhoto || d.photo || null,
        store_front_photo_url: d.storeFrontPhoto || d.frontPhoto || null,
        store_side_photo_url: d.storeSidePhoto || d.sidePhoto || null,
        fcm_token: d.fcmToken || d.fcm_token || null,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
      const mMail = cleanEmail(d.email);
      const sessMail = cleanEmail(sess?.email);
      if (mDelFlag && !mSuspFlag) {
        row.auth_uid = null;
      } else if (Object.prototype.hasOwnProperty.call(d, 'authUid') && d.authUid === null) {
        row.auth_uid = null;
      } else if (d.authUid || (sess?.userId && mMail && sessMail && mMail === sessMail)) {
        row.auth_uid = d.authUid || sess.userId;
      }
      return row;
    }
    if (table === 'food_menus') {
      const photos = Array.isArray(d.photos) ? d.photos : (Array.isArray(d.images) ? d.images : []);
      const fmDel = Boolean(d.deletedByAdmin === true || String(d.status || '').trim().toLowerCase() === 'deleted');
      const fmAppr = String(d.approvalStatus || '').trim().toLowerCase();
      const fmSt = fmDel
        ? 'deleted'
        : (['approved', 'rejected', 'pending'].includes(fmAppr)
          ? fmAppr
          : (String(d.status || 'pending').trim().toLowerCase() || 'pending'));
      if (['approved', 'rejected', 'pending'].includes(fmSt)) {
        d.approvalStatus = fmSt;
      }
      d.status = fmSt;
      return {
        id,
        merchant_id: String(d.merchantId || d.merchant_id || ''),
        name: String(d.name || d.title || ''),
        category: String(d.category || ''),
        price: Math.round(Number(d.price) || 0),
        description: String(d.description || d.desc || ''),
        status: fmSt,
        is_available: Boolean(d.isAvailable ?? d.available ?? true),
        photo_urls: photos,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
    }
    if (table === 'orders') {
      const buyerStored = normalizeStoredProofPath(
        d.__raw_buyerPaymentProofUrl || d.__raw_buyer_payment_proof_path,
        d.buyerPaymentProofUrl || d.buyer_payment_proof_path
      );
      const adminMerchStored = normalizeStoredProofPath(
        d.__raw_adminToMerchantProofUrl || d.__raw_forwardedPaymentProofUrl || d.__raw_admin_to_merchant_proof_path,
        d.adminToMerchantProofUrl || (d.forwardedPaymentProofUrl && d.forwardedPaymentProofUrl !== d.buyerPaymentProofUrl ? d.forwardedPaymentProofUrl : null) || d.admin_to_merchant_proof_path
      );
      if (buyerStored && typeof d.buyerPaymentProofUrl === 'string' && d.buyerPaymentProofUrl.includes('/sign/')) d.buyerPaymentProofUrl = buyerStored;
      if (adminMerchStored && typeof d.adminToMerchantProofUrl === 'string' && d.adminToMerchantProofUrl.includes('/sign/')) d.adminToMerchantProofUrl = adminMerchStored;
      if (adminMerchStored && typeof d.forwardedPaymentProofUrl === 'string' && d.forwardedPaymentProofUrl.includes('/sign/')) d.forwardedPaymentProofUrl = adminMerchStored;
      return {
        id,
        service_type: String(d.serviceType || d.service || 'ride'),
        status: String(d.status || 'pending'),
        passenger_id: d.passengerId || d.paxId || null,
        driver_id: d.driverId || null,
        merchant_id: d.merchantId || null,
        target_driver_id: d.targetDriverId || null,
        total_price: Math.round(Number(d.totalPrice ?? d.price ?? d.fare) || 0),
        buyer_payment_proof_path: buyerStored,
        admin_to_merchant_proof_path: adminMerchStored,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
    }
    if (table === 'order_messages') {
      const oid = extraMeta.parentId || d.orderId || '';
      const imgStored = normalizeStoredProofPath(
        d.__raw_imageData || d.__raw_image || d.__raw_imageUrl || d.__raw_image_path,
        d.imageData || d.image || d.imageUrl || d.image_path
      );
      if (imgStored && typeof d.imageData === 'string' && d.imageData.includes('/sign/')) d.imageData = imgStored;
      if (imgStored && typeof d.image === 'string' && d.image.includes('/sign/')) d.image = imgStored;
      if (imgStored && typeof d.imageUrl === 'string' && d.imageUrl.includes('/sign/')) d.imageUrl = imgStored;
      return {
        id: id.includes('__') ? id : `${oid}__${id}`,
        order_id: oid,
        sender_id: d.senderId || d.fromId || null,
        sender_role: d.senderRole || d.role || null,
        text: String(d.text || d.message || ''),
        image_path: imgStored,
        data: d,
        created_at: toIso(d.createdAt || d.timestamp || nowIso),
      };
    }
    if (table === 'topups') {
      const role = String(d.accountRole || '').toLowerCase() === 'merchant' || (!d.driverId && d.merchantId) ? 'merchant' : 'driver';
      const proofStored = normalizeStoredProofPath(d.__raw_proofImage || d.__raw_proof_path, d.proofImage || d.proofUrl || d.proof_path);
      if (proofStored && typeof d.proofImage === 'string' && d.proofImage.includes('/sign/')) d.proofImage = proofStored;
      if (proofStored && typeof d.proofUrl === 'string' && d.proofUrl.includes('/sign/')) d.proofUrl = proofStored;
      return {
        id,
        account_role: role,
        account_id: String(d.accountId || d.driverId || d.merchantId || ''),
        account_name: String(d.accountName || d.driverName || d.merchantName || ''),
        amount: Math.max(0, Math.round(Number(d.amount) || 0)),
        proof_path: proofStored,
        status: String(d.status || 'pending'),
        reject_reason: d.rejectReason || d.reason || null,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
    }
    if (table === 'account_locations' || table === 'device_locations') {
      return {
        id,
        account_role: d.role || d.accountRole || null,
        lat: Number.isFinite(Number(d.lat)) ? Number(d.lat) : null,
        lng: Number.isFinite(Number(d.lng)) ? Number(d.lng) : null,
        data: d,
        updated_at: toIso(d.updatedAt || d.timestamp || nowIso),
      };
    }
    if (table === 'users') {
      const row = {
        id,
        role: String(d.role || 'passenger'),
        email: cleanEmail(d.email),
        name: String(d.name || d.fullName || ''),
        phone: d.phone || d.wa || d.no_hp || null,
        status: String(d.status || 'active'),
        photo_url: d.photoUrl || d.photo || null,
        fcm_token: d.fcmToken || d.fcm_token || null,
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
      if (d.authUid || (sess?.userId && cleanEmail(d.email) === sess.email)) row.auth_uid = d.authUid || sess.userId;
      return row;
    }
    if (table === 'cs_reports') {
      return {
        id,
        account_id: d.accountId || d.userId || null,
        account_role: d.accountRole || d.role || null,
        status: String(d.status || 'open'),
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
    }
    if (table === 'app_config' || table === 'app_stats' || table === 'server_configs') {
      return { id, data: d, updated_at: toIso(d.updatedAt || nowIso) };
    }
    if (table === 'status_notifications') {
      return {
        id,
        target_id: d.targetId || d.accountId || d.userId || null,
        target_role: d.targetRole || d.role || null,
        is_read: Boolean(d.isRead ?? d.read ?? false),
        data: d,
        created_at: toIso(d.createdAt || nowIso),
      };
    }
    if (table === 'broadcasts') {
      return { id, data: d, created_at: toIso(d.createdAt || nowIso) };
    }
    if (table === 'deleted_accounts') {
      return { id, account_role: d.role || d.accountRole || null, data: d, deleted_at: toIso(d.deletedAt || nowIso) };
    }
    if (table === 'calls') {
      return {
        id,
        caller_id: d.callerId || null,
        callee_id: d.calleeId || d.receiverId || null,
        status: String(d.status || 'ringing'),
        data: d,
        updated_at: toIso(d.updatedAt || nowIso),
      };
    }
    if (table === 'call_candidates') {
      return {
        id,
        call_id: extraMeta.parentId || d.callId || '',
        sender_id: d.senderId || d.candidateRole || null,
        data: d,
        created_at: toIso(d.createdAt || nowIso),
      };
    }
    return { id, data: d };
  }

  // Strip internal __raw_* helper properties before sending to DB
  function stripRawKeys(obj) {
    if (!obj || typeof obj !== 'object') return obj;
    const out = {};
    for (const [k, v] of Object.entries(obj)) {
      if (k.startsWith('__raw_')) continue;
      out[k] = v;
    }
    return out;
  }

  // -------------------------------------------------------------------------
  // CRUD & QUERY ENGINE
  // -------------------------------------------------------------------------
  const COLUMN_MAP = {
    users: { email: 'email', status: 'status', role: 'role', authUid: 'auth_uid', fcmToken: 'fcm_token' },
    drivers: { email: 'email', status: 'status', isOnline: 'is_online', authUid: 'auth_uid', fcmToken: 'fcm_token' },
    passengers: { email: 'email', status: 'status', authUid: 'auth_uid', fcmToken: 'fcm_token' },
    merchants: { email: 'email', status: 'status', isOnline: 'is_online', authUid: 'auth_uid', fcmToken: 'fcm_token' },
    food_menus: { merchantId: 'merchant_id', status: 'status', isAvailable: 'is_available' },
    orders: { status: 'status', passengerId: 'passenger_id', paxId: 'passenger_id', driverId: 'driver_id', merchantId: 'merchant_id', targetDriverId: 'target_driver_id', serviceType: 'service_type' },
    order_messages: { orderId: 'order_id', senderId: 'sender_id' },
    topups: { status: 'status', accountRole: 'account_role', accountId: 'account_id', driverId: 'account_id', merchantId: 'account_id' },
    cs_reports: { status: 'status', accountId: 'account_id' },
    status_notifications: { targetId: 'target_id', targetRole: 'target_role', isRead: 'is_read' },
    calls: { callerId: 'caller_id', calleeId: 'callee_id', receiverId: 'callee_id', status: 'status' },
    call_candidates: { callId: 'call_id', senderId: 'sender_id' },
  };

  function buildPostgrestFilters(table, wheres = []) {
    const map = COLUMN_MAP[table] || {};
    const parts = [];
    for (const w of wheres) {
      const col = map[w.field];
      const val = w.value;
      if (table === 'food_menus' && w.field === 'approvalStatus' && w.op === '==' && typeof val === 'string' && String(val).trim().toLowerCase() === 'approved') {
        parts.push('or=(status.eq.approved,data->>approvalStatus.eq.approved)');
        continue;
      }
      if (col) {
        if (w.op === '==') {
          if (val === null) parts.push(`${col}=is.null`);
          else parts.push(`${col}=${col === 'email' ? 'ilike' : 'eq'}.${encodeURIComponent(String(val))}`);
        } else if (w.op === '!=') {
          parts.push(`${col}=neq.${encodeURIComponent(String(val))}`);
        } else if (w.op === 'in' && Array.isArray(val) && val.length) {
          parts.push(`${col}=in.(${val.map(x => encodeURIComponent(String(x))).join(',')})`);
        }
      } else {
        // Fallback filter inside jsonb `data`
        const safeField = String(w.field || '').replace(/[^a-zA-Z0-9_]/g, '');
        if (safeField && w.op === '==' && (typeof val === 'string' || typeof val === 'number' || typeof val === 'boolean')) {
          parts.push(`data->>${safeField}=${safeField === 'email' ? 'ilike' : 'eq'}.${encodeURIComponent(String(val))}`);
        }
      }
    }
    return parts;
  }

  function applyClientFiltersAndSort(docs, wheres = [], orders = [], lim = 0) {
    let out = docs.filter((d) => {
      for (const w of wheres) {
        const cur = getByPath(d, w.field);
        const val = w.value;
        if (w.op === '==') {
          if (String(w.field).toLowerCase() === 'email') {
            if (String(cur || '').toLowerCase() !== String(val || '').toLowerCase()) return false;
          } else if (cur !== val && !(cur == null && val == null)) return false;
        } else if (w.op === '!=') {
          if (cur === val) return false;
        } else if (w.op === '>') {
          if (!(Number(cur) > Number(val))) return false;
        } else if (w.op === '>=') {
          if (!(Number(cur) >= Number(val))) return false;
        } else if (w.op === '<') {
          if (!(Number(cur) < Number(val))) return false;
        } else if (w.op === '<=') {
          if (!(Number(cur) <= Number(val))) return false;
        } else if (w.op === 'in') {
          if (!Array.isArray(val) || !val.includes(cur)) return false;
        } else if (w.op === 'array-contains') {
          if (!Array.isArray(cur) || !cur.includes(val)) return false;
        }
      }
      return true;
    });
    if (orders.length > 0) {
      out = out.slice().sort((a, b) => {
        for (const o of orders) {
          const av = getByPath(a, o.field);
          const bv = getByPath(b, o.field);
          if (av === bv) continue;
          const an = Number(av), bn = Number(bv);
          let cmp = 0;
          if (!Number.isNaN(an) && !Number.isNaN(bn) && typeof av !== 'string' && typeof bv !== 'string') cmp = an - bn;
          else cmp = String(av ?? '').localeCompare(String(bv ?? ''));
          if (cmp !== 0) return o.dir === 'desc' ? -cmp : cmp;
        }
        return 0;
      });
    }
    if (lim > 0 && out.length > lim) out = out.slice(0, lim);
    return out;
  }

  const TABLE_ORDER_COL = {
    users: 'updated_at',
    drivers: 'updated_at',
    passengers: 'updated_at',
    merchants: 'updated_at',
    food_menus: 'updated_at',
    orders: 'updated_at',
    topups: 'updated_at',
    account_locations: 'updated_at',
    device_locations: 'updated_at',
    cs_reports: 'updated_at',
    app_config: 'updated_at',
    app_stats: 'updated_at',
    server_configs: 'updated_at',
    calls: 'updated_at',
    status_notifications: 'created_at',
    broadcasts: 'created_at',
    order_messages: 'created_at',
    call_candidates: 'created_at',
    deleted_accounts: 'deleted_at',
    admin_users: 'created_at',
  };

  function defaultOrderParam(table) {
    const col = TABLE_ORDER_COL[table];
    return col ? `order=${col}.desc` : '';
  }

  async function selectRaw(table, queryStr = '', timeoutMs = 9000) {
    if (!KNOWN_TABLES.has(table)) return [];
    let qs = String(queryStr || '').trim();
    if (!qs) qs = 'select=*';
    if (!/(^|&)order=/.test(qs)) {
      const ord = defaultOrderParam(table);
      if (ord) qs += `&${ord}`;
    }
    const rows = await restFetch(`${table}?${qs}`, { method: 'GET' }, timeoutMs);
    return Array.isArray(rows) ? rows : [];
  }

  async function getDocRaw(table, id, parentId = '') {
    if (!KNOWN_TABLES.has(table) || !id) return null;
    const targetId = (table === 'order_messages' && parentId && !id.includes('__')) ? `${parentId}__${id}` : id;
    const rows = await selectRaw(table, `id=eq.${encodeURIComponent(targetId)}&select=*&limit=1`, 7000);
    if (!rows.length) return null;
    const doc = mapRowToDoc(table, rows[0]);
    await hydratePrivateMediaInDoc(table, doc);
    return doc;
  }

  async function writeDocRaw(table, id, patchData, merge = true, parentId = '') {
    if (!KNOWN_TABLES.has(table)) return { id, data: patchData };
    const targetId = (table === 'order_messages' && parentId && !String(id).includes('__')) ? `${parentId}__${id}` : String(id);
    const isAccountTable = table === 'drivers' || table === 'merchants' || table === 'passengers';
    const isOrderTable = table === 'orders';
    const isCallTable = table === 'calls';
    const hasAccountIdentity = (obj) => {
      if (!obj || typeof obj !== 'object') return false;
      if (table === 'merchants') return Boolean(String(obj.storeName || obj.merchantName || obj.name || '').trim());
      return Boolean(String(obj.name || obj.fullName || obj.driverName || '').trim());
    };
    const hasOrderCore = (obj) => {
      if (!obj || typeof obj !== 'object') return false;
      const hasPax = Boolean(String(obj.paxId || obj.passengerId || obj.passenger_id || '').trim());
      const hasSvc = Boolean(String(obj.serviceType || obj.service_type || obj.service || '').trim());
      const hasLocOrPrice = Boolean(
        String(obj.pickup || obj.destination || '').trim() ||
        Number(obj.fare || obj.totalPrice || obj.foodSubtotal || 0) > 0 ||
        (Array.isArray(obj.foodItems) && obj.foodItems.length > 0)
      );
      return hasPax && hasSvc && hasLocOrPrice;
    };
    const isCandidateOnlyObj = (obj) => Boolean(
      obj && typeof obj === 'object' && obj.candidate &&
      !obj.offer && !obj.answer && !obj.callerId && !obj.receiverId && !obj.calleeId
    );
    if (isCallTable && isCandidateOnlyObj(patchData)) {
      console.warn('[SupabaseCompat blocked candidate write to calls table]', targetId);
      return patchData || {};
    }
    const hasCallCore = (obj) => Boolean(
      obj && typeof obj === 'object' &&
      (obj.offer || obj.answer || obj.callerId || obj.receiverId || obj.calleeId)
    );
    // Cegah overwrite destruktif pada baris order/calls oleh patch parsial (mis. update FCM token / status / ICE dengan merge=false)
    const effectiveMerge = (
      (isOrderTable && !merge && !hasOrderCore(patchData)) ||
      (isCallTable && !merge && !hasCallCore(patchData))
    ) ? true : Boolean(merge);
    if (isOrderTable && !merge && effectiveMerge) {
      console.warn('[SupabaseCompat forced merge=true for partial order write]', targetId, Object.keys(patchData || {}));
    }
    if (isCallTable && !merge && effectiveMerge) {
      console.warn('[SupabaseCompat forced merge=true for partial call write]', targetId, Object.keys(patchData || {}));
    }
    let existing = null;
    if (effectiveMerge) {
      try {
        existing = await getDocRaw(table, targetId, parentId);
        if (!existing && ((isAccountTable && !hasAccountIdentity(patchData)) || (isOrderTable && !hasOrderCore(patchData)))) {
          // Retry sekali untuk mencegah race tepat setelah registrasi / buat order
          await new Promise(r => setTimeout(r, 220));
          existing = await getDocRaw(table, targetId, parentId);
        }
      } catch (readErr) {
        // Jangan menimpa is_online/status/name/driver_id dengan default kosong saat pembacaan existing gagal sementara
        console.warn('[SupabaseCompat merge read failed]', table, targetId, readErr?.httpStatus || '', readErr?.message || readErr);
        if (isAccountTable || isOrderTable) {
          throw readErr;
        }
      }
    }
    const scrubbedPatch = await scrubDataUrlsForWrite(table, targetId, patchData);

    // PENTING: jika baris akun belum terbaca saat merge update parsial, JANGAN jalankan POST upsert
    // yang akan menimpa name/vehicle/plat/wa/status menjadi kosong/pending di Postgres.
    if (effectiveMerge && !existing && isAccountTable && !hasAccountIdentity(scrubbedPatch)) {
      const sparseCols = {};
      if (scrubbedPatch && typeof scrubbedPatch === 'object') {
        if (scrubbedPatch.isOnline !== undefined || scrubbedPatch.is_online !== undefined) {
          sparseCols.is_online = Boolean(scrubbedPatch.isOnline ?? scrubbedPatch.is_online);
        }
        if (scrubbedPatch.fcmToken || scrubbedPatch.fcm_token) {
          sparseCols.fcm_token = scrubbedPatch.fcmToken || scrubbedPatch.fcm_token;
        }
        if (scrubbedPatch.status) sparseCols.status = String(scrubbedPatch.status);
        sparseCols.updated_at = new Date().toISOString();
      }
      if (Object.keys(sparseCols).length > 0) {
        try {
          const sparsePath = `${table}?id=eq.${encodeURIComponent(targetId)}&select=id`;
          const sparseOpts = {
            method: 'PATCH',
            headers: {
              'Content-Type': 'application/json',
              'Prefer': 'return=representation',
            },
            body: JSON.stringify(sparseCols),
          };
          let patchedRows = await restFetch(sparsePath, sparseOpts, 10000);
          if (Array.isArray(patchedRows) && patchedRows.length === 0 && loadSession()?.refreshToken) {
            const renewed = await refreshAccessToken().catch(() => null);
            if (renewed?.accessToken) {
              patchedRows = await restFetch(sparsePath, sparseOpts, 10000);
            }
          }
          if (Array.isArray(patchedRows) && patchedRows.length === 0) {
            const rlsMsg = table === 'merchants'
              ? `Perubahan ditolak kebijakan keamanan (0 baris diperbarui, table: ${table}) — Sesi Google akun Merchant tidak cocok atau sudah kedaluwarsa. Silakan Logout lalu Login ulang menggunakan Akun Google gerai Anda.`
              : `Perubahan ditolak kebijakan keamanan (0 baris diperbarui, table: ${table}) — Sesi akun tidak cocok atau sudah kedaluwarsa. Silakan login ulang.`;
            const rlsErr = new Error(rlsMsg);
            rlsErr.httpStatus = 403;
            rlsErr.pgCode = '42501';
            rlsErr.isPermissionError = true;
            rlsErr.table = table;
            throw rlsErr;
          }
        } catch (sparseErr) {
          console.warn('[SupabaseCompat sparse patch failed]', table, targetId, sparseErr?.httpStatus || '', sparseErr?.message || sparseErr);
          if (sparseErr?.isPermissionError) throw sparseErr;
        }
      }
      console.warn('[SupabaseCompat skipped destructive upsert for partial account patch]', table, targetId);
      return scrubbedPatch || {};
    }

    // PENTING: jika baris order belum terbaca saat update parsial, JANGAN jalankan POST upsert
    // yang akan menghapus driver_id, passenger_id, status, service_type, total_price, dan data JSONB.
    if (effectiveMerge && !existing && isOrderTable && !hasOrderCore(scrubbedPatch)) {
      const sparseOrderCols = {};
      if (scrubbedPatch && typeof scrubbedPatch === 'object') {
        if (scrubbedPatch.status) sparseOrderCols.status = String(scrubbedPatch.status);
        if (scrubbedPatch.driverId !== undefined) sparseOrderCols.driver_id = scrubbedPatch.driverId || null;
        if (scrubbedPatch.targetDriverId !== undefined) sparseOrderCols.target_driver_id = scrubbedPatch.targetDriverId || null;
        if (scrubbedPatch.merchantId !== undefined && scrubbedPatch.merchantId) sparseOrderCols.merchant_id = scrubbedPatch.merchantId;
        if (scrubbedPatch.paxId || scrubbedPatch.passengerId) sparseOrderCols.passenger_id = scrubbedPatch.paxId || scrubbedPatch.passengerId;
        sparseOrderCols.updated_at = new Date().toISOString();
      }
      if (Object.keys(sparseOrderCols).length > 1) {
        try {
          const patchedOrd = await restFetch(`${table}?id=eq.${encodeURIComponent(targetId)}&select=id`, {
            method: 'PATCH',
            headers: {
              'Content-Type': 'application/json',
              'Prefer': 'return=representation',
            },
            body: JSON.stringify(sparseOrderCols),
          }, 10000);
          if (Array.isArray(patchedOrd) && patchedOrd.length === 0) {
            console.warn('[SupabaseCompat sparse order patch affected 0 rows]', table, targetId);
          }
        } catch (sparseOrdErr) {
          console.warn('[SupabaseCompat sparse order patch failed]', table, targetId, sparseOrdErr?.httpStatus || '', sparseOrdErr?.message || sparseOrdErr);
          if (sparseOrdErr?.isPermissionError) throw sparseOrdErr;
        }
      }
      console.warn('[SupabaseCompat skipped destructive upsert for partial order patch]', targetId, Object.keys(scrubbedPatch || {}));
      return scrubbedPatch || {};
    }

    const merged = mergeDocData(existing ? stripRawKeys(existing) : null, scrubbedPatch, effectiveMerge);
    // Lindungi field inti order agar patch parsial (seperti FCM token / GPS / foodStatus) tidak pernah menghapus driverId/status/paxId
    if (effectiveMerge && existing && isOrderTable) {
      const existingSt = String(existing.status || '').trim().toLowerCase();
      const hasPatchSt = Boolean(scrubbedPatch && Object.prototype.hasOwnProperty.call(scrubbedPatch, 'status'));
      const patchSt = hasPatchSt ? String(scrubbedPatch.status || '').trim().toLowerCase() : existingSt;
      const oldSeq = Number(existing.dispatchSeq || 0);
      const newSeq = Number(scrubbedPatch?.dispatchSeq || 0);
      const oldReact = Math.max(Number(existing.reactivatedAt || 0), Number(existing.reactivatedByAdminAt || 0), Number(existing.adminRestoredAt || 0));
      const newReact = Math.max(Number(scrubbedPatch?.reactivatedAt || 0), Number(scrubbedPatch?.reactivatedByAdminAt || 0), Number(scrubbedPatch?.adminRestoredAt || 0));
      const isExplicitReactivate = Boolean(scrubbedPatch?.__adminReactivate || (patchSt === 'searching' && (newSeq > oldSeq || newReact > oldReact)));

      if (['accepted', 'arrived', 'completed'].includes(existingSt) && ['searching', 'pending', 'no_driver'].includes(patchSt) && !isExplicitReactivate) {
        console.warn('[SupabaseCompat blocked stale order regression]', targetId, existingSt, '->', patchSt);
        return existing;
      }
      if (['accepted', 'arrived'].includes(existingSt) && existing.driverId && scrubbedPatch?.driverId && String(scrubbedPatch.driverId).trim() !== String(existing.driverId).trim() && !isExplicitReactivate) {
        throw new Error('Order sudah diambil oleh driver lain.');
      }

      const orderPreserveKeys = [
        'trxId', 'serviceType', 'paxId', 'passengerId', 'paxName', 'paxPhone',
        'pickup', 'destination', 'fare', 'totalPrice', 'merchantId', 'merchantName',
        'server', 'server_id', 'createdAt', 'isFoodOrder', 'foodItems',
        'foodSubtotal', 'shippingFee', 'appFee', 'status',
        'merchantPreparedAt', 'merchantHandedOverAt', 'feeSettlementV2At',
        ...((isExplicitReactivate && existingSt !== 'completed') ? [] : [
          'driverFeeDeductedAt', 'driverFeeDeducted',
          'merchantFeeDeductedAt', 'merchantFeeDeducted'
        ])
      ];
      for (const k of orderPreserveKeys) {
        const prevVal = existing[k];
        const nextVal = merged[k];
        const hasPrev = prevVal !== undefined && prevVal !== null && String(prevVal).trim() !== '';
        const hasNext = nextVal !== undefined && nextVal !== null && String(nextVal).trim() !== '';
        if (hasPrev && !hasNext) {
          merged[k] = prevVal;
        }
      }
      if (Number(merged.driverFeeDeductedAt || 0) > 0) delete merged.pendingDriverFeeDeduct;
      if (Number(merged.merchantFeeDeductedAt || 0) > 0) delete merged.pendingMerchantFeeDeduct;
      const explicitDriverClear = scrubbedPatch && Object.prototype.hasOwnProperty.call(scrubbedPatch, 'driverId') && scrubbedPatch.driverId === null;
      if (existing.driverId && !merged.driverId && !explicitDriverClear) {
        merged.driverId = existing.driverId;
      }
      if (existing.driverName && !merged.driverName && !explicitDriverClear) {
        merged.driverName = existing.driverName;
      }
      if (existing.driverPlat && !merged.driverPlat && !explicitDriverClear) {
        merged.driverPlat = existing.driverPlat;
      }
      if (existing.status && !hasPatchSt) {
        merged.status = existing.status;
      }
    }
    // Lindungi field signaling WebRTC agar patch ICE / answer / offer tidak saling menimpa
    if (effectiveMerge && existing && isCallTable) {
      const sameSess = !scrubbedPatch?.callSessionId || !existing.callSessionId || String(scrubbedPatch.callSessionId) === String(existing.callSessionId);
      if (sameSess) {
        const rankMap = { ringing: 1, answered: 2, connected: 2, ended: 3 };
        const exSt = String(existing.status || '').trim().toLowerCase();
        const nxSt = String(merged.status || '').trim().toLowerCase();
        if ((rankMap[exSt] || 0) > (rankMap[nxSt] || 0)) {
          merged.status = existing.status;
        }
        if (existing.offer && typeof existing.offer === 'object' && (!merged.offer || typeof merged.offer !== 'object' || Number(merged.offerUpdatedAt || 0) < Number(existing.offerUpdatedAt || 0))) {
          merged.offer = existing.offer;
          if (existing.offerUpdatedAt) merged.offerUpdatedAt = existing.offerUpdatedAt;
        }
        if (existing.answer && typeof existing.answer === 'object' && (!merged.answer || typeof merged.answer !== 'object' || Number(merged.answerUpdatedAt || 0) < Number(existing.answerUpdatedAt || 0))) {
          merged.answer = existing.answer;
          if (existing.answerUpdatedAt) merged.answerUpdatedAt = existing.answerUpdatedAt;
        }
        for (const iceKey of ['callerIceCandidates', 'calleeIceCandidates']) {
          const exArr = Array.isArray(existing[iceKey]) ? existing[iceKey] : [];
          const nwArr = Array.isArray(merged[iceKey]) ? merged[iceKey] : [];
          if (exArr.length > 0 || nwArr.length > 0) {
            const seen = new Set();
            const combined = [];
            for (const c of [...exArr, ...nwArr]) {
              if (!c || !c.candidate) continue;
              const dk = `${c.sessionId || ''}|${c.sdpMid || ''}|${c.sdpMLineIndex ?? ''}|${c.candidate}`;
              if (seen.has(dk)) continue;
              seen.add(dk);
              combined.push(c);
            }
            merged[iceKey] = combined.slice(-40);
          }
        }
      }
    }
    const explicitDrvPhotoClear = table === 'drivers' && Boolean(
      scrubbedPatch?.formalPhotoReuploadRequested === true ||
      (scrubbedPatch && Object.prototype.hasOwnProperty.call(scrubbedPatch, 'formalPhoto') && scrubbedPatch.formalPhoto === '')
    );
    // Lindungi field identitas akun agar patch parsial/kosong tidak menghapus nilai lama yang valid
    if (effectiveMerge && existing && isAccountTable) {
      const preserveKeys = table === 'drivers'
        ? (explicitDrvPhotoClear
          ? ['name', 'fullName', 'driverName', 'wa', 'phone', 'plat', 'vehicle', 'email']
          : ['name', 'fullName', 'driverName', 'wa', 'phone', 'plat', 'vehicle', 'email', 'formalPhoto', 'photoUrl', 'photo'])
        : (table === 'merchants'
          ? ['name', 'ownerName', 'storeName', 'merchantName', 'wa', 'phone', 'email', 'ownerPhoto', 'storeFrontPhoto', 'storeSidePhoto']
          : ['name', 'fullName', 'wa', 'phone', 'email', 'photoUrl', 'photo']);
      for (const k of preserveKeys) {
        const prevVal = existing[k];
        const nextVal = merged[k];
        if (prevVal !== undefined && prevVal !== null && String(prevVal).trim() !== '' &&
            (nextVal === undefined || nextVal === null || String(nextVal).trim() === '')) {
          merged[k] = prevVal;
        }
      }
      if (explicitDrvPhotoClear) {
        merged.formalPhoto = '';
        merged.formal_photo = '';
        merged.photoUrl = '';
        merged.photo_url = '';
        merged.photo = '';
        merged.hasFormalPhotoCached = false;
        delete merged.__raw_formalPhoto;
        delete merged.__raw_formal_photo;
        delete merged.__raw_photoUrl;
        delete merged.__raw_photo_url;
        delete merged.__raw_photo;
      } else if (table === 'drivers' && scrubbedPatch?.formalPhotoReuploadRequested === false && String(merged.formalPhoto || '').trim()) {
        merged.formalPhotoReuploadRequested = false;
        merged.formalPhotoRejectedAt = null;
        merged.hasFormalPhotoCached = true;
      }
      // Jangan pernah menurunkan driver/merchant yang sudah approved/active kembali ke pending kecuali eksplisit
      if (table === 'drivers' || table === 'merchants') {
        const patchAct = String(scrubbedPatch?.activationStatus || '').trim().toLowerCase();
        if (patchAct !== 'pending' && patchAct !== 'rejected' && !explicitDrvPhotoClear) {
          if (existing.isActivated === true) merged.isActivated = true;
          if (existing.activationStatus === 'approved' && !merged.activationStatus) merged.activationStatus = 'approved';
        }
      }
    }
    // Keep existing raw private paths if UI didn't change them
    if (existing) {
      for (const [k, v] of Object.entries(existing)) {
        if (k.startsWith('__raw_')) {
          const origKey = k.slice(6);
          if (explicitDrvPhotoClear && ['formalPhoto', 'formal_photo', 'photoUrl', 'photo_url', 'photo'].includes(origKey)) continue;
          if (merged[origKey] === existing[origKey]) merged[k] = v;
        }
      }
    }
    const row = mapDocToRow(table, targetId, merged, { parentId });
    row.data = stripRawKeys(row.data);
    // Lindungi kolom saldo agar patch parsial (isBusy/activeOrderId/isOnline/GPS/FCM)
    // yang berjalan bersamaan tidak pernah menimpa pemotongan/topup saldo terbaru di DB.
    if (existing && effectiveMerge && (table === 'drivers' || table === 'merchants')) {
      const pObj = (scrubbedPatch && typeof scrubbedPatch === 'object') ? scrubbedPatch : {};
      const touchesBalance = Object.prototype.hasOwnProperty.call(pObj, 'balance') ||
        Object.prototype.hasOwnProperty.call(pObj, 'saldo');
      const touchesSuspendedBal = Object.prototype.hasOwnProperty.call(pObj, 'suspendedBalance') ||
        Object.prototype.hasOwnProperty.call(pObj, 'suspended_balance');
      if (!touchesBalance) {
        delete row.balance;
      }
      if (!touchesSuspendedBal) {
        delete row.suspended_balance;
      }
    }
    try {
      if (existing) {
        const patchPath = `${table}?id=eq.${encodeURIComponent(targetId)}&select=id`;
        const patchOpts = {
          method: 'PATCH',
          headers: {
            'Content-Type': 'application/json',
            'Prefer': 'return=representation',
          },
          body: JSON.stringify(row),
        };
        let patchedRows = await restFetch(patchPath, patchOpts, 12000);
        const strictRlsTable = isAccountTable || table === 'food_menus';
        if (strictRlsTable && Array.isArray(patchedRows) && patchedRows.length === 0) {
          if (loadSession()?.refreshToken) {
            const renewed = await refreshAccessToken().catch(() => null);
            if (renewed?.accessToken) {
              patchedRows = await restFetch(patchPath, patchOpts, 12000);
            }
          }
          if (Array.isArray(patchedRows) && patchedRows.length === 0) {
            const rlsMsg = (table === 'merchants' || table === 'food_menus')
              ? `Perubahan ditolak kebijakan keamanan (0 baris diperbarui, table: ${table}) — Sesi Google akun Merchant tidak cocok atau sudah kedaluwarsa. Silakan Logout lalu Login ulang menggunakan Akun Google gerai Anda.`
              : `Perubahan ditolak kebijakan keamanan (0 baris diperbarui, table: ${table}) — Sesi akun tidak cocok atau sudah kedaluwarsa. Silakan login ulang.`;
            const rlsErr = new Error(rlsMsg);
            rlsErr.httpStatus = 403;
            rlsErr.pgCode = '42501';
            rlsErr.isPermissionError = true;
            rlsErr.table = table;
            throw rlsErr;
          }
        }
      } else {
        await restFetch(`${table}?on_conflict=id`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Prefer': 'resolution=merge-duplicates,return=minimal',
          },
          body: JSON.stringify(row),
        }, 12000);
      }
    } catch (err) {
      console.error('[SupabaseCompat write error]', table, targetId, err?.httpStatus || '', err?.message || err);
      throw err;
    }
    return merged;
  }

  async function deleteDocRaw(table, id, parentId = '') {
    if (!KNOWN_TABLES.has(table) || !id) return;
    const targetId = (table === 'order_messages' && parentId && !id.includes('__')) ? `${parentId}__${id}` : id;
    await restFetch(`${table}?id=eq.${encodeURIComponent(targetId)}`, { method: 'DELETE' }, 8000);
  }

  // -------------------------------------------------------------------------
  // SUPABASE REALTIME (Phoenix Channels WebSocket v1 + Dead-Socket Watchdog)
  // -------------------------------------------------------------------------
  let realtimeSocket = null;
  let realtimeHeartbeatTimer = null;
  let realtimeReconnectTimer = null;
  let realtimeRef = 1;
  let realtimeBackoff = 1000;
  let realtimeConnected = false;
  let lastRealtimePongAt = 0;
  let lastRealtimeEventAt = 0;
  let realtimeConnectStartedAt = 0;
  const tableSubscribers = new Map(); // table -> Set<fn(eventType, newRow, oldRow)>
  const joinedTopics = new Set();
  const ackedTopics = new Set();
  const reconnectListeners = new Set();

  function nextRef() { return String(realtimeRef++); }

  function sendWs(msg) {
    if (realtimeSocket && realtimeSocket.readyState === 1) {
      try { realtimeSocket.send(JSON.stringify(msg)); return true; } catch (_) {}
    }
    return false;
  }

  function isRealtimeHealthy() {
    if (!realtimeConnected || !realtimeSocket || realtimeSocket.readyState !== 1) return false;
    if (lastRealtimePongAt > 0 && (Date.now() - lastRealtimePongAt) > 35000) return false;
    if (tableSubscribers.size > 0 && ackedTopics.size === 0) return false;
    return true;
  }

  function isTableLive(table) {
    return Boolean(
      isRealtimeHealthy() &&
      ackedTopics.has(`realtime:public:${table}`)
    );
  }

  function pushRealtimeAccessToken(tok) {
    const token = tok || loadSession()?.accessToken || '';
    if (!isJwtToken(token)) return;
    joinedTopics.forEach((topic) => {
      sendWs({ topic, event: 'access_token', payload: { access_token: token }, ref: nextRef() });
    });
  }

  function forceReconnectRealtime(reason = 'manual') {
    if (realtimeReconnectTimer) {
      clearTimeout(realtimeReconnectTimer);
      realtimeReconnectTimer = null;
    }
    if (realtimeHeartbeatTimer) {
      clearInterval(realtimeHeartbeatTimer);
      realtimeHeartbeatTimer = null;
    }
    if (realtimeSocket) {
      try {
        realtimeSocket.onclose = null;
        realtimeSocket.onerror = null;
        realtimeSocket.onmessage = null;
        realtimeSocket.close();
      } catch (_) {}
      realtimeSocket = null;
    }
    realtimeConnected = false;
    lastRealtimePongAt = 0;
    joinedTopics.clear();
    ackedTopics.clear();
    if (tableSubscribers.size > 0) {
      realtimeBackoff = 1000;
      ensureRealtimeConnected();
    }
  }

  function reconnectRealtimeForAuthChange() {
    forceReconnectRealtime('auth_change');
  }

  function joinTableTopic(table) {
    const topic = `realtime:public:${table}`;
    if (joinedTopics.has(topic)) return;
    if (!realtimeSocket || realtimeSocket.readyState !== 1) return;
    joinedTopics.add(topic);
    const payload = {
      config: {
        broadcast: { ack: false, self: false },
        presence: { key: '' },
        postgres_changes: [{ event: '*', schema: 'public', table }],
      },
    };
    const sessTok = loadSession()?.accessToken || '';
    // IMPORTANT: Never send non-JWT sb_publishable_... key as access_token in phx_join
    if (isJwtToken(sessTok)) payload.access_token = sessTok;
    sendWs({
      topic,
      event: 'phx_join',
      payload,
      ref: nextRef(),
    });
  }

  function notifyReconnectCatchup() {
    reconnectListeners.forEach((fn) => {
      try { fn(); } catch (_) {}
    });
  }

  function ensureRealtimeConnected() {
    if (typeof WebSocket === 'undefined' || !isConfigured()) return;
    if (realtimeSocket) {
      if (realtimeSocket.readyState === 1) {
        // Detect half-open dead socket silently left by OS network switch
        if (lastRealtimePongAt > 0 && (Date.now() - lastRealtimePongAt) > 35000) {
          forceReconnectRealtime('stale_socket');
          return;
        }
        tableSubscribers.forEach((subs, tbl) => {
          if (subs.size > 0) joinTableTopic(tbl);
        });
        return;
      }
      if (realtimeSocket.readyState === 0) {
        if ((Date.now() - realtimeConnectStartedAt) < 8000) return;
        forceReconnectRealtime('connect_timeout');
        return;
      }
    }
    const cfg = getConfig();
    const wsUrl = cfg.url.replace(/^http/i, 'ws') + `/realtime/v1/websocket?apikey=${encodeURIComponent(cfg.publishableKey)}&vsn=1.0.0`;
    try {
      realtimeConnectStartedAt = Date.now();
      const ws = new WebSocket(wsUrl);
      realtimeSocket = ws;
      ws.onopen = () => {
        if (realtimeSocket !== ws) { try { ws.close(); } catch (_) {} return; }
        realtimeConnected = true;
        lastRealtimePongAt = Date.now();
        realtimeBackoff = 1000;
        joinedTopics.clear();
        ackedTopics.clear();
        tableSubscribers.forEach((subs, tbl) => {
          if (subs.size > 0) joinTableTopic(tbl);
        });
        if (realtimeHeartbeatTimer) clearInterval(realtimeHeartbeatTimer);
        realtimeHeartbeatTimer = setInterval(() => {
          if (realtimeSocket !== ws) return;
          if (lastRealtimePongAt > 0 && (Date.now() - lastRealtimePongAt) > 35000) {
            forceReconnectRealtime('heartbeat_timeout');
            return;
          }
          sendWs({ topic: 'phoenix', event: 'heartbeat', payload: {}, ref: nextRef() });
        }, 15000);
        notifyReconnectCatchup();
      };
      ws.onmessage = (ev) => {
        lastRealtimePongAt = Date.now();
        try {
          const msg = JSON.parse(ev.data);
          if (msg.event === 'phx_reply' && String(msg.topic || '').startsWith('realtime:public:')) {
            if (msg.payload?.status === 'ok') {
              ackedTopics.add(msg.topic);
            } else if (msg.payload?.status === 'error') {
              console.error('[SupabaseCompat Realtime join error]', msg.topic, msg.payload?.response || msg.payload);
              ackedTopics.delete(msg.topic);
              joinedTopics.delete(msg.topic);
            }
            return;
          }
          if ((msg.event === 'phx_error' || msg.event === 'phx_close') && String(msg.topic || '').startsWith('realtime:public:')) {
            ackedTopics.delete(msg.topic);
            joinedTopics.delete(msg.topic);
            return;
          }
          if (msg.event === 'postgres_changes' && msg.payload?.data) {
            lastRealtimeEventAt = Date.now();
            const d = msg.payload.data;
            const table = d.table || String(msg.topic || '').replace('realtime:public:', '');
            const subs = tableSubscribers.get(table);
            if (subs && subs.size > 0) {
              const evType = String(d.type || '').toUpperCase(); // INSERT | UPDATE | DELETE
              const newRow = d.record || null;
              const oldRow = d.old_record || null;
              subs.forEach((fn) => {
                try { fn(evType, newRow, oldRow); } catch (_) {}
              });
            }
          }
        } catch (_) {}
      };
      ws.onclose = () => {
        if (realtimeSocket !== ws) return;
        if (realtimeHeartbeatTimer) { clearInterval(realtimeHeartbeatTimer); realtimeHeartbeatTimer = null; }
        realtimeSocket = null;
        realtimeConnected = false;
        joinedTopics.clear();
        ackedTopics.clear();
        if (tableSubscribers.size > 0 && !realtimeReconnectTimer) {
          realtimeReconnectTimer = setTimeout(() => {
            realtimeReconnectTimer = null;
            realtimeBackoff = Math.min(10000, Math.round(realtimeBackoff * 1.5));
            ensureRealtimeConnected();
          }, realtimeBackoff);
        }
      };
      ws.onerror = () => {
        realtimeConnected = false;
      };
    } catch (_) {
      realtimeConnected = false;
    }
  }

  if (typeof global.addEventListener === 'function') {
    global.addEventListener('online', () => {
      if (tableSubscribers.size > 0) {
        realtimeBackoff = 1000;
        forceReconnectRealtime('network_online');
        notifyReconnectCatchup();
      }
    });
  }
  if (typeof global.document !== 'undefined' && typeof global.document.addEventListener === 'function') {
    global.document.addEventListener('visibilitychange', () => {
      if (global.document.visibilityState === 'visible' && tableSubscribers.size > 0) {
        if (!isRealtimeHealthy()) forceReconnectRealtime('visibility_resume');
        else ensureRealtimeConnected();
        notifyReconnectCatchup();
      }
    });
  }

  function subscribeTable(table, cb) {
    if (!KNOWN_TABLES.has(table) || typeof cb !== 'function') return () => {};
    let set = tableSubscribers.get(table);
    if (!set) { set = new Set(); tableSubscribers.set(table, set); }
    set.add(cb);
    ensureRealtimeConnected();
    joinTableTopic(table);
    return () => {
      const s = tableSubscribers.get(table);
      if (s) {
        s.delete(cb);
        if (s.size === 0) {
          tableSubscribers.delete(table);
          const topic = `realtime:public:${table}`;
          joinedTopics.delete(topic);
          ackedTopics.delete(topic);
          sendWs({ topic, event: 'phx_leave', payload: {}, ref: nextRef() });
        }
      }
    };
  }

  // -------------------------------------------------------------------------
  // FIRESTORE COMPAT OBJECTS (DocRef, QueryRef, Snapshots, Batch, Transaction)
  // -------------------------------------------------------------------------
  function makeDocSnapshot(docRef, data) {
    const existsBool = data !== null && data !== undefined;
    const snapData = existsBool ? { ...data } : undefined;
    return {
      id: docRef.id,
      ref: docRef,
      exists: existsBool,
      data: () => (existsBool ? { ...snapData } : undefined),
      get: (f) => (existsBool ? getByPath(snapData, f) : undefined),
      metadata: { fromCache: false, hasPendingWrites: false },
    };
  }

  function makeQuerySnapshot(table, parentId, docs) {
    const snapDocs = docs.map((d) => {
      const refPath = parentId && (table === 'order_messages' || table === 'call_candidates')
        ? `${table === 'order_messages' ? 'orders' : 'calls'}/${parentId}/${table === 'order_messages' ? 'messages' : 'candidates'}/${d.id}`
        : `${table}/${d.id}`;
      const docRef = makeDocRef(refPath);
      return makeDocSnapshot(docRef, d);
    });
    return {
      docs: snapDocs,
      size: snapDocs.length,
      empty: snapDocs.length === 0,
      forEach: (cb) => snapDocs.forEach(cb),
      docChanges: () => snapDocs.map((doc, i) => ({ type: 'added', doc, oldIndex: -1, newIndex: i })),
      metadata: { fromCache: false, hasPendingWrites: false },
    };
  }

  function makeRandomId() {
    const chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';
    let s = '';
    for (let i = 0; i < 20; i++) s += chars[Math.floor(Math.random() * chars.length)];
    return s;
  }

  function makeDocRef(rawPath) {
    const info = parseFirestorePath(rawPath);
    const id = info.docId || makeRandomId();
    const path = info.docId ? rawPath : `${rawPath}/${id}`;
    const ref = {
      id,
      path,
      _table: info.table,
      _parentId: info.parentId,
      collection: (sub) => makeQueryRef(`${path}/${sub}`),
      get: async () => {
        try {
          const data = await getDocRaw(info.table, id, info.parentId);
          return makeDocSnapshot(ref, data);
        } catch (err) {
          throw err;
        }
      },
      set: async (data, opts) => {
        const merge = Boolean(opts && (opts.merge || opts.mergeFields));
        const payload = (info.table === 'call_candidates' && info.candidateBucket && data && typeof data === 'object' && !data.candidateBucket)
          ? {
              ...data,
              candidateBucket: info.candidateBucket,
              candidateRole: data.candidateRole || (info.candidateBucket === 'callerCandidates' ? 'caller' : 'callee'),
            }
          : data;
        await writeDocRaw(info.table, id, payload, merge, info.parentId);
      },
      update: async (dataOrField, ...rest) => {
        let patch = {};
        if (typeof dataOrField === 'string') {
          patch[dataOrField] = rest[0];
          for (let i = 1; i < rest.length; i += 2) patch[rest[i]] = rest[i + 1];
        } else {
          patch = dataOrField || {};
        }
        const payload = (info.table === 'call_candidates' && info.candidateBucket && patch && typeof patch === 'object' && !patch.candidateBucket)
          ? {
              ...patch,
              candidateBucket: info.candidateBucket,
              candidateRole: patch.candidateRole || (info.candidateBucket === 'callerCandidates' ? 'caller' : 'callee'),
            }
          : patch;
        await writeDocRaw(info.table, id, payload, true, info.parentId);
      },
      delete: async () => {
        await deleteDocRaw(info.table, id, info.parentId);
      },
      onSnapshot: (onNext, onError) => {
        let active = true;
        let lastSig = '';
        let inFlight = false;
        let rerunPending = false;
        const push = async () => {
          if (!active) return;
          if (inFlight) { rerunPending = true; return; }
          inFlight = true;
          try {
            const data = await getDocRaw(info.table, id, info.parentId);
            const sig = JSON.stringify(data || null);
            if (active && sig !== lastSig) {
              lastSig = sig;
              onNext(makeDocSnapshot(ref, data));
            }
          } catch (err) {
            if (active && typeof onError === 'function') onError(err);
          } finally {
            inFlight = false;
            if (active && rerunPending) {
              rerunPending = false;
              setTimeout(push, 80);
            }
          }
        };
        push();
        const unsubRt = subscribeTable(info.table, (evType, newRow, oldRow) => {
          const targetId = (info.table === 'order_messages' && info.parentId && !id.includes('__')) ? `${info.parentId}__${id}` : id;
          const rid = newRow?.id || oldRow?.id;
          if (rid && String(rid) !== String(targetId)) return;
          if (evType === 'DELETE') {
            lastSig = 'null';
            if (active) onNext(makeDocSnapshot(ref, null));
          } else if (newRow) {
            const doc = mapRowToDoc(info.table, newRow);
            hydratePrivateMediaInDoc(info.table, doc).finally(() => {
              if (!active) return;
              const sig = JSON.stringify(doc || null);
              if (sig !== lastSig) {
                lastSig = sig;
                onNext(makeDocSnapshot(ref, doc));
              }
            });
          } else {
            push();
          }
        });
        const onReconnect = () => { if (active) push(); };
        reconnectListeners.add(onReconnect);
        const isCallTable = info.table === 'calls' || info.table === 'call_candidates';
        const priorityTable = isCallTable || info.table === 'orders' || info.table === 'order_messages';
        const fallbackMs = isCallTable ? 1200 : (priorityTable ? 2500 : 4500);
        const fallbackTimer = setInterval(() => {
          if (active && !isTableLive(info.table) && (typeof global.document === 'undefined' || global.document.visibilityState === 'visible')) {
            push();
          }
        }, fallbackMs);
        return () => {
          active = false;
          clearInterval(fallbackTimer);
          reconnectListeners.delete(onReconnect);
          unsubRt();
        };
      },
    };
    return ref;
  }

  function makeQueryRef(rawPath, wheres = [], orders = [], lim = 0) {
    const info = parseFirestorePath(rawPath);
    const parentWheres = info.parentId && info.table === 'order_messages'
      ? [{ field: 'orderId', op: '==', value: info.parentId }, ...wheres]
      : info.parentId && info.table === 'call_candidates'
        ? [{ field: 'callId', op: '==', value: info.parentId }, ...wheres]
        : wheres;

    const execute = async () => {
      const filters = buildPostgrestFilters(info.table, parentWheres);
      const qParts = ['select=*', ...filters];
      if (lim > 0) qParts.push(`limit=${Math.max(lim, 1)}`);
      const rows = await selectRaw(info.table, qParts.join('&'), 10000);
      const docs = rows.map(r => mapRowToDoc(info.table, r)).filter(Boolean);
      const finalDocs = applyClientFiltersAndSort(docs, parentWheres, orders, lim);
      await Promise.all(finalDocs.map(d => hydratePrivateMediaInDoc(info.table, d)));
      return finalDocs;
    };

    const q = {
      path: rawPath,
      _table: info.table,
      _parentId: info.parentId,
      _wheres: parentWheres,
      _orders: orders,
      _limit: lim,
      doc: (docId) => makeDocRef(`${rawPath}/${docId || makeRandomId()}`),
      add: async (data) => {
        const ref = makeDocRef(`${rawPath}/${makeRandomId()}`);
        await ref.set(data);
        return ref;
      },
      where: (field, op, value) => makeQueryRef(rawPath, [...wheres, { field, op, value }], orders, lim),
      orderBy: (field, dir = 'asc') => makeQueryRef(rawPath, wheres, [...orders, { field, dir: String(dir).toLowerCase() === 'desc' ? 'desc' : 'asc' }], lim),
      limit: (n) => makeQueryRef(rawPath, wheres, orders, Math.max(1, Number(n) || 50)),
      limitToLast: (n) => makeQueryRef(rawPath, wheres, orders, Math.max(1, Number(n) || 50)),
      get: async () => {
        const docs = await execute();
        return makeQuerySnapshot(info.table, info.parentId, docs);
      },
      onSnapshot: (onNext, onError) => {
        let active = true;
        let debounceTimer = null;
        let inFlight = false;
        let rerunPending = false;
        const run = async () => {
          if (!active) return;
          if (inFlight) { rerunPending = true; return; }
          inFlight = true;
          try {
            const docs = await execute();
            if (active) onNext(makeQuerySnapshot(info.table, info.parentId, docs));
          } catch (err) {
            if (active && typeof onError === 'function') onError(err);
          } finally {
            inFlight = false;
            if (active && rerunPending) {
              rerunPending = false;
              debounceTimer = setTimeout(run, 80);
            }
          }
        };
        run();
        const unsubRt = subscribeTable(info.table, (evType, newRow, oldRow) => {
          if (info.parentId) {
            const pid = newRow?.order_id || oldRow?.order_id || newRow?.call_id || oldRow?.call_id;
            if (pid && String(pid) !== String(info.parentId)) return;
          }
          if (debounceTimer) clearTimeout(debounceTimer);
          const delayMs = (info.table === 'calls' || info.table === 'call_candidates') ? 0 : 40;
          debounceTimer = setTimeout(run, delayMs);
        });
        const onReconnect = () => {
          if (!active) return;
          if (debounceTimer) clearTimeout(debounceTimer);
          debounceTimer = setTimeout(run, 40);
        };
        reconnectListeners.add(onReconnect);
        const isCallTable = info.table === 'calls' || info.table === 'call_candidates';
        const priorityTable = isCallTable || info.table === 'orders' || info.table === 'order_messages' || info.table === 'drivers';
        const fallbackMs = isCallTable ? 1200 : (priorityTable ? 2800 : 4800);
        const fallbackTimer = setInterval(() => {
          if (active && !isTableLive(info.table) && (typeof global.document === 'undefined' || global.document.visibilityState === 'visible')) {
            run();
          }
        }, fallbackMs);
        return () => {
          active = false;
          clearInterval(fallbackTimer);
          reconnectListeners.delete(onReconnect);
          if (debounceTimer) clearTimeout(debounceTimer);
          unsubRt();
        };
      },
    };
    return q;
  }

  const compatDb = {
    settings: () => {},
    collection: (name) => makeQueryRef(name),
    doc: (path) => makeDocRef(path),
    batch: () => {
      const ops = [];
      const b = {
        set: (ref, data, opts) => { ops.push(() => ref.set(data, opts)); return b; },
        update: (ref, data) => { ops.push(() => ref.update(data)); return b; },
        delete: (ref) => { ops.push(() => ref.delete()); return b; },
        commit: async () => {
          for (const op of ops) await op();
        },
      };
      return b;
    },
    runTransaction: async (fn) => {
      const pending = [];
      const tx = {
        get: (ref) => ref.get(),
        set: (ref, data, opts) => { pending.push(() => ref.set(data, opts)); return tx; },
        update: (ref, data) => { pending.push(() => ref.update(data)); return tx; },
        delete: (ref) => { pending.push(() => ref.delete()); return tx; },
      };
      const result = await fn(tx);
      for (const op of pending) await op();
      return result;
    },
  };

  function GoogleAuthProvider() {}
  GoogleAuthProvider.credential = (idToken) => ({ providerId: 'google.com', idToken });

  const compatAuth = {
    get currentUser() { return toCompatUser(loadSession()); },
    onAuthStateChanged: (cb) => {
      authListeners.add(cb);
      setTimeout(() => { try { cb(toCompatUser(loadSession())); } catch (_) {} }, 0);
      return () => authListeners.delete(cb);
    },
    signInAnonymously: async () => {
      const u = toCompatUser(loadSession());
      return { user: u || { uid: 'anon-supabase', isAnonymous: true, getIdToken: async () => '' } };
    },
    signInWithCredential: async () => ({ user: toCompatUser(loadSession()) }),
    signInWithPopup: async () => {
      startGoogleOAuth();
      return { user: null };
    },
    signOut: async () => { await signOut(); },
  };

  function compatFirestoreFn() { return compatDb; }
  compatFirestoreFn.FieldValue = FieldValue;
  compatFirestoreFn.Timestamp = Timestamp;

  function compatAuthFn() { return compatAuth; }
  compatAuthFn.GoogleAuthProvider = GoogleAuthProvider;

  const compatFirebase = {
    apps: [{ name: '[DEFAULT]' }],
    initializeApp: () => compatFirebase.apps[0],
    app: () => compatFirebase.apps[0],
    auth: compatAuthFn,
    firestore: compatFirestoreFn,
  };

  // -------------------------------------------------------------------------
  // LEGACY RTDB PATH TRANSLATOR -> SUPABASE REST
  // Eliminates 100% of requests to firebasedatabase.app
  // -------------------------------------------------------------------------
  function mapRtdbPathToSupabase(rawPath) {
    const clean = String(rawPath || '').replace(/^\/+|\/+$/g, '');
    if (!clean) return { ignore: true };
    const segs = clean.split('/').filter(Boolean);
    const root = segs[0];
    if (root === 'gs_rtdb_ping' || root === 'rtdb_sync_ver') return { ignore: true, data: { ok: true, updatedAt: Date.now() } };
    if (root === 'rtdb_users' && segs[1]) return { table: segs[1], id: segs[2] || '', rest: segs.slice(3) };
    if (root === 'rtdb_driver_photos') return { table: 'drivers', id: segs[1] || '', rest: ['formalPhoto'] };
    if (root === 'rtdb_public_catalog') {
      if (segs[1] === 'menus') return { table: 'food_menus', id: segs[2] || '', rest: segs.slice(3) };
      if (segs[1] === 'merchants') return { table: 'merchants', id: segs[2] || '', rest: segs.slice(3) };
      return { ignore: true, data: { updatedAt: Date.now() } };
    }
    if (root === 'rtdb_orders_by_pax' && segs[1]) return { table: 'orders', id: segs[2] || '', filterCol: 'passenger_id', filterVal: segs[1] };
    if (root === 'rtdb_orders_by_driver' && segs[1]) return { table: 'orders', id: segs[2] || '', filterCol: 'driver_id', filterVal: segs[1] };
    if (root === 'rtdb_orders_by_merchant' && segs[1]) return { table: 'orders', id: segs[2] || '', filterCol: 'merchant_id', filterVal: segs[1] };
    if (root === 'rtdb_orders_by_target' && segs[1]) return { table: 'orders', id: segs[2] || '', filterCol: 'target_driver_id', filterVal: segs[1] };
    if (root === 'rtdb_calls_by_user') return { ignore: true, data: null };
    if (root === 'rtdb_deleted_accounts') return { table: 'deleted_accounts', id: segs[2] || segs[1] || '', rest: [] };
    if (root === 'rtdb_call_candidates' && segs[1]) {
      const colBucket = (segs[2] === 'callerCandidates' || segs[2] === 'calleeCandidates') ? segs[2] : '';
      const candId = colBucket ? (segs[3] || '') : (segs[2] || '');
      return {
        table: 'call_candidates',
        id: candId,
        parentId: segs[1],
        filterCol: 'call_id',
        filterVal: segs[1],
        candidateBucket: colBucket,
      };
    }
    const stripped = root.startsWith('rtdb_') ? root.slice(5) : root;
    if (stripped === 'device_locations') return { table: 'account_locations', id: segs[1] || '', rest: segs.slice(2) };
    if (KNOWN_TABLES.has(stripped)) return { table: stripped, id: segs[1] || '', rest: segs.slice(2) };
    return { ignore: true, data: null };
  }

  async function rtdbRequest(path, method = 'GET', bodyObj = null, timeoutMs = 6000) {
    if (!isConfigured()) return { ok: false, notConfigured: true, data: null };
    const m = mapRtdbPathToSupabase(path);
    if (m.ignore) return { ok: true, status: 200, data: m.data ?? null };
    const verb = String(method || 'GET').toUpperCase();
    try {
      if (verb === 'GET' || verb === 'HEAD') {
        if (m.id) {
          const doc = await getDocRaw(m.table, m.id, m.parentId || '');
          if (!doc) return { ok: true, status: 200, data: null };
          if (m.rest && m.rest.length) {
            let cur = doc;
            for (const k of m.rest) cur = cur && typeof cur === 'object' ? cur[k] : undefined;
            return { ok: true, status: 200, data: cur === undefined ? null : cur };
          }
          return { ok: true, status: 200, data: doc };
        }
        const q = m.filterCol ? `${m.filterCol}=eq.${encodeURIComponent(m.filterVal)}&select=*` : 'select=*';
        const rows = await selectRaw(m.table, q, timeoutMs);
        const map = {};
        for (const r of rows) {
          const doc = mapRowToDoc(m.table, r);
          if (!doc || !doc.id) continue;
          if (m.candidateBucket) {
            const wantRole = m.candidateBucket === 'callerCandidates' ? 'caller' : 'callee';
            const docBucket = doc.candidateBucket || (doc.candidateRole === 'caller' ? 'callerCandidates' : (doc.candidateRole === 'callee' ? 'calleeCandidates' : ''));
            if (docBucket && docBucket !== m.candidateBucket && doc.candidateRole !== wantRole) continue;
          }
          map[doc.id] = doc;
        }
        if (m.table === 'orders' || m.table === 'topups' || m.table === 'order_messages') {
          await Promise.all(Object.values(map).map((doc) => hydratePrivateMediaInDoc(m.table, doc)));
        }
        return { ok: true, status: 200, data: Object.keys(map).length ? map : null };
      }
      if (verb === 'DELETE') {
        if (m.id) await deleteDocRaw(m.table, m.id, m.parentId || '');
        else if (m.parentId && m.table === 'call_candidates') {
          await restFetch(`call_candidates?call_id=eq.${encodeURIComponent(m.parentId)}`, { method: 'DELETE' }, timeoutMs);
        }
        return { ok: true, status: 200, data: null };
      }
      if (verb === 'PATCH' || verb === 'PUT') {
        if (m.id && bodyObj && typeof bodyObj === 'object') {
          const payload = m.candidateBucket
            ? { ...bodyObj, candidateBucket: m.candidateBucket, candidateRole: m.candidateBucket === 'callerCandidates' ? 'caller' : 'callee' }
            : bodyObj;
          const saved = await writeDocRaw(m.table, m.id, payload, verb === 'PATCH', m.parentId || '');
          return { ok: true, status: 200, data: saved };
        }
        return { ok: true, status: 200, data: bodyObj };
      }
      return { ok: true, status: 200, data: null };
    } catch (err) {
      return { ok: false, status: err?.httpStatus || 0, data: null, error: err?.message || String(err) };
    }
  }

  // -------------------------------------------------------------------------
  // ADMIN REST SHIMS (used by admin_kontrol_gageh_surian.html)
  // -------------------------------------------------------------------------
  async function fsRestGet(docPath, maskFields = null) {
    const info = parseFirestorePath(docPath);
    if (!KNOWN_TABLES.has(info.table) || !info.docId) return { exists: () => false, data: () => undefined, id: info.docId };
    const doc = await getDocRaw(info.table, info.docId, info.parentId);
    if (!doc) return { exists: () => false, data: () => undefined, id: info.docId };
    return { exists: () => true, data: () => ({ ...doc }), id: info.docId };
  }

  async function fsRestPatch(docPath, fieldsObj, merge = true) {
    const info = parseFirestorePath(docPath);
    if (!KNOWN_TABLES.has(info.table) || !info.docId) return true;
    await writeDocRaw(info.table, info.docId, fieldsObj || {}, merge, info.parentId);
    return true;
  }

  async function fsRestPullCol(colName, lim = 1000) {
    const info = parseFirestorePath(colName);
    if (!KNOWN_TABLES.has(info.table)) return [];
    const rows = await selectRaw(info.table, `select=*&limit=${Math.max(1, Number(lim) || 1000)}`, 12000);
    const docs = rows.map(r => mapRowToDoc(info.table, r)).filter(Boolean);
    await Promise.all(docs.map(d => hydratePrivateMediaInDoc(info.table, d)));
    return docs;
  }

  async function fsRestRunQuery(tableName, wheres = [], orders = [], lim = 500) {
    const info = parseFirestorePath(tableName);
    if (!KNOWN_TABLES.has(info.table)) return [];
    const filters = buildPostgrestFilters(info.table, wheres);
    const qParts = ['select=*', ...filters];
    if (lim > 0) qParts.push(`limit=${Math.max(1, Number(lim) || 500)}`);
    const rows = await selectRaw(info.table, qParts.join('&'), 12000);
    const docs = rows.map(r => mapRowToDoc(info.table, r)).filter(Boolean);
    const out = applyClientFiltersAndSort(docs, wheres, orders, lim);
    await Promise.all(out.map(d => hydratePrivateMediaInDoc(info.table, d)));
    return out;
  }

  // Auto-consume OAuth redirect hash on load
  consumeOAuthHashIfPresent();

  const api = {
    DEFAULT_SUPABASE_URL,
    PUBLIC_BUCKET,
    PRIVATE_BUCKET,
    getConfig,
    setConfig,
    isConfigured,
    inspectApiKey,
    loadSession,
    persistSession,
    getValidAccessToken,
    startGoogleOAuth,
    signOut,
    diagnoseAdminStatus,
    checkIsAdmin,
    linkAuthUidBestEffort,
    restFetch,
    rpc,
    selectRaw,
    getDocRaw,
    writeDocRaw,
    deleteDocRaw,
    uploadDataUrl,
    signPrivatePath,
    invalidateSignedUrl,
    extractPrivateStorageObjectPath,
    isExpiredSupabaseSignedUrl,
    resolveMediaUrl,
    hydratePrivateMediaInDoc,
    subscribeTable,
    isTableLive,
    isRealtimeHealthy,
    forceReconnectRealtime,
    mapRowToDoc,
    mapDocToRow,
    rtdbRequest,
    fsRestGet,
    fsRestPatch,
    fsRestPullCol,
    fsRestRunQuery,
    FieldValue,
    Timestamp,
    db: compatDb,
    auth: compatAuth,
    firebase: compatFirebase,
  };

  global.SupabaseCompat = api;
  // Expose drop-in Firebase compat global so index.html works seamlessly with Supabase
  if (!global.firebase || global.__FORCE_SUPABASE_COMPAT__) {
    global.firebase = compatFirebase;
  }
})(typeof window !== 'undefined' ? window : globalThis);
