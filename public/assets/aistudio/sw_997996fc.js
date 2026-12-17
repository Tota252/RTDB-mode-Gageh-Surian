const ICON_PNG_DATA_URI =
  'data:image/png;base64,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';

const BADGE_PNG_DATA_URI =
  'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAGAAAABgCAYAAADimHc4AAABfElEQVR4nO3S0W3DQBADUffftIP8CYFhS3dcknLmNXDLkR4PAAAAAAAAAAAAAACAX88T0jd+lTPB+SBiiuh8jAWT4fkQHzjj8xEOEuH/SjeISYc/SrewSwd/Jd3EJh36nXSbcenAZ6QbjUmHvSLdSi4ddEW6mVQ65op0M5lEkMSbldIR0u/HNYxvuCGibXTbPeMaxzbeNKZxbONNI5qHNt8m8/UD2/EBwogf5Pz7V97aoS01xDlMn3jmTivnMH3imTutnMP0iWfutHIO0yeeudPKOUyfeOZOK+cwfeKZO62cw/SJZ+60cg7TJ5650+4Ow+5w47Kr49wD2+/b1j6w/b5tKwNdI5tvk2oc2njTmMaxjTeNWR07NbjtHoud0arhDTfE7I7fDZB+v4IiwtUQiTerqYI4pZtJpWOuSDeTSwe9It1qTDrsGelG49KB30m3sUmHfiXdxC4d/CjdIiYd/vmf4x8RvgDxSxC+CNHLEBwAAAAAAAAAAAAAcBc/OV9qEg8PiDcAAAAASUVORK5CYII=';

self.addEventListener('install', () => {
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil(self.clients.claim());
});

self.addEventListener('push', (event) => {
  let payload = {
    title: 'Gageh Surian Admin',
    body: 'Ada pembaruan operasional baru.',
    tag: 'gageh-admin-default',
    renotify: false,
    data: { targetTab: 'accounts' },
  };

  if (event.data) {
    try {
      const parsed = event.data.json();
      payload = {
        title: parsed.title || payload.title,
        body: parsed.body || payload.body,
        tag: parsed.tag || payload.tag,
        renotify: Boolean(parsed.renotify),
        data: parsed.data || payload.data,
      };
    } catch {
      payload.body = event.data.text() || payload.body;
    }
  }

  event.waitUntil(
    self.registration.showNotification(payload.title, {
      body: payload.body,
      icon: ICON_PNG_DATA_URI,
      badge: BADGE_PNG_DATA_URI,
      tag: payload.tag,
      renotify: payload.renotify,
      vibrate: [200, 80, 200],
      data: payload.data,
    })
  );
});

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  const payload = event.notification.data || {};
  const params = new URLSearchParams();
  params.set('tab', payload.targetTab || 'accounts');
  if (payload.itemKey) params.set('itemKey', String(payload.itemKey));
  if (payload.accountId) params.set('accountId', String(payload.accountId));
  if (payload.accountRole) params.set('accountRole', String(payload.accountRole));
  if (payload.orderTrxId) params.set('orderTrxId', String(payload.orderTrxId));
  if (payload.topupTrxId) params.set('topupTrxId', String(payload.topupTrxId));
  if (payload.csTicketId) params.set('csTicketId', String(payload.csTicketId));
  if (payload.openDrawer) params.set('openDrawer', '1');

  const baseScope = (self.registration && self.registration.scope) || '/';
  const targetUrl = new URL(`?${params.toString()}`, baseScope).href;

  event.waitUntil(
    self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((clientList) => {
      for (const client of clientList) {
        if ('focus' in client) {
          client.focus();
          client.postMessage({
            type: 'ADMIN_NOTIFICATION_CLICK',
            payload,
          });
          return;
        }
      }
      if (self.clients.openWindow) {
        return self.clients.openWindow(targetUrl);
      }
    })
  );
});

self.addEventListener('pushsubscriptionchange', (event) => {
  event.waitUntil(
    fetch('/api/push/public-key')
      .then((res) => res.json())
      .then(({ publicKey }) => {
        if (!publicKey) return null;
        const padding = '='.repeat((4 - (publicKey.length % 4)) % 4);
        const base64 = (publicKey + padding).replace(/-/g, '+').replace(/_/g, '/');
        const rawData = atob(base64);
        const outputArray = new Uint8Array(rawData.length);
        for (let i = 0; i < rawData.length; ++i) {
          outputArray[i] = rawData.charCodeAt(i);
        }
        return self.registration.pushManager.subscribe({
          userVisibleOnly: true,
          applicationServerKey: outputArray,
        });
      })
      .then((newSub) => {
        if (!newSub) return null;
        return fetch('/api/push/subscribe', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ subscription: newSub.toJSON() }),
        });
      })
      .catch(() => {})
  );
});
