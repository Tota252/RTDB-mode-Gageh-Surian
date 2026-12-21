// ============================================================================
// GAGEH SURIAN — Skrip Migrasi Otomatis Firebase (Firestore + RTDB) -> Supabase
// Jalankan HANYA di komputer lokal Anda (C:\migrasi-gageh).
// Jangan pernah menaruh firebase-key.json atau SUPABASE_SECRET_KEY di APK/GitHub!
// ============================================================================

import fs from 'node:fs';
import path from 'node:path';
import { initializeApp, cert } from 'firebase-admin/app';
import { getFirestore } from 'firebase-admin/firestore';
import { getDatabase } from 'firebase-admin/database';
import { createClient } from '@supabase/supabase-js';

const SUPABASE_URL = process.env.SUPABASE_URL || 'https://okjabddqnquodfobqtoj.supabase.co';
const SUPABASE_SECRET_KEY = process.env.SUPABASE_SECRET_KEY || '';
const RTDB_URL = process.env.FIREBASE_RTDB_URL || 'https://gageh-surian-default-rtdb.asia-southeast1.firebasedatabase.app';
const SERVICE_ACCOUNT_PATH = path.resolve(process.env.FIREBASE_KEY_PATH || './firebase-key.json');

if (!SUPABASE_SECRET_KEY) {
  console.error('❌ SUPABASE_SECRET_KEY belum diisi! Jalankan di CMD:');
  console.error('   set SUPABASE_SECRET_KEY=sb_secret_xxxxx');
  process.exit(1);
}
if (!fs.existsSync(SERVICE_ACCOUNT_PATH)) {
  console.error(`❌ File kunci Firebase tidak ditemukan di: ${SERVICE_ACCOUNT_PATH}`);
  process.exit(1);
}

const serviceAccount = JSON.parse(fs.readFileSync(SERVICE_ACCOUNT_PATH, 'utf8'));
initializeApp({
  credential: cert(serviceAccount),
  databaseURL: RTDB_URL,
});

const fsDb = getFirestore();
const rtdb = getDatabase();
const supabase = createClient(SUPABASE_URL, SUPABASE_SECRET_KEY, {
  auth: { persistSession: false, autoRefreshToken: false },
});

const PUBLIC_BUCKET = 'gageh-public';
const PRIVATE_BUCKET = 'gageh-private';

const toIso = (v, fallback = new Date().toISOString()) => {
  if (!v) return fallback;
  if (typeof v?.toDate === 'function') return v.toDate().toISOString();
  if (typeof v?.seconds === 'number') return new Date(v.seconds * 1000).toISOString();
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
    return new Date(v < 1e12 ? v * 1000 : v).toISOString();
  }
  const d = new Date(v);
  return Number.isNaN(d.getTime()) ? fallback : d.toISOString();
};

const toMs = (v) => {
  if (!v) return 0;
  if (typeof v?.toMillis === 'function') return v.toMillis();
  if (typeof v?.seconds === 'number') return v.seconds * 1000;
  if (typeof v === 'number' && Number.isFinite(v)) return v < 1e12 ? v * 1000 : v;
  const t = Date.parse(v);
  return Number.isNaN(t) ? 0 : t;
};

const toBigInt = (v) => {
  const n = Number(v);
  return Number.isFinite(n) ? Math.round(n) : 0;
};

const sanitizePath = (s) => String(s || 'item').replace(/[^a-zA-Z0-9._-]/g, '_');

const parseDataUrl = (val) => {
  if (typeof val !== 'string') return null;
  const m = val.match(/^data:(image\/(?:jpeg|jpg|png|webp|gif));base64,([A-Za-z0-9+/=\s]+)$/i);
  if (!m) return null;
  const mimeRaw = m[1].toLowerCase();
  const mime = mimeRaw === 'image/jpg' ? 'image/jpeg' : mimeRaw;
  const ext = mime === 'image/png' ? 'png' : mime === 'image/webp' ? 'webp' : mime === 'image/gif' ? 'gif' : 'jpg';
  const buffer = Buffer.from(m[2].replace(/\s+/g, ''), 'base64');
  if (!buffer.length) return null;
  return { mime, ext, buffer };
};

let uploadedCount = 0;
let uploadFailed = 0;

const uploadIfDataUrl = async (val, bucket, keyPrefix) => {
  if (typeof val !== 'string' || !val.startsWith('data:image/')) return val || null;
  const parsed = parseDataUrl(val);
  if (!parsed) return null;
  const filePath = `${keyPrefix}.${parsed.ext}`;
  const { error } = await supabase.storage.from(bucket).upload(filePath, parsed.buffer, {
    contentType: parsed.mime,
    upsert: true,
    cacheControl: bucket === PUBLIC_BUCKET ? '31536000' : '3600',
  });
  if (error) {
    uploadFailed++;
    console.warn(`   ⚠️ Gagal upload ${bucket}/${filePath}: ${error.message}`);
    return null;
  }
  uploadedCount++;
  if (bucket === PUBLIC_BUCKET) {
    const { data } = supabase.storage.from(PUBLIC_BUCKET).getPublicUrl(filePath);
    return data?.publicUrl || filePath;
  }
  return filePath;
};

// Recursively convert any leftover base64 image in JSONB payload so DB stays super lightweight
const scrubBase64Deep = async (obj, bucket, prefix) => {
  if (typeof obj === 'string') {
    if (obj.startsWith('data:image/')) {
      return await uploadIfDataUrl(obj, bucket, prefix);
    }
    return obj;
  }
  if (Array.isArray(obj)) {
    const out = [];
    for (let i = 0; i < obj.length; i++) {
      out.push(await scrubBase64Deep(obj[i], bucket, `${prefix}_${i}`));
    }
    return out;
  }
  if (obj && typeof obj === 'object') {
    const out = {};
    for (const [k, v] of Object.entries(obj)) {
      const sensitiveKey = /ktp|sim|stnk|proof|bukti|qris|verif/i.test(k);
      const targetBucket = sensitiveKey ? PRIVATE_BUCKET : bucket;
      if (v && typeof v === 'object' && typeof v.toDate === 'function') {
        out[k] = v.toDate().toISOString();
      } else {
        out[k] = await scrubBase64Deep(v, targetBucket, `${prefix}/${sanitizePath(k)}`);
      }
    }
    return out;
  }
  return obj;
};

const readFirestoreCol = async (name) => {
  try {
    const snap = await fsDb.collection(name).get();
    const map = {};
    snap.forEach((doc) => {
      map[doc.id] = { ...(doc.data() || {}), _id: doc.id };
    });
    return map;
  } catch (err) {
    console.warn(`⚠️ Firestore '${name}' gagal dibaca: ${err.message}`);
    return {};
  }
};

const readRtdbNode = async (nodePath) => {
  try {
    const snap = await rtdb.ref(nodePath).once('value');
    const val = snap.val();
    return val && typeof val === 'object' ? val : {};
  } catch (err) {
    console.warn(`⚠️ RTDB '${nodePath}' gagal dibaca: ${err.message}`);
    return {};
  }
};

// Gabung data Firestore + RTDB (ambil versi paling baru, jaga saldo dari Firestore!)
const mergeRecords = (fsMap, rtdbMap, { preserveBalance = false } = {}) => {
  const keys = new Set([...Object.keys(fsMap), ...Object.keys(rtdbMap)]);
  const merged = {};
  for (const id of keys) {
    const f = fsMap[id];
    const r = rtdbMap[id];
    if (f && !r) {
      merged[id] = { ...f };
    } else if (!f && r) {
      merged[id] = { ...r };
    } else {
      const fMs = toMs(f.updatedAt || f.updated_at || f.createdAt);
      const rMs = toMs(r.updatedAt || r.updated_at || r.createdAt);
      const base = rMs > fMs ? { ...f, ...r } : { ...r, ...f };
      if (preserveBalance) {
        if (f.balance !== undefined && f.balance !== null) base.balance = f.balance;
        if (f.suspendedBalance !== undefined && f.suspendedBalance !== null) base.suspendedBalance = f.suspendedBalance;
      }
      merged[id] = base;
    }
  }
  return merged;
};

const upsertBatches = async (table, rows, batchSize = 50) => {
  if (!rows.length) {
    console.log(`   ℹ️ ${table}: 0 data.`);
    return;
  }
  let ok = 0;
  for (let i = 0; i < rows.length; i += batchSize) {
    const chunk = rows.slice(i, i + batchSize);
    const { error } = await supabase.from(table).upsert(chunk, { onConflict: 'id' });
    if (error) {
      console.error(`   ❌ ${table} batch ${i}-${i + chunk.length}: ${error.message}`);
    } else {
      ok += chunk.length;
    }
  }
  console.log(`   ✅ ${table}: ${ok}/${rows.length} data tersimpan.`);
};

const main = async () => {
  console.log('🚀 Memulai backup & migrasi Firebase -> Supabase...\n');

  // 1. Baca semua data dari Firestore & RTDB
  console.log('1) Membaca Firestore & RTDB...');
  const [
    fsDrivers, rtdbDrivers, rtdbDriverPhotos,
    fsPassengers, rtdbPassengers,
    fsMerchants, rtdbMerchants,
    fsMenus, rtdbMenus,
    fsOrders, rtdbOrders,
    fsTopups, rtdbTopups,
    fsLocations,
    fsCs, rtdbCs,
    fsAppCfg, rtdbAppCfg,
    fsSrvCfg, rtdbSrvCfg,
    fsNotif, rtdbNotif,
    fsBroadcast, rtdbBroadcast,
    fsDeleted, rtdbDeleted,
    fsCalls, rtdbCalls,
  ] = await Promise.all([
    readFirestoreCol('drivers'), readRtdbNode('rtdb_users/drivers'), readRtdbNode('rtdb_driver_photos'),
    readFirestoreCol('passengers'), readRtdbNode('rtdb_users/passengers'),
    readFirestoreCol('merchants'), readRtdbNode('rtdb_users/merchants'),
    readFirestoreCol('food_menus'), readRtdbNode('rtdb_food_menus'),
    readFirestoreCol('orders'), readRtdbNode('rtdb_orders'),
    readFirestoreCol('topups'), readRtdbNode('rtdb_topups'),
    readFirestoreCol('account_locations'),
    readFirestoreCol('cs_reports'), readRtdbNode('rtdb_cs_reports'),
    readFirestoreCol('app_config'), readRtdbNode('rtdb_app_config'),
    readFirestoreCol('server_configs'), readRtdbNode('rtdb_server_configs'),
    readFirestoreCol('status_notifications'), readRtdbNode('rtdb_status_notifications'),
    readFirestoreCol('broadcasts'), readRtdbNode('rtdb_broadcasts'),
    readFirestoreCol('deleted_accounts'), readRtdbNode('rtdb_deleted_accounts'),
    readFirestoreCol('calls'), readRtdbNode('rtdb_calls'),
  ]);

  const drivers = mergeRecords(fsDrivers, rtdbDrivers, { preserveBalance: true });
  const passengers = mergeRecords(fsPassengers, rtdbPassengers);
  const merchants = mergeRecords(fsMerchants, rtdbMerchants, { preserveBalance: true });
  const menus = mergeRecords(fsMenus, rtdbMenus);
  const orders = mergeRecords(fsOrders, rtdbOrders);
  const topups = mergeRecords(fsTopups, rtdbTopups);
  const csReports = mergeRecords(fsCs, rtdbCs);
  const appConfig = mergeRecords(fsAppCfg, rtdbAppCfg);
  const serverConfigs = mergeRecords(fsSrvCfg, rtdbSrvCfg);
  const statusNotifs = mergeRecords(fsNotif, rtdbNotif);
  const broadcasts = mergeRecords(fsBroadcast, rtdbBroadcast);
  const deletedAccounts = mergeRecords(fsDeleted, rtdbDeleted);
  const calls = mergeRecords(fsCalls, rtdbCalls);

  // Simpan backup lokal sebelum menyentuh Supabase
  const backupFile = `backup-firebase-${new Date().toISOString().slice(0, 10)}.json`;
  fs.writeFileSync(backupFile, JSON.stringify({
    drivers, passengers, merchants, menus, orders, topups,
    account_locations: fsLocations, cs_reports: csReports,
    app_config: appConfig, server_configs: serverConfigs,
    status_notifications: statusNotifs, broadcasts, deleted_accounts: deletedAccounts, calls,
  }, null, 2));
  console.log(`   💾 Backup offline tersimpan: ${backupFile}\n`);

  // 2. Migrasikan DRIVERS (+ foto dari rtdb_driver_photos)
  console.log('2) Memindahkan drivers & foto...');
  const driverRows = [];
  for (const [id, raw] of Object.entries(drivers)) {
    const pExtra = rtdbDriverPhotos[id] || {};
    const mergedRaw = { ...raw, ...(typeof pExtra === 'object' ? pExtra : {}) };
    const photoUrl = await uploadIfDataUrl(
      mergedRaw.photo || mergedRaw.driverPhoto || mergedRaw.photoUrl || mergedRaw.profilePhoto,
      PUBLIC_BUCKET,
      `migrated/drivers/${sanitizePath(id)}/profile`
    );
    const preCleaned = { ...mergedRaw };
    if (photoUrl) {
      delete preCleaned.driverPhoto; delete preCleaned.profilePhoto;
      preCleaned.photo = photoUrl; preCleaned.photoUrl = photoUrl;
    }
    const cleanData = await scrubBase64Deep(preCleaned, PUBLIC_BUCKET, `migrated/drivers/${sanitizePath(id)}`);
    driverRows.push({
      id,
      email: (mergedRaw.email || '').trim().toLowerCase() || null,
      name: String(mergedRaw.name || mergedRaw.fullName || ''),
      phone: mergedRaw.phone || mergedRaw.noHp || null,
      status: String(mergedRaw.status || 'pending'),
      is_online: Boolean(mergedRaw.isOnline ?? mergedRaw.is_online ?? false),
      balance: toBigInt(mergedRaw.balance),
      suspended_balance: toBigInt(mergedRaw.suspendedBalance ?? mergedRaw.suspended_balance),
      photo_url: typeof photoUrl === 'string' ? photoUrl : null,
      fcm_token: mergedRaw.fcmToken || mergedRaw.fcm_token || null,
      data: cleanData,
      created_at: toIso(mergedRaw.createdAt),
      updated_at: toIso(mergedRaw.updatedAt || mergedRaw.createdAt),
    });
  }
  await upsertBatches('drivers', driverRows);

  // 3. Migrasikan PASSENGERS
  console.log('3) Memindahkan passengers...');
  const paxRows = [];
  for (const [id, raw] of Object.entries(passengers)) {
    const photoUrl = await uploadIfDataUrl(
      raw.photo || raw.photoUrl || raw.profilePhoto,
      PUBLIC_BUCKET,
      `migrated/passengers/${sanitizePath(id)}/profile`
    );
    const cleanData = await scrubBase64Deep(raw, PUBLIC_BUCKET, `migrated/passengers/${sanitizePath(id)}`);
    paxRows.push({
      id,
      email: (raw.email || '').trim().toLowerCase() || null,
      name: String(raw.name || raw.fullName || ''),
      phone: raw.phone || raw.noHp || null,
      status: String(raw.status || 'active'),
      photo_url: typeof photoUrl === 'string' ? photoUrl : null,
      fcm_token: raw.fcmToken || raw.fcm_token || null,
      data: cleanData,
      created_at: toIso(raw.createdAt),
      updated_at: toIso(raw.updatedAt || raw.createdAt),
    });
  }
  await upsertBatches('passengers', paxRows);

  // 4. Migrasikan MERCHANTS
  console.log('4) Memindahkan merchants & foto toko...');
  const merchRows = [];
  for (const [id, raw] of Object.entries(merchants)) {
    const base = `migrated/merchants/${sanitizePath(id)}`;
    const ownerPhoto = await uploadIfDataUrl(raw.ownerPhoto || raw.photo, PUBLIC_BUCKET, `${base}/owner`);
    const frontPhoto = await uploadIfDataUrl(raw.storeFrontPhoto || raw.frontPhoto, PUBLIC_BUCKET, `${base}/front`);
    const sidePhoto = await uploadIfDataUrl(raw.storeSidePhoto || raw.sidePhoto, PUBLIC_BUCKET, `${base}/side`);
    const preCleaned = { ...raw };
    if (ownerPhoto) { preCleaned.ownerPhoto = ownerPhoto; preCleaned.photo = ownerPhoto; }
    if (frontPhoto) { preCleaned.storeFrontPhoto = frontPhoto; preCleaned.frontPhoto = frontPhoto; }
    if (sidePhoto) { preCleaned.storeSidePhoto = sidePhoto; preCleaned.sidePhoto = sidePhoto; }
    const cleanData = await scrubBase64Deep(preCleaned, PUBLIC_BUCKET, base);
    merchRows.push({
      id,
      email: (raw.email || '').trim().toLowerCase() || null,
      name: String(raw.name || raw.ownerName || ''),
      store_name: String(raw.storeName || raw.shopName || raw.merchantName || raw.name || ''),
      phone: raw.phone || raw.noHp || null,
      status: String(raw.status || 'pending'),
      is_online: Boolean(raw.isOnline ?? raw.is_online ?? false),
      balance: toBigInt(raw.balance),
      suspended_balance: toBigInt(raw.suspendedBalance ?? raw.suspended_balance),
      owner_photo_url: typeof ownerPhoto === 'string' ? ownerPhoto : null,
      store_front_photo_url: typeof frontPhoto === 'string' ? frontPhoto : null,
      store_side_photo_url: typeof sidePhoto === 'string' ? sidePhoto : null,
      fcm_token: raw.fcmToken || raw.fcm_token || null,
      data: cleanData,
      created_at: toIso(raw.createdAt),
      updated_at: toIso(raw.updatedAt || raw.createdAt),
    });
  }
  await upsertBatches('merchants', merchRows);

  // 5. Migrasikan FOOD MENUS
  console.log('5) Memindahkan food_menus & foto menu...');
  const menuRows = [];
  for (const [id, raw] of Object.entries(menus)) {
    const base = `migrated/food_menus/${sanitizePath(id)}`;
    const rawPhotos = Array.isArray(raw.photos) ? raw.photos : (raw.photo ? [raw.photo] : []);
    const photoUrls = [];
    for (let i = 0; i < rawPhotos.length; i++) {
      const u = await uploadIfDataUrl(rawPhotos[i], PUBLIC_BUCKET, `${base}/photo_${i}`);
      if (u) photoUrls.push(u);
    }
    const cleanData = await scrubBase64Deep({ ...raw, photos: photoUrls }, PUBLIC_BUCKET, base);
    menuRows.push({
      id,
      merchant_id: String(raw.merchantId || raw.merchant_id || ''),
      name: String(raw.name || raw.title || ''),
      category: String(raw.category || ''),
      price: toBigInt(raw.price),
      description: String(raw.description || raw.desc || ''),
      status: String(raw.status || 'pending'),
      is_available: Boolean(raw.isAvailable ?? raw.is_available ?? raw.available ?? true),
      photo_urls: photoUrls,
      data: cleanData,
      created_at: toIso(raw.createdAt),
      updated_at: toIso(raw.updatedAt || raw.createdAt),
    });
  }
  await upsertBatches('food_menus', menuRows);

  // 6. Migrasikan ORDERS + sub-koleksi MESSAGES
  console.log('6) Memindahkan orders & riwayat chat (termasuk foto bukti)...');
  const orderRows = [];
  const msgRows = [];
  for (const [id, raw] of Object.entries(orders)) {
    const base = `migrated/orders/${sanitizePath(id)}`;
    const buyerProof = await uploadIfDataUrl(raw.buyerPaymentProofUrl, PRIVATE_BUCKET, `${base}/buyer_proof`);
    const adminProof = await uploadIfDataUrl(raw.adminToMerchantProofUrl || raw.forwardedPaymentProofUrl, PRIVATE_BUCKET, `${base}/admin_proof`);
    const preCleaned = { ...raw };
    if (buyerProof) preCleaned.buyerPaymentProofUrl = buyerProof;
    if (adminProof) { preCleaned.adminToMerchantProofUrl = adminProof; preCleaned.forwardedPaymentProofUrl = adminProof; }
    const cleanData = await scrubBase64Deep(preCleaned, PRIVATE_BUCKET, base);
    orderRows.push({
      id,
      service_type: String(raw.serviceType || raw.service || 'ride'),
      status: String(raw.status || 'pending'),
      passenger_id: raw.passengerId || raw.paxId || null,
      driver_id: raw.driverId || null,
      merchant_id: raw.merchantId || null,
      target_driver_id: raw.targetDriverId || null,
      total_price: toBigInt(raw.totalPrice ?? raw.price ?? raw.fare),
      buyer_payment_proof_path: buyerProof || null,
      admin_to_merchant_proof_path: adminProof || null,
      data: cleanData,
      created_at: toIso(raw.createdAt),
      updated_at: toIso(raw.updatedAt || raw.createdAt),
    });
  }
  await upsertBatches('orders', orderRows);

  for (const orderId of Object.keys(orders)) {
    try {
      const mSnap = await fsDb.collection('orders').doc(orderId).collection('messages').get();
      for (const d of mSnap.docs) {
        const m = d.data() || {};
        const imgPath = await uploadIfDataUrl(
          m.image || m.imageUrl || m.photo || m.photoUrl || m.mediaUrl,
          PRIVATE_BUCKET,
          `migrated/orders/${sanitizePath(orderId)}/messages/${sanitizePath(d.id)}`
        );
        const cleanMsg = await scrubBase64Deep(m, PRIVATE_BUCKET, `migrated/orders/${sanitizePath(orderId)}/messages/${sanitizePath(d.id)}_x`);
        msgRows.push({
          id: `${orderId}__${d.id}`,
          order_id: orderId,
          sender_id: m.senderId || m.fromId || null,
          sender_role: m.senderRole || m.role || null,
          text: String(m.text || m.message || ''),
          image_path: imgPath || null,
          data: cleanMsg,
          created_at: toIso(m.createdAt || m.timestamp),
        });
      }
    } catch {}
  }
  await upsertBatches('order_messages', msgRows);

  // 7. Migrasikan TOPUPS
  console.log('7) Memindahkan topups & bukti transfer...');
  const topupRows = [];
  for (const [id, raw] of Object.entries(topups)) {
    const proofPath = await uploadIfDataUrl(
      raw.proofImage,
      PRIVATE_BUCKET,
      `migrated/topups/${sanitizePath(id)}/proof`
    );
    const preCleaned = { ...raw };
    if (proofPath) preCleaned.proofImage = proofPath;
    const cleanData = await scrubBase64Deep(preCleaned, PRIVATE_BUCKET, `migrated/topups/${sanitizePath(id)}`);
    const role = raw.accountRole === 'merchant' || (!raw.driverId && raw.merchantId) ? 'merchant' : 'driver';
    topupRows.push({
      id,
      account_role: role,
      account_id: String(raw.accountId || raw.driverId || raw.merchantId || ''),
      account_name: String(raw.accountName || raw.driverName || raw.merchantName || ''),
      amount: Math.max(0, toBigInt(raw.amount)),
      proof_path: proofPath || null,
      status: String(raw.status || 'pending'),
      reject_reason: raw.rejectReason || raw.reason || null,
      data: cleanData,
      created_at: toIso(raw.createdAt),
      updated_at: toIso(raw.updatedAt || raw.createdAt),
    });
  }
  await upsertBatches('topups', topupRows);

  // 8. Tabel pendukung lainnya
  console.log('8) Memindahkan lokasi, CS, konfigurasi, notifikasi, broadcast, calls...');
  await upsertBatches('account_locations', Object.entries(fsLocations).map(([id, raw]) => ({
    id,
    account_role: raw.role || raw.accountRole || null,
    lat: typeof raw.lat === 'number' ? raw.lat : null,
    lng: typeof raw.lng === 'number' ? raw.lng : null,
    data: raw,
    updated_at: toIso(raw.updatedAt || raw.timestamp),
  })));

  await upsertBatches('cs_reports', Object.entries(csReports).map(([id, raw]) => ({
    id,
    account_id: raw.accountId || raw.userId || null,
    account_role: raw.accountRole || raw.role || null,
    status: String(raw.status || 'open'),
    data: raw,
    created_at: toIso(raw.createdAt),
    updated_at: toIso(raw.updatedAt || raw.createdAt),
  })));

  const appCfgRows = [];
  for (const [id, raw] of Object.entries(appConfig)) {
    const cleanData = await scrubBase64Deep(raw, PUBLIC_BUCKET, `migrated/app_config/${sanitizePath(id)}`);
    appCfgRows.push({ id, data: cleanData, updated_at: toIso(raw.updatedAt) });
  }
  await upsertBatches('app_config', appCfgRows);

  await upsertBatches('server_configs', Object.entries(serverConfigs).map(([id, raw]) => ({
    id, data: raw, updated_at: toIso(raw.updatedAt),
  })));

  await upsertBatches('status_notifications', Object.entries(statusNotifs).map(([id, raw]) => ({
    id,
    target_id: raw.targetId || raw.accountId || raw.userId || null,
    target_role: raw.targetRole || raw.role || null,
    is_read: Boolean(raw.isRead ?? raw.read ?? false),
    data: raw,
    created_at: toIso(raw.createdAt),
  })));

  await upsertBatches('broadcasts', Object.entries(broadcasts).map(([id, raw]) => ({
    id, data: raw, created_at: toIso(raw.createdAt),
  })));

  await upsertBatches('deleted_accounts', Object.entries(deletedAccounts).map(([id, raw]) => ({
    id, account_role: raw.role || raw.accountRole || null, data: raw, deleted_at: toIso(raw.deletedAt || raw.createdAt),
  })));

  await upsertBatches('calls', Object.entries(calls).map(([id, raw]) => ({
    id,
    caller_id: raw.callerId || null,
    callee_id: raw.calleeId || null,
    status: String(raw.status || 'ended'),
    data: raw,
    created_at: toIso(raw.createdAt),
    updated_at: toIso(raw.updatedAt || raw.createdAt),
  })));

  console.log(`\n🎉 MIGRASI SELESAI!`);
  console.log(`   📸 Foto berhasil diunggah ke Supabase Storage: ${uploadedCount} (gagal: ${uploadFailed})`);
  console.log(`   💾 Backup offline: ${backupFile}`);
  console.log('   ⚠️ Setelah selesai, hapus file firebase-key.json dari folder publik & jangan upload ke GitHub.');
  process.exit(0);
};

main().catch((err) => {
  console.error('❌ Migrasi gagal:', err);
  process.exit(1);
});
