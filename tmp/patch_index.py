from pathlib import Path

TARGET = Path("/app/applet/app/src/main/assets/www/index.html")
src = TARGET.read_text(encoding="utf-8")

def replace_exact(old: str, new: str, label: str):
    global src
    count = src.count(old)
    assert count == 1, f"[{label}] Expected 1 match, got {count}"
    src = src.replace(old, new, 1)

# 1. Canvas image compression defaults (600-800px q=0.68 for general/1:1, 800-1000px q=0.78 for proofs)
replace_exact(
    "        function compressImageToDataUrl(file, maxSide = 820, quality = 0.72) {",
    "        function compressImageToDataUrl(file, maxSide = 720, quality = 0.68) {",
    "compressImageToDataUrl default"
)
replace_exact(
    "        function compressSquareImageToDataUrl(file, targetSize = 720, quality = 0.76) {",
    "        function compressSquareImageToDataUrl(file, targetSize = 720, quality = 0.68) {",
    "compressSquareImageToDataUrl default"
)
replace_exact(
    "        function pickSquareCroppedImageDataUrl(file, title = 'Sesuaikan Foto 1:1', targetSize = 720, quality = 0.76) {",
    "        function pickSquareCroppedImageDataUrl(file, title = 'Sesuaikan Foto 1:1', targetSize = 720, quality = 0.68) {",
    "pickSquareCroppedImageDataUrl default"
)

# 2. Render broadcast carousel + refreshAndShowBroadcastsOnOpen + status_notifications + app_config + server_configs (RTDB-first + lazy broadcast image)
replace_exact(
"""            } else if (item.imageSrc && imgEl) {
                stopVideoEl();
                posterEl?.classList.add('hidden');
                imgEl.classList.remove('hidden');
                imgEl.src = item.imageSrc;""",
"""            } else if ((item.imageSrc || item.hasImage) && imgEl) {
                stopVideoEl();
                posterEl?.classList.add('hidden');
                if (item.imageSrc) {
                    imgEl.classList.remove('hidden');
                    imgEl.src = item.imageSrc;
                } else {
                    showTextPoster();
                    if (item.id && typeof gsFetchLazyFirestoreImage === 'function') {
                        const bcId = item.id;
                        gsFetchLazyFirestoreImage('broadcasts', bcId, ['imageUrl', 'imageData'], item.updatedAt || item.createdAt || '').then((fetched) => {
                            const url = fetched && (isSafeImageSrc(fetched.imageUrl) ? fetched.imageUrl : (isSafeImageSrc(fetched.imageData) ? fetched.imageData : ''));
                            if (url) {
                                item.imageSrc = url;
                                const activeNow = activeBroadcastList[currentBroadcastIndex];
                                if (activeNow && activeNow.id === bcId) {
                                    posterEl?.classList.add('hidden');
                                    imgEl.classList.remove('hidden');
                                    imgEl.src = url;
                                }
                            }
                        }).catch(() => {});
                    }
                }""",
    "renderBroadcastCarousel lazy image"
)

replace_exact(
"""        async function refreshAndShowBroadcastsOnOpen(resetIndex = true) {
            if (window.__openedFromNotifClick) return;

            const cached = loadBroadcastCache();
            if (cached.length > 0 && activeBroadcastList.length === 0) {
                activeBroadcastList = cached;
            }
            if (activeBroadcastList.length > 0 && canShowBroadcastNow()) {
                openBroadcastModalWithTimer(resetIndex);
            }

            if (!db) return;
            const now = Date.now();
            const liveCfgReady = Boolean(unsubBroadcasts && unsubAppConfigUpdate && unsubServerConfigsUpdate);
            if (liveCfgReady && resetIndex) return;
            if ((now - lastBroadcastFetchMs) < (liveCfgReady ? 300000 : 15000)) return;
            if (isFirestoreQuotaCoolingDown()) return;
            lastBroadcastFetchMs = now;
            try {
                await ensureFirebaseAuth();
                const [snapCol, singleDocSnap, drvUpdSnap, srvCfgSnap] = await Promise.all([
                    getPublicCol('broadcasts').orderBy('createdAt', 'desc').limit(8).get().catch(() => null),
                    getPublicDoc('app_config', 'broadcast').get().catch(() => null),
                    getPublicDoc('app_config', 'driver_update').get().catch(() => null),
                    getPublicCol('server_configs').get().catch(() => null)
                ]);
                if (srvCfgSnap && !srvCfgSnap.empty) {
                    srvCfgSnap.forEach(d => {
                        globalConfigUpdateDocs[`server_configs:${d.id}`] = d.data();
                    });
                }
                if (drvUpdSnap && drvUpdSnap.exists) {
                    globalConfigUpdateDocs['app_config:driver_update'] = drvUpdSnap.data();
                }
                if (evaluateAdminUpdateState() || isAppMaintenanceActive) return;

                const rawList = [];
                if (snapCol && !snapCol.empty) {
                    snapCol.forEach(d => rawList.push({ id: d.id, ...d.data() }));
                }
                if (singleDocSnap && singleDocSnap.exists) {
                    rawList.push({ id: singleDocSnap.id, ...singleDocSnap.data() });
                }
                const normalized = normalizeBroadcastDocs(rawList);
                activeBroadcastList = normalized;
                saveBroadcastCache(normalized);
                if (normalized.length > 0 && !window.__openedFromNotifClick && canShowBroadcastNow()) {
                    const modalAlreadyOpen = !document.getElementById('modal-broadcast')?.classList.contains('hidden');
                    if (!modalAlreadyOpen) {
                        openBroadcastModalWithTimer(resetIndex);
                    } else {
                        renderBroadcastCarousel();
                    }
                } else {
                    closeBroadcastModal();
                }
            } catch (_) {}
        }""",
"""        async function refreshAndShowBroadcastsOnOpen(resetIndex = true) {
            if (window.__openedFromNotifClick) return;

            const cached = loadBroadcastCache();
            if (cached.length > 0 && activeBroadcastList.length === 0) {
                activeBroadcastList = cached;
            }
            if (activeBroadcastList.length > 0 && canShowBroadcastNow()) {
                openBroadcastModalWithTimer(resetIndex);
            }

            const now = Date.now();
            const liveCfgReady = Boolean(unsubBroadcasts && unsubAppConfigUpdate && unsubServerConfigsUpdate);
            if (liveCfgReady && resetIndex) return;
            if ((now - lastBroadcastFetchMs) < (liveCfgReady ? 300000 : 15000)) return;
            lastBroadcastFetchMs = now;
            try {
                // RTDB-FIRST + Session Cache
                const [rtdbBcMap, rtdbAppCfgMap, rtdbSrvCfgMap] = await Promise.all([
                    rtdbFetchLimitedMap('rtdb_broadcasts', 'createdAt', 8, 3400).catch(() => null),
                    rtdbFetchSessionCached('app_config', 'rtdb_app_config', 90000).catch(() => null),
                    rtdbFetchSessionCached('server_configs', 'rtdb_server_configs', 90000).catch(() => null)
                ]);
                if (rtdbSrvCfgMap && typeof rtdbSrvCfgMap === 'object') {
                    Object.entries(rtdbSrvCfgMap).forEach(([k, v]) => {
                        if (v && typeof v === 'object') globalConfigUpdateDocs[`server_configs:${k}`] = v;
                    });
                }
                if (rtdbAppCfgMap && typeof rtdbAppCfgMap === 'object') {
                    Object.entries(rtdbAppCfgMap).forEach(([k, v]) => {
                        if (v && typeof v === 'object') globalConfigUpdateDocs[`app_config:${k}`] = v;
                    });
                }

                const rawList = [];
                if (rtdbBcMap && typeof rtdbBcMap === 'object') {
                    rtdbMapToArray(rtdbBcMap, 'id').forEach((d) => rawList.push(d));
                }
                if (rtdbAppCfgMap && rtdbAppCfgMap.broadcast && typeof rtdbAppCfgMap.broadcast === 'object') {
                    rawList.push({ id: 'broadcast', ...rtdbAppCfgMap.broadcast });
                }

                if (rawList.length === 0 && !rtdbBcMap && db && !isFirestoreQuotaCoolingDown()) {
                    await ensureFirebaseAuth();
                    const [snapCol, singleDocSnap, drvUpdSnap, srvCfgSnap] = await Promise.all([
                        getPublicCol('broadcasts').orderBy('createdAt', 'desc').limit(8).get().catch(() => null),
                        getPublicDoc('app_config', 'broadcast').get().catch(() => null),
                        getPublicDoc('app_config', 'driver_update').get().catch(() => null),
                        getPublicCol('server_configs').get().catch(() => null)
                    ]);
                    if (srvCfgSnap && !srvCfgSnap.empty) {
                        srvCfgSnap.forEach(d => {
                            globalConfigUpdateDocs[`server_configs:${d.id}`] = d.data();
                        });
                    }
                    if (drvUpdSnap && drvUpdSnap.exists) {
                        globalConfigUpdateDocs['app_config:driver_update'] = drvUpdSnap.data();
                    }
                    if (snapCol && !snapCol.empty) {
                        snapCol.forEach(d => rawList.push({ id: d.id, ...d.data() }));
                    }
                    if (singleDocSnap && singleDocSnap.exists) {
                        rawList.push({ id: singleDocSnap.id, ...singleDocSnap.data() });
                    }
                }

                if (evaluateAdminUpdateState() || isAppMaintenanceActive) return;

                const normalized = normalizeBroadcastDocs(rawList);
                activeBroadcastList = normalized;
                saveBroadcastCache(normalized);
                if (normalized.length > 0 && !window.__openedFromNotifClick && canShowBroadcastNow()) {
                    const modalAlreadyOpen = !document.getElementById('modal-broadcast')?.classList.contains('hidden');
                    if (!modalAlreadyOpen) {
                        openBroadcastModalWithTimer(resetIndex);
                    } else {
                        renderBroadcastCarousel();
                    }
                } else {
                    closeBroadcastModal();
                }
            } catch (_) {}
        }""",
    "refreshAndShowBroadcastsOnOpen RTDB-first"
)

replace_exact(
"""                const deliveredList = Array.isArray(n.deliveredTo) ? n.deliveredTo.map(x => String(x)) : [];
                if (!deliveredList.includes(myId) && db && typeof firebase !== 'undefined' && firebase.firestore?.FieldValue?.arrayUnion) {
                    getPublicDoc('status_notifications', docId).update({
                        deliveredTo: firebase.firestore.FieldValue.arrayUnion(myId)
                    }).catch(() => {});
                }
            });
        }

        function startAdminStatusNotificationListener() {
            if (!db) return;
            if (!unsubStatusNotifications) {
                unsubStatusNotifications = getPublicCol('status_notifications').orderBy('createdAt', 'desc').limit(15).onSnapshot((snapshot) => {
                    const list = [];
                    snapshot.forEach(d => list.push({ id: d.id, ...d.data() }));
                    list.sort((a, b) => (Number(b.createdAt) || 0) - (Number(a.createdAt) || 0));
                    cachedAdminStatusNotifs = list;
                    processAdminStatusNotifications(list);
                }, () => {});
            } else {
                processAdminStatusNotifications(cachedAdminStatusNotifs);
            }
        }

        function startAdminBroadcastAndUpdateListeners() {
            if (!db) return;
            if (!unsubBroadcasts) {
                unsubBroadcasts = getPublicCol('broadcasts').orderBy('createdAt', 'desc').limit(8).onSnapshot((snapshot) => {
                    const rawList = [];
                    snapshot.forEach(d => rawList.push({ id: d.id, ...d.data() }));
                    const prevCount = activeBroadcastList.length;
                    activeBroadcastList = normalizeBroadcastDocs(rawList);
                    saveBroadcastCache(activeBroadcastList);
                    const modalEl = document.getElementById('modal-broadcast');
                    if (modalEl && !modalEl.classList.contains('hidden')) {
                        if (activeBroadcastList.length === 0) closeBroadcastModal();
                        else renderBroadcastCarousel();
                    } else if (prevCount === 0 && activeBroadcastList.length > 0 && !window.__openedFromNotifClick && canShowBroadcastNow() && !window.__initialBroadcastPromptDone) {
                        window.__initialBroadcastPromptDone = true;
                        openBroadcastModalWithTimer(true);
                    }
                }, () => {});
            }

            if (!unsubAppConfigUpdate) {
                unsubAppConfigUpdate = getPublicCol('app_config').onSnapshot((snapshot) => {
                    let foodCfgUpdated = false;
                    snapshot.forEach(d => {
                        const data = d.data();
                        globalConfigUpdateDocs[`app_config:${d.id}`] = data;
                        if (d.id === 'rtdb_config' && data && typeof data.rtdbUrl === 'string' && data.rtdbUrl.startsWith('https://')) {
                            const cleanRtdb = data.rtdbUrl.replace(/\/+$/, '');
                            try {
                                localStorage.setItem('gageh_rtdb_base_url_v1', cleanRtdb);
                                cachedRtdbBaseUrl = cleanRtdb;
                                if (hasNativeAndroidBridge() && typeof window.AndroidBridge.syncRtdbBaseUrl === 'function') {
                                    window.AndroidBridge.syncRtdbBaseUrl(cleanRtdb);
                                }
                            } catch (_) {}
                        }
                        if (d.id === 'food_config' && data) {
                            foodServiceConfig = {
                                isOnline: data.isOnline !== false,
                                scheduleEnabled: Boolean(data.scheduleEnabled),
                                openTime: String(data.openTime || '06:00'),
                                closeTime: String(data.closeTime || '22:00'),
                                qrisImageUrl: String(data.qrisImageUrl || '')
                            };
                            foodCfgUpdated = true;
                        }
                    });
                    if (foodCfgUpdated && typeof renderFoodConfigUiState === 'function') {
                        renderFoodConfigUiState();
                    }
                    evaluateAdminUpdateState();
                }, () => {});
            }

            if (!unsubServerConfigsUpdate) {
                unsubServerConfigsUpdate = getPublicCol('server_configs').onSnapshot((snapshot) => {
                    snapshot.forEach(d => {
                        globalConfigUpdateDocs[`server_configs:${d.id}`] = d.data();
                    });
                    evaluateAdminUpdateState();
                }, () => {});
            }

            startAdminStatusNotificationListener();
        }""",
"""                const deliveredList = Array.isArray(n.deliveredTo) ? n.deliveredTo.map(x => String(x)) : [];
                if (!deliveredList.includes(myId)) {
                    rtdbRequest(`rtdb_status_notifications/${docId}/deliveredTo`, 'PUT', [...deliveredList, myId], 3200).catch(() => {});
                    if (db && !isFirestoreQuotaCoolingDown() && typeof firebase !== 'undefined' && firebase.firestore?.FieldValue?.arrayUnion) {
                        getPublicDoc('status_notifications', docId).update({
                            deliveredTo: firebase.firestore.FieldValue.arrayUnion(myId)
                        }).catch(() => {});
                    }
                }
            });
        }

        function startAdminStatusNotificationListener() {
            if (!unsubStatusNotifications) {
                let alive = true;
                const poll = async () => {
                    if (!alive || isLoggingOut) return;
                    try {
                        const rawMap = await rtdbFetchLimitedMap('rtdb_status_notifications', 'createdAt', 15, 3400);
                        if (!alive || !rawMap || typeof rawMap !== 'object') return;
                        const list = rtdbMapToArray(rawMap, 'id');
                        list.sort((a, b) => (Number(b.createdAt) || 0) - (Number(a.createdAt) || 0));
                        cachedAdminStatusNotifs = list;
                        processAdminStatusNotifications(list);
                    } catch (_) {}
                };
                poll();
                const timer = setInterval(poll, 18000);
                unsubStatusNotifications = () => { alive = false; clearInterval(timer); };
            } else {
                processAdminStatusNotifications(cachedAdminStatusNotifs);
            }
        }

        function _applyAppConfigMapFromRtdb(cfgMap) {
            if (!cfgMap || typeof cfgMap !== 'object') return;
            let foodCfgUpdated = false;
            Object.entries(cfgMap).forEach(([docId, data]) => {
                if (!data || typeof data !== 'object') return;
                globalConfigUpdateDocs[`app_config:${docId}`] = data;
                if (docId === 'rtdb_config' && typeof data.rtdbUrl === 'string' && data.rtdbUrl.startsWith('https://')) {
                    const cleanRtdb = data.rtdbUrl.replace(/\\/+$/, '');
                    try {
                        localStorage.setItem('gageh_rtdb_base_url_v1', cleanRtdb);
                        cachedRtdbBaseUrl = cleanRtdb;
                        if (hasNativeAndroidBridge() && typeof window.AndroidBridge.syncRtdbBaseUrl === 'function') {
                            window.AndroidBridge.syncRtdbBaseUrl(cleanRtdb);
                        }
                    } catch (_) {}
                }
                if (docId === 'food_config') {
                    foodServiceConfig = {
                        isOnline: data.isOnline !== false,
                        scheduleEnabled: Boolean(data.scheduleEnabled),
                        openTime: String(data.openTime || '06:00'),
                        closeTime: String(data.closeTime || '22:00'),
                        qrisImageUrl: String(data.qrisImageUrl || foodServiceConfig?.qrisImageUrl || '')
                    };
                    foodCfgUpdated = true;
                }
            });
            if (foodCfgUpdated && typeof renderFoodConfigUiState === 'function') {
                renderFoodConfigUiState();
            }
            evaluateAdminUpdateState();
        }

        function startAdminBroadcastAndUpdateListeners() {
            if (!unsubBroadcasts) {
                let alive = true;
                const pollBc = async () => {
                    if (!alive || isLoggingOut) return;
                    try {
                        const rawMap = await rtdbFetchLimitedMap('rtdb_broadcasts', 'createdAt', 8, 3400);
                        if (!alive || !rawMap || typeof rawMap !== 'object') return;
                        const rawList = rtdbMapToArray(rawMap, 'id');
                        const prevCount = activeBroadcastList.length;
                        activeBroadcastList = normalizeBroadcastDocs(rawList);
                        saveBroadcastCache(activeBroadcastList);
                        const modalEl = document.getElementById('modal-broadcast');
                        if (modalEl && !modalEl.classList.contains('hidden')) {
                            if (activeBroadcastList.length === 0) closeBroadcastModal();
                            else renderBroadcastCarousel();
                        } else if (prevCount === 0 && activeBroadcastList.length > 0 && !window.__openedFromNotifClick && canShowBroadcastNow() && !window.__initialBroadcastPromptDone) {
                            window.__initialBroadcastPromptDone = true;
                            openBroadcastModalWithTimer(true);
                        }
                    } catch (_) {}
                };
                pollBc();
                const timer = setInterval(pollBc, 25000);
                unsubBroadcasts = () => { alive = false; clearInterval(timer); };
            }

            if (!unsubAppConfigUpdate) {
                let alive = true;
                const pollAppCfg = async () => {
                    if (!alive) return;
                    try {
                        const cfgMap = await rtdbFetchSessionCached('app_config', 'rtdb_app_config', 90000);
                        if (alive && cfgMap) _applyAppConfigMapFromRtdb(cfgMap);
                    } catch (_) {}
                };
                pollAppCfg();
                const timer = setInterval(pollAppCfg, 90000);
                unsubAppConfigUpdate = () => { alive = false; clearInterval(timer); };
            }

            if (!unsubServerConfigsUpdate) {
                let alive = true;
                const pollSrvCfg = async () => {
                    if (!alive) return;
                    try {
                        const srvMap = await rtdbFetchSessionCached('server_configs', 'rtdb_server_configs', 90000);
                        if (alive && srvMap && typeof srvMap === 'object') {
                            Object.entries(srvMap).forEach(([docId, data]) => {
                                if (data && typeof data === 'object') {
                                    globalConfigUpdateDocs[`server_configs:${docId}`] = data;
                                }
                            });
                            evaluateAdminUpdateState();
                        }
                    } catch (_) {}
                };
                pollSrvCfg();
                const timer = setInterval(pollSrvCfg, 90000);
                unsubServerConfigsUpdate = () => { alive = false; clearInterval(timer); };
            }

            startAdminStatusNotificationListener();
        }""",
    "status_notifications, broadcasts, app_config, server_configs RTDB listeners"
)

# 3. Upgrade rtdbRequest (support ?query & extraHeaders/ETag), add rtdbRunTransaction, rtdbAppendBalanceLog, session cache helpers, gsAppImgCache (IndexedDB), gsFetchLazyFirestoreImage, gsHydrateLazyImageElements, sanitizeObjForRtdb, buildLightRtdbAccountPayload, rtdbMirrorGenericDoc
replace_exact(
"""        async function rtdbRequest(path, method = 'GET', bodyObj = null, timeoutMs = 4500) {
            const base = await resolveActiveRtdbBaseUrl(2600);
            if (!base) return { ok: false, notProvisioned: true, data: null };
            const cleanPath = String(path || '').replace(/^\/+|\/+$/g, '');
            const idToken = getFastCachedFirebaseIdToken() || await getOptionalFirebaseIdToken().catch(() => '');
            const execFetch = async (useAuth) => {
                const controller = new AbortController();
                const timer = setTimeout(() => controller.abort(), timeoutMs);
                try {
                    const qs = (useAuth && idToken) ? `?auth=${encodeURIComponent(idToken)}` : '';
                    const url = cleanPath ? `${base}/${cleanPath}.json${qs}` : `${base}/.json${qs}`;
                    const init = {
                        method,
                        signal: controller.signal,
                        headers: bodyObj !== null ? { 'Content-Type': 'application/json' } : {}
                    };
                    if (bodyObj !== null) init.body = JSON.stringify(bodyObj);
                    const resp = await fetch(url, init);
                    if (resp.status === 404) {
                        cachedRtdbBaseUrl = '';
                        try { localStorage.removeItem(RTDB_BASE_URL_STORAGE_KEY); } catch (_) {}
                    }
                    if (!resp.ok) {
                        return { ok: false, status: resp.status, data: null };
                    }
                    const json = await resp.json().catch(() => null);
                    return { ok: true, status: resp.status, data: json };
                } catch (_) {
                    return { ok: false, status: 0, data: null };
                } finally {
                    clearTimeout(timer);
                }
            };
            let res = await execFetch(Boolean(idToken));
            if (!res.ok && (res.status === 401 || res.status === 403) && idToken) {
                res = await execFetch(false);
            }
            return res;
        }

        function buildLightRtdbAccountPayload(role, doc) {
            if (!doc) return null;
            const id = String(doc.id || doc.docId || '').trim();
            if (!id) return null;
            const cleanRole = String(role || doc.role || '').trim().toLowerCase();
            if (cleanRole === 'merchant') {
                return {
                    id,
                    role: 'merchant',
                    merchantName: doc.merchantName || doc.storeName || doc.name || 'Merchant',
                    storeName: doc.storeName || doc.merchantName || doc.name || 'Merchant',
                    ownerName: doc.ownerName || '',
                    name: doc.merchantName || doc.storeName || doc.name || 'Merchant',
                    wa: doc.wa || '',
                    email: String(doc.email || '').trim().toLowerCase(),
                    googleUid: String(doc.googleUid || '').trim(),
                    landmark: doc.landmark || '',
                    bankName: doc.bankName || '',
                    bankAccountNumber: doc.bankAccountNumber || '',
                    bankAccountHolder: doc.bankAccountHolder || '',
                    balance: Number(doc.balance || 0),
                    isOnline: Boolean(doc.isOnline),
                    isOnlineUpdatedAt: Number(doc.isOnlineUpdatedAt || 0),
                    activationStatus: doc.activationStatus || (doc.isActivated ? 'approved' : 'pending'),
                    isActivated: Boolean(doc.isActivated || doc.activationStatus === 'approved'),
                    isSuspended: Boolean(doc.isSuspended || doc.suspended || doc.suspendedByAdmin),
                    suspendedReason: doc.suspendedReason || doc.suspendReason || '',
                    suspendedAt: doc.suspendedAt || null,
                    deletedByAdmin: Boolean(doc.deletedByAdmin),
                    status: doc.status || '',
                    server: doc.server ? String(doc.server).trim() : DEFAULT_ACCOUNT_SERVER,
                    lat: doc.lat ?? null,
                    lng: doc.lng ?? null,
                    hasStorePhotos: true,
                    createdAt: Number(doc.createdAt || 0),
                    updatedAt: Date.now()
                };
            }
            if (cleanRole === 'driver') {
                const hasPhoto = (typeof hasDriverFormalPhoto === 'function' && hasDriverFormalPhoto(doc)) || Boolean(doc.hasFormalPhotoCached);
                return {
                    id,
                    role: 'driver',
                    name: doc.name || 'Driver',
                    wa: doc.wa || '',
                    plat: doc.plat || '',
                    vehicle: doc.vehicle || 'Bike',
                    email: String(doc.email || '').trim().toLowerCase(),
                    googleUid: String(doc.googleUid || '').trim(),
                    balance: Number(doc.balance || 0),
                    isOnline: Boolean(doc.isOnline),
                    isBusy: Boolean(doc.isBusy),
                    activeOrderId: doc.activeOrderId || null,
                    activationStatus: doc.activationStatus || (doc.isActivated ? 'approved' : 'pending'),
                    isActivated: Boolean(doc.isActivated || doc.activationStatus === 'approved'),
                    isSuspended: Boolean(doc.isSuspended || doc.suspended || doc.suspendedByAdmin),
                    suspendedReason: doc.suspendedReason || doc.suspendReason || '',
                    suspendedAt: doc.suspendedAt || null,
                    deletedByAdmin: Boolean(doc.deletedByAdmin),
                    status: doc.status || '',
                    server: doc.server ? String(doc.server).trim() : DEFAULT_ACCOUNT_SERVER,
                    lat: doc.lat ?? null,
                    lng: doc.lng ?? null,
                    hasFormalPhotoCached: hasPhoto,
                    __lightProjection: true,
                    createdAt: Number(doc.createdAt || 0),
                    updatedAt: Date.now()
                };
            }
            return null;
        }""",
"""        async function rtdbRequest(path, method = 'GET', bodyObj = null, timeoutMs = 4500, extraHeaders = null) {
            const base = await resolveActiveRtdbBaseUrl(2600);
            if (!base) return { ok: false, notProvisioned: true, data: null, etag: '' };
            const rawPath = String(path || '');
            const qIdx = rawPath.indexOf('?');
            const cleanPath = (qIdx >= 0 ? rawPath.slice(0, qIdx) : rawPath).replace(/^\\/+|\\/+$/g, '');
            const extraQuery = qIdx >= 0 ? rawPath.slice(qIdx + 1).replace(/^[?&]+/, '') : '';
            const idToken = getFastCachedFirebaseIdToken() || await getOptionalFirebaseIdToken().catch(() => '');
            const execFetch = async (useAuth) => {
                const controller = new AbortController();
                const timer = setTimeout(() => controller.abort(), timeoutMs);
                try {
                    const qp = [];
                    if (extraQuery) qp.push(extraQuery);
                    if (useAuth && idToken) qp.push(`auth=${encodeURIComponent(idToken)}`);
                    const qs = qp.length ? `?${qp.join('&')}` : '';
                    const url = cleanPath ? `${base}/${cleanPath}.json${qs}` : `${base}/.json${qs}`;
                    const headers = {};
                    if (bodyObj !== null) headers['Content-Type'] = 'application/json';
                    if (extraHeaders && typeof extraHeaders === 'object') {
                        Object.assign(headers, extraHeaders);
                    }
                    const init = {
                        method,
                        signal: controller.signal,
                        headers
                    };
                    if (bodyObj !== null) init.body = JSON.stringify(bodyObj);
                    const resp = await fetch(url, init);
                    if (resp.status === 404) {
                        cachedRtdbBaseUrl = '';
                        try { localStorage.removeItem(RTDB_BASE_URL_STORAGE_KEY); } catch (_) {}
                    }
                    const etag = (resp.headers && typeof resp.headers.get === 'function') ? (resp.headers.get('ETag') || '') : '';
                    const json = await resp.json().catch(() => null);
                    if (!resp.ok) {
                        return { ok: false, status: resp.status, data: json, etag };
                    }
                    return { ok: true, status: resp.status, data: json, etag };
                } catch (_) {
                    return { ok: false, status: 0, data: null, etag: '' };
                } finally {
                    clearTimeout(timer);
                }
            };
            let res = await execFetch(Boolean(idToken));
            if (!res.ok && (res.status === 401 || res.status === 403) && idToken) {
                res = await execFetch(false);
            }
            return res;
        }

        async function rtdbRunTransaction(path, updaterFn, maxAttempts = 10) {
            const cleanPath = String(path || '').replace(/^\\/+|\\/+$/g, '');
            if (!cleanPath || typeof updaterFn !== 'function') {
                return { committed: false, error: 'Parameter transaksi RTDB tidak valid.' };
            }
            let lastErr = '';
            for (let attempt = 0; attempt < maxAttempts; attempt++) {
                const getRes = await rtdbRequest(cleanPath, 'GET', null, 4500, { 'X-Firebase-ETag': 'true' });
                if (!getRes.ok) {
                    lastErr = getRes.notProvisioned ? 'RTDB belum dikonfigurasi' : `HTTP ${getRes.status || 0}`;
                    await new Promise((r) => setTimeout(r, 120 + attempt * 60));
                    continue;
                }
                const currentVal = getRes.data;
                let nextVal;
                try {
                    nextVal = await updaterFn(currentVal);
                } catch (e) {
                    return { committed: false, aborted: true, error: e?.message || 'Transaksi dibatalkan' };
                }
                if (nextVal === undefined) {
                    return { committed: false, aborted: true, data: currentVal };
                }
                const etag = getRes.etag || 'null_etag';
                const putRes = await rtdbRequest(cleanPath, 'PUT', nextVal, 4500, { 'If-Match': etag });
                if (putRes.ok) {
                    return { committed: true, data: putRes.data !== undefined && putRes.data !== null ? putRes.data : nextVal };
                }
                if (putRes.status === 412) {
                    await new Promise((r) => setTimeout(r, 90 + Math.floor(Math.random() * 140)));
                    continue;
                }
                lastErr = `HTTP ${putRes.status || 0}`;
                await new Promise((r) => setTimeout(r, 150 + attempt * 60));
            }
            return { committed: false, error: lastErr || 'Konflik transaksi RTDB' };
        }

        async function rtdbAppendBalanceLog(role, accountId, entryObj) {
            try {
                const roleKey = String(role || '').toLowerCase() === 'merchant' ? 'merchants' : 'drivers';
                const id = String(accountId || '').trim();
                if (!id) return false;
                const ts = Number(entryObj?.createdAt || Date.now());
                const logId = `${ts}_${Math.random().toString(36).slice(2, 7)}`;
                const payload = sanitizeObjForRtdb({
                    id: logId,
                    accountId: id,
                    role: roleKey === 'merchants' ? 'merchant' : 'driver',
                    ...(entryObj || {}),
                    createdAt: ts
                });
                const res = await rtdbRequest(`rtdb_balance_logs/${roleKey}/${id}/${logId}`, 'PUT', payload, 3500);
                return Boolean(res?.ok);
            } catch (_) {
                return false;
            }
        }

        const _rtdbSessionNodeCache = new Map();
        async function rtdbFetchSessionCached(cacheKey, path, ttlMs = 90000) {
            const now = Date.now();
            const hit = _rtdbSessionNodeCache.get(cacheKey);
            if (hit && (now - hit.ts) < ttlMs) return hit.data;
            const res = await rtdbRequest(path, 'GET', null, 3400).catch(() => null);
            if (res && res.ok) {
                _rtdbSessionNodeCache.set(cacheKey, { ts: now, data: res.data });
                return res.data;
            }
            return hit ? hit.data : null;
        }

        async function rtdbFetchLimitedMap(nodeName, orderByField, limitCount = 20, timeoutMs = 3600) {
            const indexedPath = `${nodeName}?orderBy=${encodeURIComponent('"' + orderByField + '"')}&limitToLast=${Number(limitCount || 20)}`;
            const res = await rtdbRequest(indexedPath, 'GET', null, timeoutMs).catch(() => null);
            if (res && res.ok) return res.data;
            if (res && res.status === 400) {
                const rawRes = await rtdbRequest(nodeName, 'GET', null, timeoutMs).catch(() => null);
                return (rawRes && rawRes.ok) ? rawRes.data : null;
            }
            return null;
        }

        const gsAppImgCache = (() => {
            const mem = new Map();
            let dbProm = null;
            const openDb = () => {
                if (dbProm) return dbProm;
                dbProm = new Promise((resolve) => {
                    if (typeof indexedDB === 'undefined') return resolve(null);
                    try {
                        const req = indexedDB.open('gs_app_img_cache_v1', 1);
                        req.onupgradeneeded = () => {
                            try {
                                const dbi = req.result;
                                if (!dbi.objectStoreNames.contains('images')) {
                                    dbi.createObjectStore('images', { keyPath: 'key' });
                                }
                            } catch (_) {}
                        };
                        req.onsuccess = () => resolve(req.result);
                        req.onerror = () => resolve(null);
                    } catch (_) {
                        resolve(null);
                    }
                });
                return dbProm;
            };
            const get = async (key) => {
                if (!key) return null;
                if (mem.has(key)) return mem.get(key);
                const dbi = await openDb();
                if (!dbi) return null;
                return await new Promise((resolve) => {
                    try {
                        const tx = dbi.transaction('images', 'readonly');
                        const req = tx.objectStore('images').get(key);
                        req.onsuccess = () => {
                            const rec = req.result || null;
                            if (rec && rec.data) {
                                mem.set(key, rec.data);
                                if (mem.size > 160) {
                                    const first = mem.keys().next().value;
                                    if (first) mem.delete(first);
                                }
                                resolve(rec.data);
                            } else {
                                resolve(null);
                            }
                        };
                        req.onerror = () => resolve(null);
                    } catch (_) {
                        resolve(null);
                    }
                });
            };
            const set = async (key, data) => {
                if (!key || !data) return;
                mem.set(key, data);
                if (mem.size > 160) {
                    const first = mem.keys().next().value;
                    if (first) mem.delete(first);
                }
                const dbi = await openDb();
                if (!dbi) return;
                try {
                    const tx = dbi.transaction('images', 'readwrite');
                    tx.objectStore('images').put({ key, data, savedAt: Date.now() });
                } catch (_) {}
            };
            return { get, set };
        })();

        const _gsImgInFlight = new Map();
        async function gsFetchLazyFirestoreImage(colName, docId, fieldPaths = [], verTag = '') {
            const col = String(colName || '').trim();
            const id = String(docId || '').trim();
            if (!col || !id) return null;
            const fieldsList = Array.isArray(fieldPaths) ? fieldPaths.filter(Boolean) : [];
            const cacheKey = `${col}:${id}:${fieldsList.join(',')}:${String(verTag || '')}`;
            const cached = await gsAppImgCache.get(cacheKey);
            if (cached) return cached;
            if (_gsImgInFlight.has(cacheKey)) return _gsImgInFlight.get(cacheKey);

            const task = (async () => {
                try {
                    if (isFirestoreQuotaCoolingDown()) return null;
                    let data = await fetchFirestoreDocViaRestSafe(col, id, 4500, fieldsList.length ? fieldsList : null).catch(() => null);
                    if (!data && db && !isFirestoreQuotaCoolingDown()) {
                        const parts = col.split('/').filter(Boolean);
                        let snap = null;
                        if (parts.length === 1) {
                            snap = await getPublicDoc(parts[0], id).get().catch(() => null);
                        } else if (parts.length === 3) {
                            snap = await getPublicDoc(parts[0], parts[1]).collection(parts[2]).doc(id).get().catch(() => null);
                        }
                        if (snap && snap.exists) data = snap.data() || null;
                    }
                    if (!data) return null;
                    const picked = {};
                    const checkKeys = fieldsList.length ? fieldsList : Object.keys(data);
                    let hasAny = false;
                    checkKeys.forEach((f) => {
                        const v = data[f];
                        if (typeof v === 'string' && isSafeImageSrc(v)) {
                            picked[f] = v;
                            hasAny = true;
                        } else if (Array.isArray(v)) {
                            const safeArr = v.filter((x) => isSafeImageSrc(x));
                            if (safeArr.length) {
                                picked[f] = safeArr;
                                hasAny = true;
                            }
                        }
                    });
                    if (hasAny) {
                        await gsAppImgCache.set(cacheKey, picked);
                        return picked;
                    }
                    return null;
                } catch (_) {
                    return null;
                } finally {
                    _gsImgInFlight.delete(cacheKey);
                }
            })();
            _gsImgInFlight.set(cacheKey, task);
            return task;
        }

        function _extractFirstSafeImgFromMap(obj, fieldsList) {
            if (!obj || typeof obj !== 'object') return '';
            for (const f of fieldsList) {
                const v = obj[f];
                if (typeof v === 'string' && isSafeImageSrc(v)) return v;
                if (Array.isArray(v)) {
                    const hit = v.find((x) => isSafeImageSrc(x));
                    if (hit) return hit;
                }
            }
            return '';
        }

        function gsHydrateLazyImageElement(el) {
            if (!el || el.dataset.gsLazyLoaded === '1' || el.dataset.gsLazyLoading === '1') return;
            const col = el.dataset.gsLazyCol || '';
            const docId = el.dataset.gsLazyDoc || '';
            const fields = String(el.dataset.gsLazyFields || '').split(',').map((s) => s.trim()).filter(Boolean);
            const ver = el.dataset.gsLazyVer || '';
            if (!col || !docId || !fields.length) return;
            el.dataset.gsLazyLoading = '1';
            gsFetchLazyFirestoreImage(col, docId, fields, ver).then((res) => {
                el.dataset.gsLazyLoading = '0';
                const srcVal = _extractFirstSafeImgFromMap(res, fields);
                if (!srcVal) return;
                el.dataset.gsLazyLoaded = '1';
                if (el.tagName === 'IMG') {
                    el.src = srcVal;
                    el.classList.remove('hidden');
                } else {
                    const imgClass = el.dataset.gsImgClass || 'w-full h-full object-cover';
                    const altText = escapeHtml(el.dataset.gsImgAlt || 'Foto');
                    el.innerHTML = `<img src="${srcVal}" alt="${altText}" class="${imgClass}">`;
                }
            }).catch(() => {
                el.dataset.gsLazyLoading = '0';
            });
        }

        let _gsLazyObserver = null;
        function gsHydrateLazyImageElements(rootEl = document) {
            if (!rootEl || typeof rootEl.querySelectorAll !== 'function') return;
            const nodes = rootEl.querySelectorAll('[data-gs-lazy-col][data-gs-lazy-doc]');
            if (!nodes.length) return;
            if (typeof IntersectionObserver !== 'function') {
                nodes.forEach((n) => gsHydrateLazyImageElement(n));
                return;
            }
            if (!_gsLazyObserver) {
                _gsLazyObserver = new IntersectionObserver((entries) => {
                    entries.forEach((entry) => {
                        if (entry.isIntersecting) {
                            _gsLazyObserver.unobserve(entry.target);
                            gsHydrateLazyImageElement(entry.target);
                        }
                    });
                }, { rootMargin: '120px' });
            }
            nodes.forEach((n) => {
                if (n.dataset.gsLazyLoaded !== '1' && n.dataset.gsLazyObserved !== '1') {
                    n.dataset.gsLazyObserved = '1';
                    _gsLazyObserver.observe(n);
                }
            });
        }

        function buildLightRtdbAccountPayload(role, doc) {
            if (!doc) return null;
            const id = String(doc.id || doc.docId || '').trim();
            if (!id) return null;
            const cleanRole = String(role || doc.role || '').trim().toLowerCase();
            if (cleanRole === 'merchant') {
                const hasOwnerPhoto = Boolean(doc.hasOwnerPhoto || isSafeImageSrc(doc.ownerPhoto));
                const hasFrontPhoto = Boolean(doc.hasStoreFrontPhoto || doc.hasFrontPhoto || isSafeImageSrc(doc.storeFrontPhoto) || isSafeImageSrc(doc.frontPhoto));
                const hasSidePhoto = Boolean(doc.hasStoreSidePhoto || doc.hasSidePhoto || isSafeImageSrc(doc.storeSidePhoto) || isSafeImageSrc(doc.sidePhoto));
                return {
                    id,
                    role: 'merchant',
                    merchantName: doc.merchantName || doc.storeName || doc.name || 'Merchant',
                    storeName: doc.storeName || doc.merchantName || doc.name || 'Merchant',
                    ownerName: doc.ownerName || '',
                    name: doc.merchantName || doc.storeName || doc.name || 'Merchant',
                    wa: doc.wa || '',
                    email: String(doc.email || '').trim().toLowerCase(),
                    googleUid: String(doc.googleUid || '').trim(),
                    landmark: doc.landmark || '',
                    bankName: doc.bankName || '',
                    bankAccountNumber: doc.bankAccountNumber || '',
                    bankAccountHolder: doc.bankAccountHolder || '',
                    balance: Number(doc.balance || 0),
                    isOnline: Boolean(doc.isOnline),
                    isOnlineUpdatedAt: Number(doc.isOnlineUpdatedAt || 0),
                    activationStatus: doc.activationStatus || (doc.isActivated ? 'approved' : 'pending'),
                    isActivated: Boolean(doc.isActivated || doc.activationStatus === 'approved'),
                    isSuspended: Boolean(doc.isSuspended || doc.suspended || doc.suspendedByAdmin),
                    suspendedReason: doc.suspendedReason || doc.suspendReason || '',
                    suspendedAt: doc.suspendedAt || null,
                    deletedByAdmin: Boolean(doc.deletedByAdmin),
                    status: doc.status || '',
                    server: doc.server ? String(doc.server).trim() : DEFAULT_ACCOUNT_SERVER,
                    lat: doc.lat ?? null,
                    lng: doc.lng ?? null,
                    hasStorePhotos: hasOwnerPhoto || hasFrontPhoto || hasSidePhoto,
                    hasOwnerPhoto,
                    hasStoreFrontPhoto: hasFrontPhoto,
                    hasStoreSidePhoto: hasSidePhoto,
                    photoUpdatedAt: Number(doc.photoUpdatedAt || doc.updatedAt || doc.createdAt || 0),
                    createdAt: Number(doc.createdAt || 0),
                    updatedAt: Date.now()
                };
            }
            if (cleanRole === 'driver') {
                const hasPhoto = (typeof hasDriverFormalPhoto === 'function' && hasDriverFormalPhoto(doc)) || Boolean(doc.hasFormalPhotoCached) || Boolean(doc.hasPhoto);
                return {
                    id,
                    role: 'driver',
                    name: doc.name || 'Driver',
                    wa: doc.wa || '',
                    plat: doc.plat || '',
                    vehicle: doc.vehicle || 'Bike',
                    email: String(doc.email || '').trim().toLowerCase(),
                    googleUid: String(doc.googleUid || '').trim(),
                    balance: Number(doc.balance || 0),
                    isOnline: Boolean(doc.isOnline),
                    isBusy: Boolean(doc.isBusy),
                    activeOrderId: doc.activeOrderId || null,
                    activationStatus: doc.activationStatus || (doc.isActivated ? 'approved' : 'pending'),
                    isActivated: Boolean(doc.isActivated || doc.activationStatus === 'approved'),
                    isSuspended: Boolean(doc.isSuspended || doc.suspended || doc.suspendedByAdmin),
                    suspendedReason: doc.suspendedReason || doc.suspendReason || '',
                    suspendedAt: doc.suspendedAt || null,
                    deletedByAdmin: Boolean(doc.deletedByAdmin),
                    status: doc.status || '',
                    server: doc.server ? String(doc.server).trim() : DEFAULT_ACCOUNT_SERVER,
                    lat: doc.lat ?? null,
                    lng: doc.lng ?? null,
                    hasFormalPhotoCached: hasPhoto,
                    hasPhoto,
                    photoUpdatedAt: Number(doc.formalPhotoUpdatedAt || doc.updatedAt || doc.createdAt || 0),
                    __lightProjection: true,
                    createdAt: Number(doc.createdAt || 0),
                    updatedAt: Date.now()
                };
            }
            return null;
        }""",
    "rtdbRequest, rtdbRunTransaction, gsAppImgCache, gsHydrateLazyImageElements"
)

# 4. Upgrade sanitizeObjForRtdb + rtdbMirrorGenericDoc to strip large base64 images & set flags + mirror topups to driver/merchant subpaths + cs_reports + account_locations
replace_exact(
"""        function sanitizeObjForRtdb(obj) {
            if (!obj || typeof obj !== 'object') return {};
            const out = {};
            Object.keys(obj).forEach((k) => {
                const v = obj[k];
                if (v !== undefined && typeof v !== 'function') out[k] = v;
            });
            return out;
        }""",
"""        function sanitizeObjForRtdb(obj) {
            if (!obj || typeof obj !== 'object') return {};
            const isLargeMediaStr = (val) => {
                if (typeof val !== 'string') return false;
                if (val.startsWith('data:image/') || val.startsWith('data:video/')) return true;
                return val.length > 4000 && /^[A-Za-z0-9+/=\\s]+$/.test(val.slice(0, 128));
            };
            const out = {};
            Object.keys(obj).forEach((k) => {
                const v = obj[k];
                if (v === undefined || typeof v === 'function') return;
                if (isLargeMediaStr(v)) {
                    if (k === 'formalPhoto' || k === 'photoUrl') { out.hasFormalPhotoCached = true; out.hasPhoto = true; }
                    else if (k === 'ownerPhoto') out.hasOwnerPhoto = true;
                    else if (k === 'frontPhoto' || k === 'storeFrontPhoto') out.hasStoreFrontPhoto = true;
                    else if (k === 'sidePhoto' || k === 'storeSidePhoto') out.hasStoreSidePhoto = true;
                    else if (k === 'proofImage') out.hasProof = true;
                    else if (k === 'buyerPaymentProofUrl') out.hasBuyerProof = true;
                    else if (k === 'adminToMerchantProofUrl' || k === 'forwardedPaymentProofUrl') out.hasAdminProof = true;
                    else if (k === 'driverPhoto') out.hasDriverPhoto = true;
                    else if (k === 'qrisImageUrl') out.hasQrisImage = true;
                    else if (k === 'imageData' || k === 'imageUrl') out.hasImage = true;
                    return;
                }
                if (Array.isArray(v)) {
                    const hasMediaArr = v.some((x) => isLargeMediaStr(x));
                    if (hasMediaArr) {
                        if (k === 'photos') {
                            out.hasPhotos = true;
                            out.photoCount = v.filter(Boolean).length;
                        }
                        return;
                    }
                    out[k] = v.map((item) => (item && typeof item === 'object' ? sanitizeObjForRtdb(item) : item));
                    return;
                }
                if (v && typeof v === 'object') {
                    out[k] = sanitizeObjForRtdb(v);
                    return;
                }
                out[k] = v;
            });
            return out;
        }""",
    "sanitizeObjForRtdb media stripping"
)

replace_exact(
"""        async function rtdbMirrorGenericDoc(colName, docId, payloadObj) {
            try {
                const col = String(colName || '').trim();
                const id = String(docId || '').trim();
                if (!col || !id || !payloadObj || typeof payloadObj !== 'object') return false;
                if (col === 'passengers') {
                    return Boolean((await rtdbRequest(`rtdb_users/passengers/${id}`, 'PATCH', sanitizeObjForRtdb({ ...payloadObj, id, updatedAt: Date.now() }), 4000))?.ok);
                }
                if (['app_config', 'server_configs', 'broadcasts', 'status_notifications', 'topups', 'food_menus'].includes(col)) {
                    return Boolean((await rtdbRequest(`rtdb_${col}/${id}`, 'PATCH', sanitizeObjForRtdb({ ...payloadObj, id, updatedAt: Date.now() }), 4200))?.ok);
                }
                return false;
            } catch (_) {
                return false;
            }
        }""",
"""        async function rtdbMirrorGenericDoc(colName, docId, payloadObj) {
            try {
                const col = String(colName || '').trim();
                const id = String(docId || '').trim();
                if (!col || !id || !payloadObj || typeof payloadObj !== 'object') return false;
                const clean = sanitizeObjForRtdb({ ...payloadObj, id, updatedAt: Date.now() });
                if (col === 'passengers') {
                    return Boolean((await rtdbRequest(`rtdb_users/passengers/${id}`, 'PATCH', clean, 4000))?.ok);
                }
                if (col === 'topups') {
                    const updates = {};
                    updates[`rtdb_topups/${id}`] = clean;
                    const isMerchTop = String(clean.accountRole || '').toLowerCase() === 'merchant' || Boolean(clean.merchantId);
                    const ownerUid = String(isMerchTop ? (clean.merchantId || clean.accountId || '') : (clean.driverId || clean.accountId || '')).trim();
                    if (ownerUid) {
                        const roleSub = isMerchTop ? 'merchant' : 'driver';
                        updates[`rtdb_topups/${roleSub}/${ownerUid}/${id}`] = clean;
                        updates[`rtdb_topups_by_user/${ownerUid}/${id}`] = clean;
                    }
                    return Boolean((await rtdbRequest('', 'PATCH', updates, 4200))?.ok);
                }
                if (['app_config', 'server_configs', 'broadcasts', 'status_notifications', 'food_menus', 'cs_reports', 'account_locations'].includes(col)) {
                    return Boolean((await rtdbRequest(`rtdb_${col}/${id}`, 'PATCH', clean, 4200))?.ok);
                }
                return false;
            } catch (_) {
                return false;
            }
        }""",
    "rtdbMirrorGenericDoc topups + cs_reports + account_locations"
)

# 5. fastSyncStateFromFirebase fallback check: only hit Firestore when RTDB unavailable & not cooling down
replace_exact(
"""                        } else if (appState.activeOrderId && appState.activeOrderData?.status !== 'searching') {
                        const callData = (await rtdbFetchNode(`rtdb_calls/${appState.activeOrderId}`, 3000).catch(() => null)) ||
                            (db ? await getPublicDoc('calls', appState.activeOrderId).get().then(s => (s.exists ? s.data() : null)).catch(() => null) : null);
                        if (callData && typeof handleIncomingCallSnapshotData === 'function') {
                            await handleIncomingCallSnapshotData(appState.activeOrderId, callData);
                        }
                    }""",
"""                        } else if (appState.activeOrderId && appState.activeOrderData?.status !== 'searching') {
                        const callData = (await rtdbFetchNode(`rtdb_calls/${appState.activeOrderId}`, 3000).catch(() => null)) ||
                            (db && !isFirestoreQuotaCoolingDown() ? await getPublicDoc('calls', appState.activeOrderId).get().then(s => (s.exists ? s.data() : null)).catch(() => null) : null);
                        if (callData && typeof handleIncomingCallSnapshotData === 'function') {
                            await handleIncomingCallSnapshotData(appState.activeOrderId, callData);
                        }
                    }""",
    "fastSync callData cooldown check"
)

# 6. syncAccountTelemetryToAdmin: also mirror account_locations to RTDB, and wrap Firestore telemetry writes cleanly
replace_exact(
"""                await getPublicDoc('account_locations', `${appState.role}_${appState.userData.id}`).set(telemetryPayload, { merge: true });
                if (forceSync) {
                    await getPublicCol('device_locations').doc(`${appState.role}_${appState.userData.id}`).set(telemetryPayload, { merge: true });
                }""",
"""                rtdbMirrorGenericDoc('account_locations', `${appState.role}_${appState.userData.id}`, telemetryPayload).catch(() => {});
                if (!isFirestoreQuotaCoolingDown()) {
                    await getPublicDoc('account_locations', `${appState.role}_${appState.userData.id}`).set(telemetryPayload, { merge: true }).catch(() => {});
                    if (forceSync) {
                        await getPublicCol('device_locations').doc(`${appState.role}_${appState.userData.id}`).set(telemetryPayload, { merge: true }).catch(() => {});
                    }
                }""",
    "syncAccountTelemetryToAdmin RTDB mirror"
)

# 7. startGlobalActiveChatNotificationListener, loginPassenger, listenPassengerDocDeletion
replace_exact(
"""        // Listener global untuk pesan chat masuk pada transaksi aktif
        function startGlobalActiveChatNotificationListener(trxId) {
            if (unsubGlobalActiveChat) { unsubGlobalActiveChat(); unsubGlobalActiveChat = null; }
            if (!db || !trxId || !appState.userData) return;
            let isInitialChatLoad = true;
            const seenMsgIds = new Set();

            unsubGlobalActiveChat = getPublicDoc('orders', trxId).collection('messages').onSnapshot((snapshot) => {
                snapshot.docChanges().forEach((change) => {
                    if (change.type !== 'added') return;
                    const docId = change.doc.id;
                    const m = change.doc.data();
                    if (seenMsgIds.has(docId)) return;
                    seenMsgIds.add(docId);

                    const chatKey = `chat-${trxId}-${docId}`;
                    if (hasNativeAndroidBridge() && typeof window.AndroidBridge.markEventNotified === 'function') {
                        window.AndroidBridge.markEventNotified(chatKey);
                    }

                    if (isInitialChatLoad) return;
                    if (m.senderId === appState.userData.id) return;

                    const chatDrawerHidden = document.getElementById('modal-chat-drawer')?.classList.contains('hidden') !== false;
                    const appInBackground = document.visibilityState !== 'visible';
                    const previewText = m.imageData ? '📷 Mengirim foto baru' : (m.text || 'Pesan baru masuk');
                    const isVoiceCallVisible = document.getElementById('modal-voice-call')?.classList.contains('hidden') === false;
                    if (chatDrawerHidden) {
                        unreadActiveChatCount++;
                        updateChatUnreadBadgeUI();
                    }
                    if (chatDrawerHidden || appInBackground) {
                        sendAndroidSystemNotification(
                            `Pesan dari ${m.senderName || 'Partner'}`,
                            previewText,
                            chatKey,
                            appState.role === 'passenger',
                            { trxId, senderId: m.senderId || '', senderName: m.senderName || '' }
                        );
                    }
                    if (appState.role === 'passenger') {
                        startContinuousRing();
                        if (chatDrawerHidden && !isVoiceCallVisible) {
                            showDialog(
                                `Pesan Baru dari ${m.senderName || 'Driver'}`,
                                previewText,
                                'confirm',
                                () => {
                                    stopRingtoneIfNotInCall();
                                    openActiveOrderDetail();
                                    openChatDrawer();
                                },
                                'Buka Chat'
                            );
                        }
                    } else {
                        triggerFeedback('chat');
                    }
                });
                isInitialChatLoad = false;
            }, (err) => console.error("Global Chat Listener Error:", err));
        }""",
"""        // Listener global untuk pesan chat masuk pada transaksi aktif (RTDB Polling)
        function startGlobalActiveChatNotificationListener(trxId) {
            if (unsubGlobalActiveChat) { unsubGlobalActiveChat(); unsubGlobalActiveChat = null; }
            if (!trxId || !appState.userData) return;
            let isInitialChatLoad = true;
            let alive = true;
            const seenMsgIds = new Set();

            const pollMessages = async () => {
                if (!alive || isLoggingOut || !appState.userData) return;
                try {
                    const msgMap = await rtdbFetchLimitedMap(`rtdb_order_messages/${trxId}`, 'timestamp', 25, 3000);
                    if (!alive || !msgMap || typeof msgMap !== 'object') {
                        if (msgMap === null) isInitialChatLoad = false;
                        return;
                    }
                    const list = rtdbMapToArray(msgMap, 'id').sort((a, b) => (Number(a.timestamp || 0) - Number(b.timestamp || 0)));
                    list.forEach((m) => {
                        const docId = String(m.id || '').trim();
                        if (!docId || seenMsgIds.has(docId)) return;
                        seenMsgIds.add(docId);

                        const chatKey = `chat-${trxId}-${docId}`;
                        if (hasNativeAndroidBridge() && typeof window.AndroidBridge.markEventNotified === 'function') {
                            window.AndroidBridge.markEventNotified(chatKey);
                        }

                        if (isInitialChatLoad) return;
                        if (m.senderId === appState.userData.id) return;

                        const chatDrawerHidden = document.getElementById('modal-chat-drawer')?.classList.contains('hidden') !== false;
                        const appInBackground = document.visibilityState !== 'visible';
                        const previewText = (m.hasImage || m.imageData) ? '📷 Mengirim foto baru' : (m.text || 'Pesan baru masuk');
                        const isVoiceCallVisible = document.getElementById('modal-voice-call')?.classList.contains('hidden') === false;
                        if (chatDrawerHidden) {
                            unreadActiveChatCount++;
                            updateChatUnreadBadgeUI();
                        }
                        if (chatDrawerHidden || appInBackground) {
                            sendAndroidSystemNotification(
                                `Pesan dari ${m.senderName || 'Partner'}`,
                                previewText,
                                chatKey,
                                appState.role === 'passenger',
                                { trxId, senderId: m.senderId || '', senderName: m.senderName || '' }
                            );
                        }
                        if (appState.role === 'passenger') {
                            startContinuousRing();
                            if (chatDrawerHidden && !isVoiceCallVisible) {
                                showDialog(
                                    `Pesan Baru dari ${m.senderName || 'Driver'}`,
                                    previewText,
                                    'confirm',
                                    () => {
                                        stopRingtoneIfNotInCall();
                                        openActiveOrderDetail();
                                        openChatDrawer();
                                    },
                                    'Buka Chat'
                                );
                            }
                        } else {
                            triggerFeedback('chat');
                        }
                    });
                    isInitialChatLoad = false;
                } catch (_) {}
            };
            pollMessages();
            const timer = setInterval(pollMessages, 2500);
            unsubGlobalActiveChat = () => { alive = false; clearInterval(timer); };
        }""",
    "startGlobalActiveChatNotificationListener RTDB"
)

replace_exact(
"""                if (db) {
                    await Promise.race([
                        ensureFirebaseAuth()
                            .then(() => getPublicDoc('passengers', paxId).set(paxRecord, { merge: true }))
                            .then(() => syncAccountTelemetryToAdmin(true)),
                        new Promise(r => setTimeout(r, 6500))
                    ]).catch(() => {});
                }""",
"""                rtdbMirrorGenericDoc('passengers', paxId, paxRecord).catch(() => {});
                if (db && !isFirestoreQuotaCoolingDown()) {
                    await Promise.race([
                        ensureFirebaseAuth()
                            .then(() => getPublicDoc('passengers', paxId).set(paxRecord, { merge: true }))
                            .then(() => syncAccountTelemetryToAdmin(true)),
                        new Promise(r => setTimeout(r, 6500))
                    ]).catch(() => {});
                }""",
    "loginPassenger RTDB mirror"
)

replace_exact(
"""        function listenPassengerDocDeletion() {
            if (unsubPassengerDoc) unsubPassengerDoc();
            if (!db || !appState.userData || !appState.userData.id) return;
            let docWasSeen = false;
            unsubPassengerDoc = getPublicDoc('passengers', appState.userData.id).onSnapshot((docSnap) => {
                if (isLoggingOut) return;
                if (!docSnap.exists) { if (docWasSeen) handleAccountDeletedByAdmin(); return; }
                docWasSeen = true;
                const data = docSnap.data();
                const suspendedNow = isAccountSuspendedData(data);
                if (!suspendedNow && (data.deletedByAdmin || data.status === 'deleted')) { handleAccountDeletedByAdmin(); return; }
                const prevServer = appState.userData && appState.userData.server ? String(appState.userData.server) : DEFAULT_ACCOUNT_SERVER;
                const nextServer = data.server ? String(data.server).trim() : prevServer;
                appState.userData = { ...appState.userData, ...data, server: nextServer };
                window.__appUserDataForCs = appState.userData;
                appState.location.server = nextServer;
                saveSessionState();
                const nameEl = document.getElementById('pax-display-name');
                if (nameEl && data.name) nameEl.innerText = data.name;
                applyLocationToUI(getCurrentLocationLabel(), false);
                if (suspendedNow) {
                    showAccountSuspendedLock(data);
                } else {
                    clearAccountSuspendedLock(true);
                }
                evaluateAdminUpdateState();
            }, (err) => console.error("Listener Passenger Error:", err));
        }""",
"""        function listenPassengerDocDeletion() {
            if (unsubPassengerDoc) unsubPassengerDoc();
            if (!appState.userData || !appState.userData.id) return;
            const paxId = appState.userData.id;
            let alive = true;
            const pollPax = async () => {
                if (!alive || isLoggingOut || !appState.userData || appState.userData.id !== paxId) return;
                try {
                    const res = await rtdbRequest(`rtdb_users/passengers/${paxId}`, 'GET', null, 3800);
                    if (!alive || isLoggingOut || !res || !res.ok || !res.data || typeof res.data !== 'object') return;
                    const data = res.data;
                    const suspendedNow = isAccountSuspendedData(data);
                    if (!suspendedNow && (data.deletedByAdmin || data.status === 'deleted')) { handleAccountDeletedByAdmin(); return; }
                    const prevServer = appState.userData && appState.userData.server ? String(appState.userData.server) : DEFAULT_ACCOUNT_SERVER;
                    const nextServer = data.server ? String(data.server).trim() : prevServer;
                    appState.userData = { ...appState.userData, ...data, server: nextServer };
                    window.__appUserDataForCs = appState.userData;
                    appState.location.server = nextServer;
                    saveSessionState();
                    const nameEl = document.getElementById('pax-display-name');
                    if (nameEl && data.name) nameEl.innerText = data.name;
                    applyLocationToUI(getCurrentLocationLabel(), false);
                    if (suspendedNow) {
                        showAccountSuspendedLock(data);
                    } else {
                        clearAccountSuspendedLock(true);
                    }
                    evaluateAdminUpdateState();
                } catch (_) {}
            };
            pollPax();
            const timer = setInterval(pollPax, 8000);
            unsubPassengerDoc = () => { alive = false; clearInterval(timer); };
        }""",
    "listenPassengerDocDeletion RTDB"
)

# 8. fetchOrderSearchContext, isDriverEligibleAndFreeForOffer, listenPassengerReactivatedOrders, listenPassengerOrders
replace_exact(
"""        function fetchOrderSearchContext(timeoutMs = 5500) {
            if (orderSearchPrefetchState.inFlight) return orderSearchPrefetchState.inFlight;
            const task = (async () => {
                // RTDB-FIRST: Baca daftar driver & orderan aktif langsung dari RTDB
                const [rtdbDriversMap, rtdbOrdersMap] = await Promise.all([
                    rtdbFetchNode('rtdb_users/drivers', Math.min(timeoutMs, 3800)).catch(() => null),
                    rtdbFetchNode('rtdb_orders', Math.min(timeoutMs, 3800)).catch(() => null)
                ]);
                let driversList = rtdbDriversMap ? rtdbMapToArray(rtdbDriversMap, 'id').filter((d) => Boolean(d && d.isOnline)) : null;
                let activeOrdersList = rtdbOrdersMap ? rtdbMapToArray(rtdbOrdersMap, 'trxId').filter((o) => o && ['accepted', 'arrived'].includes(o.status)) : null;

                if (!driversList || !driversList.length) {""",
"""        function fetchOrderSearchContext(timeoutMs = 5500) {
            if (orderSearchPrefetchState.inFlight) return orderSearchPrefetchState.inFlight;
            const task = (async () => {
                // RTDB-FIRST: Baca daftar driver & orderan terbaru (bounded limitToLast) langsung dari RTDB
                const [rtdbDriversMap, rtdbOrdersMap] = await Promise.all([
                    rtdbFetchNode('rtdb_users/drivers', Math.min(timeoutMs, 3800)).catch(() => null),
                    rtdbFetchLimitedMap('rtdb_orders', 'createdAt', 80, Math.min(timeoutMs, 3800)).catch(() => null)
                ]);
                let driversList = rtdbDriversMap ? rtdbMapToArray(rtdbDriversMap, 'id').filter((d) => Boolean(d && d.isOnline)) : null;
                let activeOrdersList = rtdbOrdersMap ? rtdbMapToArray(rtdbOrdersMap, 'trxId').filter((o) => o && ['accepted', 'arrived'].includes(o.status)) : null;

                if ((!driversList || !driversList.length) && !isFirestoreQuotaCoolingDown()) {""",
    "fetchOrderSearchContext bounded RTDB"
)

replace_exact(
"""            try {
                const [drvList, driverOrdersList] = await Promise.all([
                    raceServerFirestoreQuery(
                        () => runFirestoreQueryViaRest('drivers', 'id', 'EQUAL', { stringValue: String(driverId) }, 1, 3200, LIGHT_SEARCH_DRIVER_FIELDS),
                        () => getPublicDoc('drivers', driverId).get().then((s) => {
                            const arr = [];
                            if (s && s.exists) {
                                const d = s.data();
                                if (d) arr.push({ ...d, id: d.id || s.id });
                            }
                            return { forEach: (fn) => arr.forEach(item => fn({ id: item.id, data: () => item })), metadata: s?.metadata };
                        }),
                        3500
                    ).catch(() => null),
                    raceServerFirestoreQuery(
                        () => runFirestoreQueryViaRest('orders', 'driverId', 'EQUAL', { stringValue: String(driverId) }, 30, 3200),
                        () => getPublicCol('orders').where('driverId', '==', driverId).get(),
                        3500
                    ).catch(() => null)
                ]);
                let d = Array.isArray(drvList) && drvList.length > 0 ? drvList[0] : null;
                if (!d && db) {
                    const drvSnap = await getPublicDoc('drivers', driverId).get().catch(() => null);
                    if (drvSnap && drvSnap.exists) d = drvSnap.data();
                }
                if (!d) return false;
                if (isAccountSuspendedData(d) || d.deletedByAdmin || d.status === 'deleted') return false;
                if (!hasDriverFormalPhoto(d) || !isDriverActivatedByAdmin(d)) return false;
                if (!d.isOnline || (Number(d.balance) || 0) < 1500) return false;
                if (d.isBusy || (d.activeOrderId && d.activeOrderId !== currentOrderTrxId)) return false;
                let hasActiveOrder = false;
                if (Array.isArray(driverOrdersList)) {
                    driverOrdersList.forEach(o => {
                        if (o && o.trxId !== currentOrderTrxId && ['accepted', 'arrived'].includes(o.status)) hasActiveOrder = true;
                    });
                } else if (db) {
                    const activeSnap = await getPublicCol('orders').where('driverId', '==', driverId).get().catch(() => null);
                    if (activeSnap) {
                        activeSnap.forEach(oDoc => {
                            const o = oDoc.data();
                            if (o && o.trxId !== currentOrderTrxId && ['accepted', 'arrived'].includes(o.status)) hasActiveOrder = true;
                        });
                    }
                }
                return !hasActiveOrder;
            } catch (_) {
                return true;
            }""",
"""            try {
                // RTDB-FIRST: Cek profil driver & orderan aktif dari RTDB
                const [rtdbDrv, rtdbDrvOrders] = await Promise.all([
                    rtdbFetchUserProfile('drivers', driverId).catch(() => null),
                    rtdbFetchOrdersByIndex('rtdb_orders_by_driver', driverId, 3200).catch(() => null)
                ]);
                let d = rtdbDrv;
                let driverOrdersList = Array.isArray(rtdbDrvOrders) ? rtdbDrvOrders : null;
                if ((!d || !driverOrdersList) && !isFirestoreQuotaCoolingDown()) {
                    const [fsDrvList, fsOrders] = await Promise.all([
                        d ? Promise.resolve([d]) : raceServerFirestoreQuery(
                            () => runFirestoreQueryViaRest('drivers', 'id', 'EQUAL', { stringValue: String(driverId) }, 1, 3200, LIGHT_SEARCH_DRIVER_FIELDS),
                            () => getPublicDoc('drivers', driverId).get().then((s) => {
                                const arr = [];
                                if (s && s.exists) {
                                    const data = s.data();
                                    if (data) arr.push({ ...data, id: data.id || s.id });
                                }
                                return { forEach: (fn) => arr.forEach(item => fn({ id: item.id, data: () => item })), metadata: s?.metadata };
                            }),
                            3500
                        ).catch(() => null),
                        driverOrdersList ? Promise.resolve(driverOrdersList) : raceServerFirestoreQuery(
                            () => runFirestoreQueryViaRest('orders', 'driverId', 'EQUAL', { stringValue: String(driverId) }, 30, 3200),
                            () => getPublicCol('orders').where('driverId', '==', driverId).get(),
                            3500
                        ).catch(() => null)
                    ]);
                    if (!d && Array.isArray(fsDrvList) && fsDrvList.length > 0) d = fsDrvList[0];
                    if (!driverOrdersList && Array.isArray(fsOrders)) driverOrdersList = fsOrders;
                }
                if (!d) return false;
                if (isAccountSuspendedData(d) || d.deletedByAdmin || d.status === 'deleted') return false;
                if (!hasDriverFormalPhoto(d) || !isDriverActivatedByAdmin(d)) return false;
                if (!d.isOnline || (Number(d.balance) || 0) < 1500) return false;
                if (d.isBusy || (d.activeOrderId && d.activeOrderId !== currentOrderTrxId)) return false;
                let hasActiveOrder = false;
                if (Array.isArray(driverOrdersList)) {
                    driverOrdersList.forEach(o => {
                        if (o && o.trxId !== currentOrderTrxId && ['accepted', 'arrived'].includes(o.status)) hasActiveOrder = true;
                    });
                }
                return !hasActiveOrder;
            } catch (_) {
                return true;
            }""",
    "isDriverEligibleAndFreeForOffer RTDB"
)

replace_exact(
"""        function listenPassengerReactivatedOrders() {
            if (unsubPassengerOrdersWatch) { unsubPassengerOrdersWatch(); unsubPassengerOrdersWatch = null; }
            if (!db || appState.role !== 'passenger' || !appState.userData?.id) return;
            if (appState.activeOrderId) return;
            const paxId = appState.userData.id;
            unsubPassengerOrdersWatch = getPublicCol('orders').where('paxId', '==', paxId).onSnapshot((snapshot) => {
                if (isLoggingOut || appState.role !== 'passenger' || !appState.userData?.id) return;
                if (appState.activeOrderId) return;
                let liveOrder = null;
                snapshot.forEach((docSnap) => {
                    const o = docSnap.data();
                    if (o && ['searching', 'accepted', 'arrived'].includes(o.status)) {
                        const ts = Number(o.reactivatedByAdminAt || o.offerSentAt || o.createdAt || 0);
                        const bestTs = liveOrder ? Number(liveOrder.reactivatedByAdminAt || liveOrder.offerSentAt || liveOrder.createdAt || 0) : -1;
                        if (!liveOrder || ts >= bestTs) liveOrder = o;
                    }
                });
                if (!liveOrder) return;
                appState.activeOrderId = liveOrder.trxId;
                appState.activeOrderData = liveOrder;
                saveSessionState();
                syncActiveTransactionLockUI();
                if (liveOrder.status === 'searching') {
                    document.getElementById('pax-searching-box')?.classList.remove('hidden');
                    startPassengerOfferWatchdog(liveOrder);
                    const reactKey = `pax-reactivated-${liveOrder.trxId}-${liveOrder.offerRound || liveOrder.reactivatedByAdminAt || liveOrder.offerSentAt || 0}`;
                    if (liveOrder.reactivatedByAdminAt && !hasPersistentSeenEvent(reactKey)) {
                        markPersistentSeenEvent(reactKey);
                        triggerFeedback('notify');
                        sendAndroidSystemNotification(
                            'Orderan Diaktifkan Kembali',
                            `Pesanan ${String(liveOrder.serviceType || '').toUpperCase()} Anda diaktifkan kembali oleh Admin Kontrol dan sedang menghubungi driver terdekat.`,
                            reactKey,
                            true,
                            liveOrder
                        );
                    }
                    const dlg = document.getElementById('modal-dialog');
                    if (dlg && !dlg.classList.contains('hidden')) closeModal('modal-dialog');
                } else {
                    document.getElementById('pax-searching-box')?.classList.add('hidden');
                    updateActiveDrawerUI(liveOrder);
                    startGlobalActiveChatNotificationListener(liveOrder.trxId);
                    currentWatchedCallTrxId = null;
                    listenIncomingCalls(liveOrder.trxId);
                }
                listenPassengerOrders();
            }, (err) => console.error('Listener Passenger Reactivate Error:', err));
        }

        function listenPassengerOrders() {
            if (unsubOrders) { unsubOrders(); unsubOrders = null; }
            if (!db || !appState.activeOrderId) return;
            if (unsubPassengerOrdersWatch) { unsubPassengerOrdersWatch(); unsubPassengerOrdersWatch = null; }
            const watchedOrderId = appState.activeOrderId;
            unsubOrders = getPublicDoc('orders', watchedOrderId).onSnapshot((docSnap) => {
                if (!appState.activeOrderId || appState.activeOrderId !== watchedOrderId) return;
                if (!docSnap.exists) {
                    stopPassengerOfferWatchdog();
                    if (unsubGlobalActiveChat) { unsubGlobalActiveChat(); unsubGlobalActiveChat = null; }
                    if (unsubCalls) { unsubCalls(); unsubCalls = null; }
                    stopPartnerLiveLocationListener();
                    currentWatchedCallTrxId = null;
                    document.getElementById('pax-searching-box').classList.add('hidden');
                    document.getElementById('active-order-drawer').classList.add('hidden');
                    closeModal('modal-active-detail');
                    appState.activeOrderId = null; appState.activeOrderData = null;
                    saveSessionState();
                    syncActiveTransactionLockUI();
                    listenPassengerReactivatedOrders();
                    return;
                }
                const order = docSnap.data();
                const prevData = appState.activeOrderData;
                if (docSnap.metadata && docSnap.metadata.fromCache &&
                    prevData && Number(prevData.reactivatedByAdminAt || 0) > Number(order.reactivatedByAdminAt || 0) &&
                    ['cancelled', 'no_driver'].includes(order.status)) {
                    return;
                }""",
"""        function listenPassengerReactivatedOrders() {
            if (unsubPassengerOrdersWatch) { unsubPassengerOrdersWatch(); unsubPassengerOrdersWatch = null; }
            if (appState.role !== 'passenger' || !appState.userData?.id) return;
            if (appState.activeOrderId) return;
            const paxId = appState.userData.id;
            let alive = true;
            const pollPaxOrders = async () => {
                if (!alive || isLoggingOut || appState.role !== 'passenger' || !appState.userData?.id) return;
                if (appState.activeOrderId) return;
                try {
                    const list = await rtdbFetchOrdersByIndex('rtdb_orders_by_pax', paxId, 3400);
                    if (!alive || !Array.isArray(list)) return;
                    let liveOrder = null;
                    list.forEach((o) => {
                        if (o && ['searching', 'accepted', 'arrived'].includes(o.status)) {
                            const ts = Number(o.reactivatedByAdminAt || o.offerSentAt || o.createdAt || 0);
                            const bestTs = liveOrder ? Number(liveOrder.reactivatedByAdminAt || liveOrder.offerSentAt || liveOrder.createdAt || 0) : -1;
                            if (!liveOrder || ts >= bestTs) liveOrder = o;
                        }
                    });
                    if (!liveOrder) return;
                    appState.activeOrderId = liveOrder.trxId;
                    appState.activeOrderData = liveOrder;
                    saveSessionState();
                    syncActiveTransactionLockUI();
                    if (liveOrder.status === 'searching') {
                        document.getElementById('pax-searching-box')?.classList.remove('hidden');
                        startPassengerOfferWatchdog(liveOrder);
                        const reactKey = `pax-reactivated-${liveOrder.trxId}-${liveOrder.offerRound || liveOrder.reactivatedByAdminAt || liveOrder.offerSentAt || 0}`;
                        if (liveOrder.reactivatedByAdminAt && !hasPersistentSeenEvent(reactKey)) {
                            markPersistentSeenEvent(reactKey);
                            triggerFeedback('notify');
                            sendAndroidSystemNotification(
                                'Orderan Diaktifkan Kembali',
                                `Pesanan ${String(liveOrder.serviceType || '').toUpperCase()} Anda diaktifkan kembali oleh Admin Kontrol dan sedang menghubungi driver terdekat.`,
                                reactKey,
                                true,
                                liveOrder
                            );
                        }
                        const dlg = document.getElementById('modal-dialog');
                        if (dlg && !dlg.classList.contains('hidden')) closeModal('modal-dialog');
                    } else {
                        document.getElementById('pax-searching-box')?.classList.add('hidden');
                        updateActiveDrawerUI(liveOrder);
                        startGlobalActiveChatNotificationListener(liveOrder.trxId);
                        currentWatchedCallTrxId = null;
                        listenIncomingCalls(liveOrder.trxId);
                    }
                    listenPassengerOrders();
                } catch (_) {}
            };
            pollPaxOrders();
            const timer = setInterval(pollPaxOrders, 3500);
            unsubPassengerOrdersWatch = () => { alive = false; clearInterval(timer); };
        }

        function listenPassengerOrders() {
            if (unsubOrders) { unsubOrders(); unsubOrders = null; }
            if (!appState.activeOrderId) return;
            if (unsubPassengerOrdersWatch) { unsubPassengerOrdersWatch(); unsubPassengerOrdersWatch = null; }
            const watchedOrderId = appState.activeOrderId;
            let alive = true;
            const handleOrder = (order) => {
                if (!appState.activeOrderId || appState.activeOrderId !== watchedOrderId) return;
                if (!order) {
                    stopPassengerOfferWatchdog();
                    if (unsubGlobalActiveChat) { unsubGlobalActiveChat(); unsubGlobalActiveChat = null; }
                    if (unsubCalls) { unsubCalls(); unsubCalls = null; }
                    stopPartnerLiveLocationListener();
                    currentWatchedCallTrxId = null;
                    document.getElementById('pax-searching-box').classList.add('hidden');
                    document.getElementById('active-order-drawer').classList.add('hidden');
                    closeModal('modal-active-detail');
                    appState.activeOrderId = null; appState.activeOrderData = null;
                    saveSessionState();
                    syncActiveTransactionLockUI();
                    listenPassengerReactivatedOrders();
                    return;
                }
                const prevData = appState.activeOrderData;""",
    "listenPassengerReactivatedOrders & listenPassengerOrders header RTDB"
)

replace_exact(
"""                    if (!document.getElementById('modal-active-detail').classList.contains('hidden')) renderActiveDetailModal(order);
                } else if (['cancelled', 'no_driver', 'completed'].includes(order.status)) {""",
"""                    if (!document.getElementById('modal-active-detail').classList.contains('hidden')) renderActiveDetailModal(order);
                } else if (['cancelled', 'no_driver', 'completed'].includes(order.status)) {""",
    "verify active detail render"
)

# Close listenPassengerOrders polling loop cleanly
replace_exact(
"""        let activeOfferTargetTrxId = null;""",
"""        let activeOfferTargetTrxId = null;""",
    "check activeOfferTargetTrxId"
)
