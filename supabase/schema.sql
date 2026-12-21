-- ============================================================================
-- GAGEH SURIAN — SUPABASE POSTGRESQL SCHEMA, RLS, REALTIME & STORAGE POLICIES
-- Jalankan seluruh skrip ini di Supabase Dashboard -> SQL Editor -> Run.
-- Skrip ini aman dijalankan ulang (idempotent).
-- ============================================================================

create extension if not exists pgcrypto;

-- ----------------------------------------------------------------------------
-- 1. TABEL ADMIN & FUNGSI KEAMANAN
-- ----------------------------------------------------------------------------
create table if not exists public.admin_users (
  email text primary key,
  auth_uid uuid unique,
  display_name text not null default 'Admin',
  created_at timestamptz not null default now()
);

-- Daftarkan email admin utama (otomatis terhubung ke auth_uid saat login Google)
insert into public.admin_users (email, display_name)
values ('totarahman2204@gmail.com', 'Tota Rahman')
on conflict (email) do nothing;

-- Fungsi helper cek Admin (hanya membaca tabel admin_users lewat token login sah)
create or replace function public.is_admin()
returns boolean
language sql
stable
security definer
set search_path = public
as $$
  select exists (
    select 1
    from public.admin_users a
    where (
      a.auth_uid = auth.uid()
      or (
        auth.uid() is not null
        and lower(a.email) = lower(coalesce(auth.jwt() ->> 'email', ''))
        and coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '') = 'google'
      )
    )
  );
$$;

-- Trigger otomatis mengisi updated_at
create or replace function public.touch_updated_at()
returns trigger
language plpgsql
as $$
begin
  new.updated_at := now();
  return new;
end;
$$;

-- Helper mengecek apakah user saat ini adalah pemilik akun
create or replace function public.is_owner_id(target_auth_uid uuid, target_email text)
returns boolean
language sql
stable
as $$
  select auth.uid() is not null and (
    (target_auth_uid is not null and target_auth_uid = auth.uid())
    or (
      coalesce(target_email, '') <> ''
      and lower(target_email) = lower(coalesce(auth.jwt() ->> 'email', ''))
      and coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '') = 'google'
    )
  );
$$;

-- ----------------------------------------------------------------------------
-- 2. TABEL AKUN: DRIVERS, PASSENGERS, MERCHANTS
-- ----------------------------------------------------------------------------
create table if not exists public.drivers (
  id text primary key,
  auth_uid uuid unique,
  email text,
  name text not null default '',
  phone text,
  status text not null default 'pending',
  is_online boolean not null default false,
  balance bigint not null default 0,
  suspended_balance bigint not null default 0,
  photo_url text,
  fcm_token text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_drivers_auth_uid on public.drivers(auth_uid);
create index if not exists idx_drivers_email on public.drivers(lower(email));
create index if not exists idx_drivers_status_online on public.drivers(status, is_online);

create table if not exists public.passengers (
  id text primary key,
  auth_uid uuid unique,
  email text,
  name text not null default '',
  phone text,
  status text not null default 'active',
  photo_url text,
  fcm_token text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_passengers_auth_uid on public.passengers(auth_uid);
create index if not exists idx_passengers_email on public.passengers(lower(email));

create table if not exists public.users (
  id text primary key,
  auth_uid uuid unique,
  role text not null default 'passenger',
  email text,
  name text not null default '',
  phone text,
  status text not null default 'active',
  photo_url text,
  fcm_token text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_users_auth_uid on public.users(auth_uid);
create index if not exists idx_users_email on public.users(lower(email));
create index if not exists idx_users_role on public.users(role);

create table if not exists public.merchants (
  id text primary key,
  auth_uid uuid unique,
  email text,
  name text not null default '',
  store_name text not null default '',
  phone text,
  status text not null default 'pending',
  is_online boolean not null default false,
  balance bigint not null default 0,
  suspended_balance bigint not null default 0,
  owner_photo_url text,
  store_front_photo_url text,
  store_side_photo_url text,
  fcm_token text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_merchants_auth_uid on public.merchants(auth_uid);
create index if not exists idx_merchants_email on public.merchants(lower(email));
create index if not exists idx_merchants_status_online on public.merchants(status, is_online);

-- Guard agar user non-admin TIDAK bisa mengubah saldo / status / auth_uid sendiri
create or replace function public.protect_account_privileged_fields()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if tg_op = 'UPDATE' then
      new.balance := old.balance;
      new.suspended_balance := old.suspended_balance;
      new.status := old.status;
      -- Izinkan pengaitan auth_uid SEKALI jika sebelumnya null (akun migrasi) dan email Google cocok
      if old.auth_uid is not null then
        new.auth_uid := old.auth_uid;
      elsif new.auth_uid is not null and (
        new.auth_uid <> auth.uid()
        or lower(coalesce(old.email, '')) <> lower(coalesce(auth.jwt() ->> 'email', ''))
        or coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '') <> 'google'
      ) then
        new.auth_uid := old.auth_uid;
      end if;
      new.email := old.email;
    elsif tg_op = 'INSERT' then
      new.balance := 0;
      new.suspended_balance := 0;
      if tg_table_name in ('drivers', 'merchants') then
        new.status := 'pending';
      else
        new.status := 'active';
      end if;
    end if;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_drivers_guard on public.drivers;
create trigger trg_drivers_guard before insert or update on public.drivers
for each row execute function public.protect_account_privileged_fields();

drop trigger if exists trg_merchants_guard on public.merchants;
create trigger trg_merchants_guard before insert or update on public.merchants
for each row execute function public.protect_account_privileged_fields();

create or replace function public.protect_passenger_privileged_fields()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if tg_op = 'UPDATE' then
      new.status := old.status;
      if old.auth_uid is not null then
        new.auth_uid := old.auth_uid;
      end if;
      new.email := old.email;
    end if;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_passengers_guard on public.passengers;
create trigger trg_passengers_guard before insert or update on public.passengers
for each row execute function public.protect_passenger_privileged_fields();

-- ----------------------------------------------------------------------------
-- 3. MENU MAKANAN (TEKS TERPISAH DARI FOTO AGAR LOADING SUPER CEPAT)
-- ----------------------------------------------------------------------------
create table if not exists public.food_menus (
  id text primary key,
  merchant_id text not null,
  name text not null default '',
  category text not null default '',
  price bigint not null default 0,
  description text not null default '',
  status text not null default 'pending',
  is_available boolean not null default true,
  photo_urls jsonb not null default '[]'::jsonb,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_food_menus_merchant on public.food_menus(merchant_id);
create index if not exists idx_food_menus_status on public.food_menus(status, is_available);

create or replace function public.protect_food_menu_status()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if tg_op = 'INSERT' then
      new.status := 'pending';
    elsif tg_op = 'UPDATE' then
      -- Jika merchant mengubah nama/harga/foto/deskripsi, kembalikan ke pending untuk ditinjau admin
      if new.name is distinct from old.name
         or new.price is distinct from old.price
         or new.description is distinct from old.description
         or new.photo_urls is distinct from old.photo_urls then
        new.status := 'pending';
      else
        new.status := old.status;
      end if;
    end if;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_food_menus_guard on public.food_menus;
create trigger trg_food_menus_guard before insert or update on public.food_menus
for each row execute function public.protect_food_menu_status();

-- ----------------------------------------------------------------------------
-- 4. ORDER & PESAN CHAT (TERMASUK BUKTI PENGANTARAN VIA STORAGE)
-- ----------------------------------------------------------------------------
create table if not exists public.orders (
  id text primary key,
  service_type text not null default 'ride',
  status text not null default 'pending',
  passenger_id text,
  driver_id text,
  merchant_id text,
  target_driver_id text,
  total_price bigint not null default 0,
  buyer_payment_proof_path text,
  admin_to_merchant_proof_path text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_orders_status on public.orders(status);
create index if not exists idx_orders_passenger on public.orders(passenger_id);
create index if not exists idx_orders_driver on public.orders(driver_id);
create index if not exists idx_orders_merchant on public.orders(merchant_id);
create index if not exists idx_orders_target_driver on public.orders(target_driver_id);
create index if not exists idx_orders_created_at on public.orders(created_at desc);

drop trigger if exists trg_orders_touch on public.orders;
create trigger trg_orders_touch before update on public.orders
for each row execute function public.touch_updated_at();

create table if not exists public.order_messages (
  id text primary key default gen_random_uuid()::text,
  order_id text not null references public.orders(id) on delete cascade,
  sender_id text,
  sender_role text,
  text text not null default '',
  image_path text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);
create index if not exists idx_order_messages_order on public.order_messages(order_id, created_at asc);

-- Helper apakah user terlibat dalam order tertentu
create or replace function public.is_order_participant(p_order_id text)
returns boolean
language sql
stable
security definer
set search_path = public
as $$
  select public.is_admin() or exists (
    select 1
    from public.orders o
    where o.id = p_order_id
      and (
        exists (select 1 from public.passengers p where p.id = o.passenger_id and public.is_owner_id(p.auth_uid, p.email))
        or exists (select 1 from public.drivers d where (d.id = o.driver_id or d.id = o.target_driver_id) and public.is_owner_id(d.auth_uid, d.email))
        or exists (select 1 from public.merchants m where m.id = o.merchant_id and public.is_owner_id(m.auth_uid, m.email))
      )
  );
$$;

-- ----------------------------------------------------------------------------
-- 5. TOP-UP SALDO (DRIVER & MERCHANT) + RPC ATOMIK
-- ----------------------------------------------------------------------------
create table if not exists public.topups (
  id text primary key,
  account_role text not null check (account_role in ('driver', 'merchant')),
  account_id text not null,
  account_name text not null default '',
  amount bigint not null check (amount >= 0),
  proof_path text,
  status text not null default 'pending',
  reject_reason text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists idx_topups_status on public.topups(status, created_at desc);
create index if not exists idx_topups_account on public.topups(account_role, account_id);

drop trigger if exists trg_topups_touch on public.topups;
create trigger trg_topups_touch before update on public.topups
for each row execute function public.touch_updated_at();

-- RPC Admin menyetujui top-up secara atomik (anti double-approve & anti selisih saldo)
create or replace function public.admin_approve_topup(p_topup_id text)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  v_topup public.topups%rowtype;
  v_new_balance bigint;
begin
  if not public.is_admin() then
    raise exception 'Akses ditolak: hanya Admin yang bisa menyetujui top-up.';
  end if;

  select * into v_topup from public.topups where id = p_topup_id for update;
  if not found then
    raise exception 'Data top-up tidak ditemukan.';
  end if;
  if v_topup.status = 'approved' then
    return jsonb_build_object('ok', true, 'already_approved', true);
  end if;
  if v_topup.status <> 'pending' then
    raise exception 'Status top-up saat ini (%) tidak bisa disetujui.', v_topup.status;
  end if;

  if v_topup.account_role = 'driver' then
    update public.drivers
    set balance = balance + v_topup.amount, updated_at = now()
    where id = v_topup.account_id
    returning balance into v_new_balance;
  else
    update public.merchants
    set balance = balance + v_topup.amount, updated_at = now()
    where id = v_topup.account_id
    returning balance into v_new_balance;
  end if;

  if v_new_balance is null then
    raise exception 'Akun tujuan top-up tidak ditemukan.';
  end if;

  update public.topups
  set status = 'approved', updated_at = now()
  where id = p_topup_id;

  return jsonb_build_object('ok', true, 'new_balance', v_new_balance);
end;
$$;

-- RPC Admin mengubah saldo secara aman (atomic adjust)
create or replace function public.admin_adjust_balance(
  p_role text,
  p_account_id text,
  p_delta bigint
)
returns bigint
language plpgsql
security definer
set search_path = public
as $$
declare
  v_new_balance bigint;
begin
  if not public.is_admin() then
    raise exception 'Akses ditolak: hanya Admin yang bisa mengubah saldo.';
  end if;

  if p_role = 'driver' then
    update public.drivers
    set balance = greatest(0, balance + p_delta), updated_at = now()
    where id = p_account_id
    returning balance into v_new_balance;
  elsif p_role = 'merchant' then
    update public.merchants
    set balance = greatest(0, balance + p_delta), updated_at = now()
    where id = p_account_id
    returning balance into v_new_balance;
  else
    raise exception 'Role tidak valid.';
  end if;

  if v_new_balance is null then
    raise exception 'Akun tidak ditemukan.';
  end if;
  return v_new_balance;
end;
$$;

-- ----------------------------------------------------------------------------
-- 6. TABEL PENDUKUNG: LOKASI, CS, KONFIGURASI, NOTIFIKASI, BROADCAST, CALLS
-- ----------------------------------------------------------------------------
create table if not exists public.account_locations (
  id text primary key,
  account_role text,
  lat double precision,
  lng double precision,
  data jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);

create table if not exists public.cs_reports (
  id text primary key,
  account_id text,
  account_role text,
  status text not null default 'open',
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table if not exists public.app_config (
  id text primary key,
  data jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);

create table if not exists public.server_configs (
  id text primary key,
  data jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);

create table if not exists public.status_notifications (
  id text primary key,
  target_id text,
  target_role text,
  is_read boolean not null default false,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);
create index if not exists idx_status_notif_target on public.status_notifications(target_id, created_at desc);

create table if not exists public.broadcasts (
  id text primary key,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);

create table if not exists public.deleted_accounts (
  id text primary key,
  account_role text,
  data jsonb not null default '{}'::jsonb,
  deleted_at timestamptz not null default now()
);

create table if not exists public.calls (
  id text primary key,
  caller_id text,
  callee_id text,
  status text not null default 'ringing',
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

create table if not exists public.call_candidates (
  id text primary key default gen_random_uuid()::text,
  call_id text not null references public.calls(id) on delete cascade,
  sender_id text,
  data jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);

create table if not exists public.device_locations (
  id text primary key,
  account_role text,
  lat double precision,
  lng double precision,
  data jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);
create index if not exists idx_device_locations_role on public.device_locations(account_role, updated_at desc);

create table if not exists public.app_stats (
  id text primary key,
  data jsonb not null default '{}'::jsonb,
  updated_at timestamptz not null default now()
);

drop trigger if exists trg_users_touch on public.users;
create trigger trg_users_touch before update on public.users
for each row execute function public.touch_updated_at();

drop trigger if exists trg_account_locations_touch on public.account_locations;
create trigger trg_account_locations_touch before update on public.account_locations
for each row execute function public.touch_updated_at();

drop trigger if exists trg_device_locations_touch on public.device_locations;
create trigger trg_device_locations_touch before update on public.device_locations
for each row execute function public.touch_updated_at();

drop trigger if exists trg_app_stats_touch on public.app_stats;
create trigger trg_app_stats_touch before update on public.app_stats
for each row execute function public.touch_updated_at();

-- ----------------------------------------------------------------------------
-- 7. AKTIFKAN ROW LEVEL SECURITY (RLS) DI SEMUA TABEL
-- ----------------------------------------------------------------------------
alter table public.admin_users enable row level security;
alter table public.users enable row level security;
alter table public.drivers enable row level security;
alter table public.passengers enable row level security;
alter table public.merchants enable row level security;
alter table public.food_menus enable row level security;
alter table public.orders enable row level security;
alter table public.order_messages enable row level security;
alter table public.topups enable row level security;
alter table public.account_locations enable row level security;
alter table public.device_locations enable row level security;
alter table public.cs_reports enable row level security;
alter table public.app_config enable row level security;
alter table public.app_stats enable row level security;
alter table public.server_configs enable row level security;
alter table public.status_notifications enable row level security;
alter table public.broadcasts enable row level security;
alter table public.deleted_accounts enable row level security;
alter table public.calls enable row level security;
alter table public.call_candidates enable row level security;

-- admin_users
drop policy if exists admin_users_read on public.admin_users;
create policy admin_users_read on public.admin_users for select to anon, authenticated
  using (public.is_admin() or (auth.uid() is not null and auth_uid = auth.uid()));

-- users (akun umum / sinkronisasi profil)
drop policy if exists users_select on public.users;
create policy users_select on public.users for select to anon, authenticated
  using (true);

drop policy if exists users_insert on public.users;
create policy users_insert on public.users for insert to anon, authenticated
  with check (public.is_admin() or auth_uid is null or auth_uid = auth.uid());

drop policy if exists users_update on public.users;
create policy users_update on public.users for update to anon, authenticated
  using (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email))
  with check (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email));

drop policy if exists users_delete on public.users;
create policy users_delete on public.users for delete to authenticated
  using (public.is_admin());

-- drivers (driver online & daftar aktif terlihat agar pencarian driver selalu muncul; field sensitif dijaga trigger)
drop policy if exists drivers_select on public.drivers;
create policy drivers_select on public.drivers for select to anon, authenticated
  using (
    public.is_admin()
    or public.is_owner_id(auth_uid, email)
    or coalesce(status, '') <> 'deleted'
  );

drop policy if exists drivers_insert on public.drivers;
create policy drivers_insert on public.drivers for insert to anon, authenticated
  with check (public.is_admin() or auth_uid is null or auth_uid = auth.uid());

drop policy if exists drivers_update on public.drivers;
create policy drivers_update on public.drivers for update to anon, authenticated
  using (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email))
  with check (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email));

drop policy if exists drivers_delete on public.drivers;
create policy drivers_delete on public.drivers for delete to authenticated
  using (public.is_admin());

-- passengers (login penumpang tanpa Google diizinkan daftar/update profil sendiri; status dijaga trigger)
drop policy if exists passengers_select on public.passengers;
create policy passengers_select on public.passengers for select to anon, authenticated
  using (true);

drop policy if exists passengers_insert on public.passengers;
create policy passengers_insert on public.passengers for insert to anon, authenticated
  with check (public.is_admin() or auth_uid is null or auth_uid = auth.uid());

drop policy if exists passengers_update on public.passengers;
create policy passengers_update on public.passengers for update to anon, authenticated
  using (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email))
  with check (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email));

drop policy if exists passengers_delete on public.passengers;
create policy passengers_delete on public.passengers for delete to authenticated
  using (public.is_admin());

-- merchants (gerai aktif bisa dilihat publik; saldo & status dijaga trigger)
drop policy if exists merchants_select on public.merchants;
create policy merchants_select on public.merchants for select to anon, authenticated
  using (status = 'active' or public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email));

drop policy if exists merchants_insert on public.merchants;
create policy merchants_insert on public.merchants for insert to anon, authenticated
  with check (public.is_admin() or auth_uid is null or auth_uid = auth.uid());

drop policy if exists merchants_update on public.merchants;
create policy merchants_update on public.merchants for update to anon, authenticated
  using (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email))
  with check (public.is_admin() or auth_uid is null or public.is_owner_id(auth_uid, email));

drop policy if exists merchants_delete on public.merchants;
create policy merchants_delete on public.merchants for delete to authenticated
  using (public.is_admin());

-- food_menus (menu approved dilihat publik; edit non-admin otomatis pending lewat trigger)
drop policy if exists food_menus_select on public.food_menus;
create policy food_menus_select on public.food_menus for select to anon, authenticated
  using (
    status = 'approved'
    or public.is_admin()
    or exists (
      select 1 from public.merchants m
      where m.id = merchant_id and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  );

drop policy if exists food_menus_write on public.food_menus;
create policy food_menus_write on public.food_menus for all to anon, authenticated
  using (
    public.is_admin()
    or exists (
      select 1 from public.merchants m
      where m.id = merchant_id and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  )
  with check (
    public.is_admin()
    or exists (
      select 1 from public.merchants m
      where m.id = merchant_id and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  );

-- orders (penumpang, driver, merchant, dan admin kontrol sinkron realtime)
drop policy if exists orders_select on public.orders;
create policy orders_select on public.orders for select to anon, authenticated
  using (true);

drop policy if exists orders_insert on public.orders;
create policy orders_insert on public.orders for insert to anon, authenticated
  with check (true);

drop policy if exists orders_update on public.orders;
create policy orders_update on public.orders for update to anon, authenticated
  using (true)
  with check (true);

drop policy if exists orders_delete on public.orders;
create policy orders_delete on public.orders for delete to authenticated
  using (public.is_admin());

-- order_messages
drop policy if exists order_messages_select on public.order_messages;
create policy order_messages_select on public.order_messages for select to anon, authenticated
  using (true);

drop policy if exists order_messages_insert on public.order_messages;
create policy order_messages_insert on public.order_messages for insert to anon, authenticated
  with check (true);

drop policy if exists order_messages_update on public.order_messages;
create policy order_messages_update on public.order_messages for update to anon, authenticated
  using (true)
  with check (true);

drop policy if exists order_messages_delete on public.order_messages;
create policy order_messages_delete on public.order_messages for delete to authenticated
  using (public.is_admin());

-- topups (baca & ajukan pending oleh pemilik/admin; approval saldo tetap lewat admin / RPC)
drop policy if exists topups_select on public.topups;
create policy topups_select on public.topups for select to anon, authenticated
  using (
    public.is_admin()
    or (account_role = 'driver' and exists (select 1 from public.drivers d where d.id = account_id and (d.auth_uid is null or public.is_owner_id(d.auth_uid, d.email))))
    or (account_role = 'merchant' and exists (select 1 from public.merchants m where m.id = account_id and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))))
  );

drop policy if exists topups_insert on public.topups;
create policy topups_insert on public.topups for insert to anon, authenticated
  with check (
    public.is_admin()
    or (
      status = 'pending' and (
        (account_role = 'driver' and exists (select 1 from public.drivers d where d.id = account_id and (d.auth_uid is null or public.is_owner_id(d.auth_uid, d.email))))
        or (account_role = 'merchant' and exists (select 1 from public.merchants m where m.id = account_id and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))))
      )
    )
  );

drop policy if exists topups_admin_write on public.topups;
create policy topups_admin_write on public.topups for update to authenticated
  using (public.is_admin()) with check (public.is_admin());

drop policy if exists topups_admin_delete on public.topups;
create policy topups_admin_delete on public.topups for delete to authenticated
  using (public.is_admin());

-- account_locations & device_locations (lokasi live untuk peta admin, penumpang, driver)
drop policy if exists account_locations_read on public.account_locations;
create policy account_locations_read on public.account_locations for select to anon, authenticated
  using (true);

drop policy if exists account_locations_write on public.account_locations;
create policy account_locations_write on public.account_locations for all to anon, authenticated
  using (true)
  with check (true);

drop policy if exists device_locations_read on public.device_locations;
create policy device_locations_read on public.device_locations for select to anon, authenticated
  using (true);

drop policy if exists device_locations_write on public.device_locations;
create policy device_locations_write on public.device_locations for all to anon, authenticated
  using (true)
  with check (true);

-- cs_reports (penumpang bisa melapor; admin kontrol mengelola status/hapus)
drop policy if exists cs_reports_select on public.cs_reports;
create policy cs_reports_select on public.cs_reports for select to anon, authenticated
  using (true);

drop policy if exists cs_reports_insert on public.cs_reports;
create policy cs_reports_insert on public.cs_reports for insert to anon, authenticated
  with check (status = 'open' or public.is_admin());

drop policy if exists cs_reports_admin_update on public.cs_reports;
create policy cs_reports_admin_update on public.cs_reports for update to authenticated
  using (public.is_admin()) with check (public.is_admin());

drop policy if exists cs_reports_admin_delete on public.cs_reports;
create policy cs_reports_admin_delete on public.cs_reports for delete to authenticated
  using (public.is_admin());

-- app_config, app_stats & server_configs
drop policy if exists app_config_read on public.app_config;
create policy app_config_read on public.app_config for select to anon, authenticated using (true);
drop policy if exists app_config_write on public.app_config;
create policy app_config_write on public.app_config for all to authenticated
  using (public.is_admin()) with check (public.is_admin());

drop policy if exists app_stats_read on public.app_stats;
create policy app_stats_read on public.app_stats for select to anon, authenticated using (true);
drop policy if exists app_stats_write on public.app_stats;
create policy app_stats_write on public.app_stats for all to anon, authenticated
  using (true) with check (true);

drop policy if exists server_configs_read on public.server_configs;
create policy server_configs_read on public.server_configs for select to anon, authenticated using (true);
drop policy if exists server_configs_write on public.server_configs;
create policy server_configs_write on public.server_configs for all to authenticated
  using (public.is_admin()) with check (public.is_admin());

-- status_notifications (semua baca, user boleh tandai sudah dibaca, tulis penuh hanya admin)
drop policy if exists status_notif_select on public.status_notifications;
create policy status_notif_select on public.status_notifications for select to anon, authenticated
  using (true);
drop policy if exists status_notif_mark_read on public.status_notifications;
create policy status_notif_mark_read on public.status_notifications for update to anon, authenticated
  using (true) with check (true);
drop policy if exists status_notif_write on public.status_notifications;
create policy status_notif_write on public.status_notifications for insert to authenticated
  with check (public.is_admin());
drop policy if exists status_notif_delete on public.status_notifications;
create policy status_notif_delete on public.status_notifications for delete to authenticated
  using (public.is_admin());

-- broadcasts
drop policy if exists broadcasts_read on public.broadcasts;
create policy broadcasts_read on public.broadcasts for select to anon, authenticated using (true);
drop policy if exists broadcasts_write on public.broadcasts;
create policy broadcasts_write on public.broadcasts for all to authenticated
  using (public.is_admin()) with check (public.is_admin());

-- deleted_accounts (hanya admin)
drop policy if exists deleted_accounts_admin on public.deleted_accounts;
create policy deleted_accounts_admin on public.deleted_accounts for all to authenticated
  using (public.is_admin()) with check (public.is_admin());

-- calls & call_candidates (panggilan suara antar penumpang/driver/merchant)
drop policy if exists calls_rw on public.calls;
create policy calls_rw on public.calls for all to anon, authenticated
  using (true)
  with check (true);

drop policy if exists call_candidates_rw on public.call_candidates;
create policy call_candidates_rw on public.call_candidates for all to anon, authenticated
  using (true)
  with check (true);

-- ----------------------------------------------------------------------------
-- 8. KEAMANAN STORAGE BUCKETS (gageh-public & gageh-private)
-- ----------------------------------------------------------------------------
drop policy if exists "gageh_public_read" on storage.objects;
create policy "gageh_public_read" on storage.objects for select
  using (bucket_id = 'gageh-public');

drop policy if exists "gageh_public_insert" on storage.objects;
create policy "gageh_public_insert" on storage.objects for insert to anon, authenticated
  with check (
    bucket_id = 'gageh-public'
    and (
      public.is_admin()
      or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
      or (storage.foldername(name))[1] in ('anon', 'pax')
    )
  );

drop policy if exists "gageh_public_update" on storage.objects;
create policy "gageh_public_update" on storage.objects for update to anon, authenticated
  using (
    bucket_id = 'gageh-public'
    and (
      public.is_admin()
      or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
      or (storage.foldername(name))[1] in ('anon', 'pax')
    )
  );

drop policy if exists "gageh_public_delete" on storage.objects;
create policy "gageh_public_delete" on storage.objects for delete to authenticated
  using (
    bucket_id = 'gageh-public'
    and (public.is_admin() or (storage.foldername(name))[1] = auth.uid()::text)
  );

drop policy if exists "gageh_private_select" on storage.objects;
create policy "gageh_private_select" on storage.objects for select to anon, authenticated
  using (
    bucket_id = 'gageh-private'
    and (
      public.is_admin()
      or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
      or (storage.foldername(name))[1] = 'pax'
      or (storage.foldername(name))[2] in ('order_messages', 'orders')
    )
  );

drop policy if exists "gageh_private_insert" on storage.objects;
create policy "gageh_private_insert" on storage.objects for insert to authenticated
  with check (
    bucket_id = 'gageh-private'
    and (public.is_admin() or (storage.foldername(name))[1] = auth.uid()::text or (storage.foldername(name))[1] = 'pax')
  );

drop policy if exists "gageh_private_pax_insert" on storage.objects;
create policy "gageh_private_pax_insert" on storage.objects for insert to anon
  with check (
    bucket_id = 'gageh-private'
    and (storage.foldername(name))[1] in ('pax', 'anon')
  );

drop policy if exists "gageh_private_update" on storage.objects;
create policy "gageh_private_update" on storage.objects for update to anon, authenticated
  using (
    bucket_id = 'gageh-private'
    and (
      public.is_admin()
      or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
      or (storage.foldername(name))[1] in ('pax', 'anon')
    )
  );

drop policy if exists "gageh_private_delete" on storage.objects;
create policy "gageh_private_delete" on storage.objects for delete to authenticated
  using (
    bucket_id = 'gageh-private'
    and (public.is_admin() or (storage.foldername(name))[1] = auth.uid()::text)
  );

-- ----------------------------------------------------------------------------
-- 9. AKTIFKAN SUPABASE REALTIME (SINKRON LANGSUNG / INSTAN)
-- ----------------------------------------------------------------------------
do $$
declare
  tbl text;
  tbls text[] := array[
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
    'calls',
    'call_candidates'
  ];
begin
  foreach tbl in array tbls loop
    if not exists (
      select 1
      from pg_publication_tables
      where pubname = 'supabase_realtime'
        and schemaname = 'public'
        and tablename = tbl
    ) then
      execute format('alter publication supabase_realtime add table public.%I', tbl);
    end if;
    execute format('alter table public.%I replica identity full', tbl);
  end loop;
end;
$$;

-- ----------------------------------------------------------------------------
-- 10. HAK AKSES TABEL POSTGRESQL (PERBAIKI PERMISSION DENIED UNTUK ANON & AUTHENTICATED)
-- ----------------------------------------------------------------------------
grant usage on schema public to anon, authenticated, service_role;
grant all on all tables in schema public to service_role;
grant all on all sequences in schema public to service_role;
grant all on all routines in schema public to service_role;

grant select, insert, update, delete on all tables in schema public to authenticated;
grant usage, select on all sequences in schema public to anon, authenticated;
grant execute on all functions in schema public to anon, authenticated;

grant select on public.admin_users to anon, authenticated;
grant select, insert, update, delete on
  public.users,
  public.drivers,
  public.passengers,
  public.merchants,
  public.food_menus,
  public.orders,
  public.order_messages,
  public.topups,
  public.account_locations,
  public.device_locations,
  public.cs_reports,
  public.app_config,
  public.app_stats,
  public.server_configs,
  public.status_notifications,
  public.broadcasts,
  public.deleted_accounts,
  public.calls,
  public.call_candidates
to anon;

alter default privileges in schema public grant all on tables to service_role;
alter default privileges in schema public grant all on sequences to service_role;
alter default privileges in schema public grant all on routines to service_role;

alter default privileges in schema public grant select, insert, update, delete on tables to anon, authenticated;
alter default privileges in schema public grant usage, select on sequences to anon, authenticated;
alter default privileges in schema public grant execute on functions to anon, authenticated;


