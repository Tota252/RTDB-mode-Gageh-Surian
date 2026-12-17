self.addEventListener('install', (event) => {
    self.skipWaiting();
});

self.addEventListener('activate', (event) => {
    event.waitUntil(self.clients.claim());
});

// Menangani perintah tampilan notifikasi langsung dari halaman utama (baik uji coba maupun real-time Firebase)
self.addEventListener('message', (event) => {
    if (event.data && event.data.type === 'SHOW_ANDROID_NOTIF') {
        const { title, body, tag, urgent, icon, badge, url } = event.data.payload;
        const notifOptions = {
            body: body,
            tag: tag || 'gageh-surian-notif',
            renotify: true,
            requireInteraction: !!urgent,
            silent: false,
            vibrate: urgent ? [500, 200, 500, 200, 500] : [250, 100, 250],
            data: { url: url || './', timestamp: Date.now() }
        };

        if (icon) notifOptions.icon = icon;
        if (badge) notifOptions.badge = badge;

        event.waitUntil(
            self.registration.showNotification(title, notifOptions)
        );
    }
});

// Membuka atau memfokuskan aplikasi saat notifikasi di bilah status Android diklik
self.addEventListener('notificationclick', (event) => {
    event.notification.close();
    const targetUrl = (event.notification.data && event.notification.data.url) ? event.notification.data.url : './';

    event.waitUntil(
        self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then((clientList) => {
            for (const client of clientList) {
                if ('focus' in client) {
                    return client.focus();
                }
            }
            if (self.clients.openWindow) {
                return self.clients.openWindow(targetUrl);
            }
        })
    );
});
