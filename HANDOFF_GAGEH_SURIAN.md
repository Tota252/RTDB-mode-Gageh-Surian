# Catatan Handoff & Panduan Lanjut Proyek — Gageh Surian

> **UNTUK AI ASSISTANT DI AKUN BARU (WAJIB DIBACA & DIJALANKAN PERTAMA KALI):**
> Saat pengguna mengunggah file `.md` ini ke akun Google AI Studio yang baru, **JANGAN langsung mengubah kode atau membangun APK**. Pada balasan pertama Anda:
> 1. **Ingatkan pengguna** untuk memeriksa dan menyamakan kembali kode rahasia **`FCM_WORKER_SECRET`** (serta memastikan file `app/google-services.json`, `debug.keystore.base64`, dan sistem notifikasi FCM tetap utuh).
> 2. **Beritahu tempat mengecek kode rahasia tersebut** (Panel Secrets AI Studio akun lama, Dashboard Cloudflare Workers `gageh-push`, atau bila perlu menyamakan ulang nilai baru).
> 3. **Tuntun pengguna langkah demi langkah** untuk memasangnya kembali di **panel Secrets AI Studio akun baru** (dan GitHub Actions Secrets jika membangun APK lewat GitHub Actions) sebelum melakukan perubahan atau build apa pun.
> 4. **Patuhi aturan wajib** di bagian *Aturan Emas Perlindungan Kode & Notifikasi* di bawah ini agar sistem notifikasi FCM, login Google, dan update OTA tidak rusak.

---

## 1. Pengingat & Panduan Memasang Ulang Kode Rahasia (`FCM_WORKER_SECRET`)

Karena file `.env` tidak ikut terbawa melalui GitHub maupun Export ZIP (`.gitignore`), maka ketika proyek ini dibuka di **akun AI Studio yang berbeda**, variabel rahasia di panel Secrets akun baru akan kosong. Jika Anda mem-build APK tanpa mengisi `FCM_WORKER_SECRET`, fitur pengiriman notifikasi push FCM dari APK ke Cloudflare Worker akan gagal dengan keterangan:
`FCM_WORKER_SECRET belum diisi di Secrets AI Studio`.

> **Catatan penting:** Jika Anda hanya melakukan update tampilan WebView via **OTA** (mengedit `app/src/main/assets/www/index.html` dan mendorong via Admin Kontrol / repo GitHub), APK lama di HP pengguna tidak di-build ulang sehingga notifikasi tetap berjalan normal. Pengisian `FCM_WORKER_SECRET` wajib dilakukan sebelum Anda melakukan **build APK baru** di akun baru ini.

### A. Tempat Mengecek Nilai `FCM_WORKER_SECRET` Anda

1. **Panel Secrets AI Studio (Akun Lama — Cara Paling Mudah)**
   - Buka proyek **Gageh Surian** di akun Google AI Studio Anda yang lama.
   - Buka menu **Secrets** (ikon kunci / pengaturan Environment / `.env`).
   - Cari variabel bernama **`FCM_WORKER_SECRET`** dan salin nilai aslinya.

2. **Dashboard Cloudflare Workers (Server Push FCM)**
   - Login ke **Cloudflare Dashboard** (`dash.cloudflare.com`) yang mengelola Worker Anda.
   - Masuk ke menu **Workers & Pages** → pilih Worker **`gageh-push`** (URL terpasang di aplikasi: `https://gageh-push.totarahman2204.workers.dev`).
   - Buka tab **Settings → Variables and Secrets**.
   - Cek variabel secret untuk header `X-FCM-Secret`.
   - *Catatan:* Jika nilai secret di Cloudflare terenkripsi/tersembunyi dan Anda juga sudah tidak punya akses ke akun AI Studio lama, Anda bisa **membuat kode rahasia baru yang sama persis** lalu menyimpannya di:
     - Cloudflare Worker (`gageh-push` → Settings → Variables and Secrets)
     - Panel Secrets AI Studio akun baru (`FCM_WORKER_SECRET`)
     - GitHub Repository Secrets (jika build APK lewat GitHub Actions)

3. **GitHub Actions Secrets (Jika Anda Mem-build APK via GitHub)**
   - Buka repositori **`Tota252/RTDB-mode-Gageh-Surian`** di GitHub *(sebelumnya `Tota252/Gageh-Surian-Beta`)*.
   - Masuk ke **Settings → Secrets and variables → Actions**.
   - Di sini Anda bisa melihat daftar nama secret (`FCM_WORKER_SECRET`, serta opsional `DEBUG_KEYSTORE_BASE64` dan `GOOGLE_SERVICES_JSON` bila diperlukan oleh `.github/workflows/main.yml`).
   - *Catatan:* GitHub tidak menampilkan nilai secret yang sudah tersimpan (hanya tombol *Update*), sehingga pengecekan nilai dilakukan dari AI Studio lama atau disamakan ulang dengan Cloudflare Worker.

### B. Langkah Memasang Kembali di Akun AI Studio Baru

1. Pastikan proyek di akun baru sudah berisi seluruh kode proyek dari repo **`Tota252/RTDB-mode-Gageh-Surian`** atau hasil Export ZIP proyek asli (jangan mulai dari proyek kosong).
2. Di akun AI Studio baru, buka panel **Secrets** (`.env`).
3. Tambahkan variabel baru:
   - **Key / Name:** `FCM_WORKER_SECRET`
   - **Value:** *(tempel nilai yang sama persis dengan yang ada di Cloudflare Worker `gageh-push`)*
4. Simpan perubahan Secret.
5. Pastikan file berikut **ada dan tidak berubah** di proyek:
   - `app/google-services.json` (`project_id`: `gageh-surian`, `package_name`: `com.gageh.surian`)
   - `debug.keystore.base64` (menjaga SHA-1 `fe7316c9ceb3f1b37961bb290869b3e6bd37fcc5` agar Login Google tidak ditolak)
   - `.env.example` (berisi template key `FCM_WORKER_SECRET=FCM_WORKER_SECRET_DEFAULT_VALUE`)
6. *(Opsional jika memakai GitHub Actions)* Pastikan di GitHub repo **Settings → Secrets and variables → Actions** nilai `FCM_WORKER_SECRET` juga sama.

---

## 2. Identitas & Arsitektur Teknis Proyek

- **Nama Aplikasi:** Gageh Surian
- **Application ID / Package Name:** `com.gageh.surian` (`namespace = "com.example"` tetap jangan diubah)
- **Project ID Firebase:** `gageh-surian` (`app/google-services.json`)
- **Repositori GitHub Aktif untuk OTA:** `Tota252/RTDB-mode-Gageh-Surian` (branch `main`; repo lama `Gageh-Surian-Beta` / `Update-aplikasi-gageh` sudah dianggap legacy)
- **Cloudflare Push Worker URL:** `https://gageh-push.totarahman2204.workers.dev`
- **Arsitektur Hybrid:**
  - **Lapisan Native Android (Kotlin):** Menangani WebView, Google Sign-In (`CredentialManager`), FCM Push Notification, Foreground/Background Poller, `SupabaseClient.kt`, Panggilan Suara/Ringtone, dan OTA Web Update Manager (`OtaWebUpdateManager.kt`).
  - **Lapisan Antarmuka Utama (WebView):** Seluruh UI login aplikasi, dashboard Penumpang (`#view-passenger`), dashboard Driver (`#view-driver`), dashboard Merchant, order, tarif, riwayat, chat, foto bukti delivery, dan pengaturan berada di **`app/src/main/assets/www/index.html`** bersama jembatan data **`app/src/main/assets/www/supabase-compat.js`**.
  - **Panel Admin Kontrol & Halaman Publik:** Berada di **`public/admin_kontrol_gageh_surian.html`** (termasuk pengaturan **Sistem → Update & OTA Aplikasi**), **`public/supabase-compat.js`** (harus identik dengan versi di `app/src/main/assets/www/`), dan **`public/menu.html`**.
  - **Backend Database & SQL:** Skema dan skrip perbaikan RLS/fungsi berada di folder **`supabase/`** (`schema.sql`, `fix_admin_actions.sql`, `fix_admin_login.sql`, `fix_auto_fee_deduct.sql`, `fix_merchant_menu_upload.sql`, `fix_merchant_rls_and_owner.sql`, `fix_merchants_catalog_and_register.sql`, dll.).

---

## 3. Aturan Emas Perlindungan Kode, OTA & Pengembangan (WAJIB DIPATUHI AI)

Agar sistem notifikasi FCM yang sudah berjalan normal, tanda tangan APK, login Google, UI, serta fitur yang sudah jalan tidak pernah rusak:

1. **DILARANG menyentuh atau mengubah file Native FCM & Notifikasi berikut kecuali pengguna meminta secara eksplisit dan sadar konsekuensi build ulang APK:**
   - `app/src/main/java/com/example/GagehFcmMessaging.kt`
   - `app/src/main/java/com/example/GagehNotificationEngine.kt`
   - `app/src/main/java/com/example/BackgroundFirestorePoller.kt`
   - `app/src/main/java/com/example/GoogleAuthHelper.kt`
   - `app/src/main/java/com/example/GagehSurianApplication.kt`
   - `app/src/main/AndroidManifest.xml`
   - *Jika ada perbaikan native Kotlin yang benar-benar dibutuhkan*, beri tahu pengguna terlebih dahulu dengan jelas bahwa perubahan tersebut baru aktif pada build APK berikutnya (tidak terkirim lewat OTA).
2. **DILARANG mengubah konfigurasi identitas & signing:**
   - Jangan ubah `applicationId` (`com.gageh.surian`), `namespace` (`com.example`), `signingConfigs` di `app/build.gradle.kts`.
   - Jangan hapus/timpa `debug.keystore.base64` maupun `app/google-services.json`.
   - Jangan hapus atau tulis nilai rahasia asli ke dalam kode sumber maupun ke dalam file `.env.example` / `.md`.
3. **Wajib OTA-First (Tanpa Build & Install Ulang APK):**
   - Prioritaskan seluruh perbaikan bug, UI, alur order/merchant/driver/user, dan sinkronisasi data lewat **WebView OTA** (`app/src/main/assets/www/index.html`, `app/src/main/assets/www/supabase-compat.js`, `app/src/main/assets/www/ota-manifest.json`, dan `public/admin_kontrol_gageh_surian.html`) agar pengguna **tidak perlu build & install ulang APK**.
   - Jangan menyentuh `OtaWebUpdateManager.kt` untuk kebutuhan update rutin. URL manifest & HTML default di `OtaWebUpdateManager.kt` dan `ota-manifest.json` wajib mengarah ke **`https://raw.githubusercontent.com/Tota252/RTDB-mode-Gageh-Surian/main/app/src/main/assets/www/...`**.
4. **Wajib Sinkronisasi Versi & Aset OTA di Semua Titik:**
   - Setiap kali selesai menerapkan perbaikan WebView yang akan dirilis via OTA, **wajib naikkan versi OTA secara seragam** di:
     1. `app/src/main/assets/www/ota-manifest.json` (`version`, `title`, `message`)
     2. `app/src/main/assets/www/index.html` (`BUNDLED_OTA_VERSION`)
     3. `public/admin_kontrol_gageh_surian.html` (preset default `otaVer`, `otaTitle`, `otaMsg`, dan `latestMf`)
   - Setiap kali mengubah `supabase-compat.js`, **wajib menjaga kedua file berikut 100% identik**:
     - `app/src/main/assets/www/supabase-compat.js`
     - `public/supabase-compat.js`
5. **Prinsip Patch Surgical / Zero Regression (Pertahankan Fitur & UI 100%):**
   - Gunakan teknik edit terarah (*patch surgical*) hanya pada bagian kode yang berkaitan langsung dengan permintaan.
   - **DILARANG** menulis ulang seluruh file HTML/JS dari awal.
   - **DILARANG** mengubah fitur yang sudah berjalan normal maupun merusak tampilan UI yang sudah stabil.
6. **Aturan Teknis Wajib untuk Fitur Inti:**
   - **Telepon Suara (WebRTC):** Konfigurasi `iceServers` wajib menggabungkan STUN + TURN (TCP/UDP, port 80 & 443) dengan `iceTransportPolicy: 'all'`, antrean `pendingIceCandidates` yang di-flush setelah `setRemoteDescription()`, auto ICE Restart bila koneksi tertahan di `checking`/`connecting` > 5 detik atau `disconnected`/`failed`, serta audio remote `<audio id="remoteAudio" autoplay playsinline>` dengan `muted = false`, `volume = 1.0`, dan `.play()`.
   - **Reaktivasi Order yang Dibatalkan:** Tombol **Aktifkan Kembali** di Admin Kontrol wajib menggunakan `try / catch / finally` (tidak macet di `"Memproses..."`), mengembalikan status aktif, menghapus `cancelledAt`/`cancelledBy`/`cancelReason`, mereset `driverId = null` bila ditawarkan ulang, memperbarui `updatedAt`, membuat `reactivatedAt = Date.now()`, dan menaikkan `dispatchSeq` (+1). Di sisi aplikasi, order dengan `reactivatedAt`/`dispatchSeq` baru wajib dibersihkan dari `handledOrderEvents`/`dismissedOrderIds`. Notifikasi reaktivasi wajib memakai ID event unik `orderId + "_" + reactivatedAt`.
   - **Merchant Online, Menu & Supabase RLS:** Pastikan sinkronisasi `status` dan `approvalStatus` tetap konsisten untuk data lama (`approved` tidak turun menjadi `pending` saat edit stok/kategori/varian; hanya reset ke `pending` bila `name`, `price`, `description`, atau `photos` berubah), `merchantId` di-trim saat pencocokan katalog, peringatan saldo minimal merchant (`< Rp 1.500`) ditampilkan jelas, dan operasi PATCH/upload memeriksa kegagalan RLS 0 baris serta menampilkan error jika gagal.
   - **Perubahan Database/RLS:** Jika ada perbaikan yang membutuhkan skrip SQL di folder `supabase/`, beri tahu pengguna secara singkat skrip mana yang perlu dijalankan di SQL Editor Supabase.
7. **Gaya Eksekusi & Komunikasi:**
   - Jangan menjelaskan panjang lebar letak masalah sebelum bertindak — langsung periksa dan terapkan perbaikan/patch yang diminta.
   - Setelah selesai, berikan ringkasan singkat dan jelas dalam Bahasa Indonesia berisi: apa yang sudah diperbarui (termasuk versi OTA terbaru bila diubah) dan langkah lanjut yang perlu dilakukan pengguna (push ke branch `main` GitHub → Admin Kontrol **Tarik dari Manifest** → **Simpan & Dorong Update OTA**, serta skrip SQL bila diperlukan).

---

## 4. Ringkasan Riwayat Percakapan & Pembaruan Terakhir yang Sudah Terpasang

Berikut rangkuman kebutuhan dan pembaruan yang telah diminta pengguna serta **sudah selesai diterapkan** pada kode proyek hingga titik ini (status terakhir OTA WebView: **versi `1.0.3`**):

1. **Kebijakan Pengembangan Tanpa Build Ulang APK:**
   - Pengguna sangat menjaga sistem notifikasi FCM yang sudah berjalan normal dan menginginkan perubahan fitur dashboard/antarmuka dilakukan lewat jalur WebView OTA (`Tota252/Gageh-Surian-Beta`) tanpa build & install ulang APK.

2. **Bukti Foto Wajib Saat Delivery Selesai (WebView OTA):**
   - Pada order **Delivery**, saat driver menggeser tombol selesai, muncul jendela pop-up (`#modal-delivery-proof`) yang mewajibkan driver melampirkan minimal 3 foto bukti pengantaran yang dikirimkan ke pelanggan melalui chat transaksi (`orders/{trxId}/messages`).

3. **Teks Footer Resmi Aplikasi:**
   - Penambahan teks footer di bagian bawah dashboard Penumpang dan Driver saat tidak ada transaksi aktif dengan penulisan persis:
     `"Gageh Surian Dikelola Dan dikembangkan Oleh Tota Rahman"`

4. **Ikon Pengaturan & Menu Aktivitas + Chat di Dalam Pengaturan (OTA `1.0.3`):**
   - Ikon pengaturan di pojok kanan atas dashboard Driver (`#btn-drv-account`) dan Penumpang (`#btn-pax-history`) diubah menjadi ikon **gerigi roda** (`fa-gear`).
   - Layar utama dashboard Penumpang & Driver tetap bersih tanpa tambahan menu grid di beranda; menu **Aktivitas** dan **Chat** diletakkan di dalam modal **Pengaturan & Akun** (`#modal-account-history`) sebagai **daftar kartu nama berurutan ke bawah** (bukan kotak ikon bersebelahan).
   - **Menu Aktivitas (`#modal-activity`):** Memuat seluruh aktivitas transaksi (perjalanan/delivery untuk Penumpang; perjalanan/delivery & top up saldo untuk Driver) lengkap dengan filter & detail transaksi.
   - **Menu Chat (`#modal-chat-contacts` & `#modal-chat-history-popup`):** Menampilkan daftar akun Driver/Penumpang yang pernah berinteraksi dan bertransaksi; saat diklik, membuka jendela pop-up riwayat chat dengan tombol **`X` kecil di pojok kanan atas** untuk menutup pop-up. Semua foto/gambar di dalamnya tampil **langsung di dalam aliran riwayat chat** (tanpa tab terpisah), serta dapat diklik untuk diperbesar (`#modal-chat-image-zoom`).

6. **Panel Admin Kontrol & Manajemen Merchant Terintegrasi Firebase Firestore (`public/admin_kontrol_gageh_surian.html`):**
   - Menambahkan fitur lengkap untuk mengontrol permintaan merchant secara real-time:
     - **Daftar & Status Merchant (`merchants`):** Memantau toko kuliner terdaftar, saldo dompet, status aktif/suspended, dan kontak.
     - **Verifikasi Top-Up Saldo Merchant (`merchant_topups`):** Daftar permintaan top-up saldo dengan tombol **Setujui (menambah saldo dompet merchant otomatis)** dan **Tolak** dengan alasan.
     - **Manajemen & Persetujuan Menu Makanan (`merchant_menus`):** Menampilkan daftar menu makanan, mengubah status aktif/nonaktif, dan menghapus menu.
     - **Sinkronisasi Cloud Firestore:** Terhubung langsung ke project Firebase `gageh-surian` (`gageh-surian-default-rtdb`).

5. **Status Terakhir Build & Verifikasi (OTA `3.2.4`):**
   - Versi OTA aktif saat ini: **`3.2.4`** (`app/src/main/assets/www/ota-manifest.json`, `BUNDLED_OTA_VERSION` di `app/src/main/assets/www/index.html`, dan preset di `public/admin_kontrol_gageh_surian.html`).
   - Perbaikan yang tercakup di OTA `3.2.4`: sinkronisasi filter `status` & `approvalStatus` menu merchant online, menjaga status disetujui saat edit stok/kategori/varian, cek saldo minimal Rp 1.500 di dashboard merchant, verifikasi RLS 0 baris, dan perbaikan path upload foto.
   - Kedua file `supabase-compat.js` (`app/src/main/assets/www/supabase-compat.js` dan `public/supabase-compat.js`) wajib identik dan lolos cek sintaks JS.
   - Proyek Android terverifikasi sukses dikompilasi (`compile_applet` sukses). *(Catatan: perbaikan kecil native Kotlin di `BackgroundFirestorePoller.kt` baru ikut aktif pada build APK berikutnya.)*

---

## 5. Daftar Periksa Cepat Saat Melanjutkan di Akun Baru / Rilis OTA

- [ ] Impor proyek dari repo `Tota252/RTDB-mode-Gageh-Surian` atau Export ZIP proyek asli.
- [ ] Cek nilai `FCM_WORKER_SECRET` dari panel Secrets akun AI Studio lama atau Cloudflare Worker `gageh-push`, lalu pasang ulang di panel **Secrets** akun AI Studio baru (wajib sebelum build APK).
- [ ] Pastikan `app/google-services.json` dan `debug.keystore.base64` masih ada dan tidak berubah.
- [ ] Patuhi seluruh **Aturan Emas** di Bagian 3 (OTA-First, Patch Surgical, Zero Regression, Sinkronisasi `supabase-compat.js`, dan jangan ubah file native/FCM tanpa izin eksplisit).
- [ ] Setiap rilis pembaruan WebView: naikkan versi OTA secara seragam di `ota-manifest.json`, `index.html`, dan `admin_kontrol_gageh_surian.html` → push ke branch `main` di `Tota252/RTDB-mode-Gageh-Surian` → di **Admin Kontrol** klik **Tarik dari Manifest** → **Simpan & Dorong Update OTA** (saat ini: **`3.2.4`**).
- [ ] Jalankan skrip perbaikan SQL terbaru di SQL Editor Supabase bila ada perubahan skema/RLS (mis. `supabase/fix_merchants_catalog_and_register.sql`).
