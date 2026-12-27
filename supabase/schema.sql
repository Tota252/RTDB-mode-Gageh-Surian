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
        and (
          coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '') = 'google'
          or coalesce((auth.jwt() -> 'app_metadata' -> 'providers'), '[]'::jsonb) ? 'google'
          or coalesce((auth.jwt() -> 'user_metadata' ->> 'email_verified')::boolean, false) = true
        )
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
      and lower(trim(target_email)) = lower(trim(coalesce(auth.jwt() ->> 'email', '')))
      and (
        lower(coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '')) = 'google'
        or coalesce((auth.jwt() -> 'app_metadata' -> 'providers'), '[]'::jsonb) ? 'google'
        or lower(coalesce((auth.jwt() -> 'user_metadata' ->> 'email_verified'), 'false')) = 'true'
      )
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
  auth_uid uuid,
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
create unique index if not exists merchants_auth_uid_active_uidx
  on public.merchants (auth_uid)
  where auth_uid is not null
    and (
      lower(coalesce(data ->> 'isSuspended', 'false')) = 'true'
      or (
        lower(coalesce(status, '')) <> 'deleted'
        and lower(coalesce(data ->> 'deletedByAdmin', 'false')) <> 'true'
      )
    );
create index if not exists idx_merchants_email on public.merchants(lower(email));
create index if not exists idx_merchants_status_online on public.merchants(status, is_online);

-- Guard agar user non-admin TIDAK bisa mengubah saldo / status / auth_uid sendiri
create or replace function public.protect_account_privileged_fields()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_act text := lower(trim(coalesce(new.data ->> 'activationStatus', '')));
  v_is_act boolean := lower(coalesce(new.data ->> 'isActivated', 'false')) = 'true';
  v_is_susp boolean := lower(coalesce(new.data ->> 'isSuspended', 'false')) = 'true';
  v_is_del boolean := lower(coalesce(new.data ->> 'deletedByAdmin', 'false')) = 'true'
                      or lower(coalesce(new.status, '')) = 'deleted';
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated')
     and not public.is_admin()
     and coalesce(current_setting('app.allow_fee_deduct', true), '') <> '1' then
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
        or not (
          lower(coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '')) = 'google'
          or coalesce((auth.jwt() -> 'app_metadata' -> 'providers'), '[]'::jsonb) ? 'google'
          or lower(coalesce((auth.jwt() -> 'user_metadata' ->> 'email_verified'), 'false')) = 'true'
        )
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
  else
    if tg_table_name in ('drivers', 'merchants') then
      if v_is_del and not v_is_susp then
        new.status := 'deleted';
        if tg_table_name = 'merchants' then
          new.auth_uid := null;
        end if;
      elsif v_is_susp then
        new.status := 'deleted';
      elsif v_act = 'rejected' then
        new.status := 'rejected';
      elsif v_act in ('approved', 'active') or v_is_act then
        new.status := 'active';
      end if;
    end if;
  end if;
  new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{balance}', to_jsonb(coalesce(new.balance, 0)), true);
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
declare
  v_appr text := lower(trim(coalesce(new.data ->> 'approvalStatus', '')));
  v_del boolean := lower(coalesce(new.data ->> 'deletedByAdmin', 'false')) = 'true';
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if tg_op = 'INSERT' then
      new.status := 'pending';
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{approvalStatus}', '"pending"'::jsonb, true);
    elsif tg_op = 'UPDATE' then
      -- Jika merchant mengubah nama/harga/foto/deskripsi, kembalikan ke pending untuk ditinjau admin
      if new.name is distinct from old.name
         or new.price is distinct from old.price
         or new.description is distinct from old.description
         or new.photo_urls is distinct from old.photo_urls then
        new.status := 'pending';
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{approvalStatus}', '"pending"'::jsonb, true);
      else
        new.status := old.status;
      end if;
    end if;
  else
    if v_del then
      new.status := 'deleted';
    elsif v_appr in ('approved', 'rejected', 'pending') then
      new.status := v_appr;
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{approvalStatus}', to_jsonb(v_appr), true);
    elsif lower(coalesce(new.status, '')) in ('approved', 'rejected', 'pending') then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{approvalStatus}', to_jsonb(lower(new.status)), true);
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

create or replace function public.protect_order_state_regression()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_old_seq bigint := coalesce(nullif(old.data ->> 'dispatchSeq', '')::bigint, 0);
  v_new_seq bigint := coalesce(nullif(new.data ->> 'dispatchSeq', '')::bigint, 0);
  v_old_react bigint := coalesce(nullif(old.data ->> 'reactivatedAt', '')::bigint, 0);
  v_new_react bigint := coalesce(nullif(new.data ->> 'reactivatedAt', '')::bigint, 0);
  v_is_newer_reactivation boolean := (v_new_seq > v_old_seq) or (v_new_react > v_old_react) or (coalesce(new.data ->> '__adminReactivate', 'false') = 'true');
begin
  if old.status in ('accepted', 'arrived', 'completed') and not v_is_newer_reactivation then
    -- Cegah overwrite stale kembali ke searching/pending/no_driver setelah order sudah diterima/selesai
    if new.status in ('searching', 'pending', 'no_driver') then
      new.status := old.status;
      new.driver_id := old.driver_id;
      new.target_driver_id := old.target_driver_id;
      if old.data ? 'driverId' then
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverId}', old.data -> 'driverId', true);
      end if;
      if old.data ? 'driverName' then
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverName}', old.data -> 'driverName', true);
      end if;
      if old.data ? 'driverPlat' then
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverPlat}', old.data -> 'driverPlat', true);
      end if;
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{status}', to_jsonb(old.status), true);
    elsif old.status in ('accepted', 'arrived') and coalesce(old.driver_id, '') <> '' and coalesce(new.driver_id, '') <> '' and new.driver_id <> old.driver_id then
      -- Cegah driver lain menimpa order yang sudah dipegang driver pertama
      new.driver_id := old.driver_id;
      new.status := old.status;
      if old.data ? 'driverId' then
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverId}', old.data -> 'driverId', true);
      end if;
      if old.data ? 'driverName' then
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverName}', old.data -> 'driverName', true);
      end if;
    end if;
  end if;
  if not (v_is_newer_reactivation and old.status <> 'completed') then
    if (old.data ? 'driverFeeDeductedAt') and not (coalesce(new.data, '{}'::jsonb) ? 'driverFeeDeductedAt') then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverFeeDeductedAt}', old.data -> 'driverFeeDeductedAt', true);
    end if;
    if (old.data ? 'driverFeeDeducted') and not (coalesce(new.data, '{}'::jsonb) ? 'driverFeeDeducted') then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{driverFeeDeducted}', old.data -> 'driverFeeDeducted', true);
    end if;
    if (old.data ? 'merchantFeeDeductedAt') and not (coalesce(new.data, '{}'::jsonb) ? 'merchantFeeDeductedAt') then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{merchantFeeDeductedAt}', old.data -> 'merchantFeeDeductedAt', true);
    end if;
    if (old.data ? 'merchantFeeDeducted') and not (coalesce(new.data, '{}'::jsonb) ? 'merchantFeeDeducted') then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{merchantFeeDeducted}', old.data -> 'merchantFeeDeducted', true);
    end if;
  end if;
  if coalesce(new.data ->> '__adminReactivate', '') <> '' then
    new.data := coalesce(new.data, '{}'::jsonb) - '__adminReactivate';
  end if;
  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_orders_touch on public.orders;
create trigger trg_orders_touch before update on public.orders
for each row execute function public.protect_order_state_regression();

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

-- RPC Pemotongan Biaya Layanan Otomatis (Rp 1.500) Saat Order Selesai (Idempoten & Aman dari Trigger Saldo)
create or replace function public.complete_order_deduct_fee(
  p_role text,
  p_account_id text,
  p_order_id text,
  p_fee bigint default 1500
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  v_role text := lower(trim(coalesce(p_role, '')));
  v_account_id text := trim(coalesce(p_account_id, ''));
  v_order_id text := trim(coalesce(p_order_id, ''));
  v_fee bigint := greatest(1, least(5000, coalesce(p_fee, 1500)));
  v_cur_balance bigint := 0;
  v_new_balance bigint := 0;
  v_drv_online boolean := false;
  v_drv_data jsonb := '{}'::jsonb;
  v_order public.orders%rowtype;
  v_deduct_key text;
  v_amount_key text;
  v_now_ms bigint := (extract(epoch from clock_timestamp()) * 1000)::bigint;
begin
  if v_role in ('drivers', 'driver') then
    v_role := 'driver';
    v_deduct_key := 'driverFeeDeductedAt';
    v_amount_key := 'driverFeeDeducted';
  elsif v_role in ('merchants', 'merchant') then
    v_role := 'merchant';
    v_deduct_key := 'merchantFeeDeductedAt';
    v_amount_key := 'merchantFeeDeducted';
  else
    raise exception 'Role pemotongan fee tidak valid (%).', p_role;
  end if;

  if v_account_id = '' or v_order_id = '' then
    raise exception 'ID akun dan ID order wajib diisi untuk pemotongan biaya layanan.';
  end if;

  select * into v_order
  from public.orders
  where id = v_order_id or data ->> 'trxId' = v_order_id
  for update
  limit 1;
  if not found then
    raise exception 'Order % tidak ditemukan.', v_order_id;
  end if;

  if v_role = 'driver' then
    if coalesce(nullif(trim(coalesce(v_order.driver_id, '')), ''), nullif(trim(coalesce(v_order.data ->> 'driverId', v_order.data ->> 'driver_id', '')), ''), v_account_id) <> v_account_id then
      raise exception 'Order % bukan milik driver %.', v_order_id, v_account_id;
    end if;
    select balance, is_online, data into v_cur_balance, v_drv_online, v_drv_data
    from public.drivers where id = v_account_id for update;
    if not found then
      raise exception 'Akun driver % tidak ditemukan.', v_account_id;
    end if;
  else
    if coalesce(nullif(trim(coalesce(v_order.merchant_id, '')), ''), nullif(trim(coalesce(v_order.data ->> 'merchantId', v_order.data ->> 'merchant_id', '')), ''), v_account_id) <> v_account_id then
      raise exception 'Order % bukan milik merchant %.', v_order_id, v_account_id;
    end if;
    select balance, is_online, data into v_cur_balance, v_drv_online, v_drv_data
    from public.merchants where id = v_account_id for update;
    if not found then
      raise exception 'Akun merchant % tidak ditemukan.', v_account_id;
    end if;
  end if;

  v_cur_balance := greatest(0, case
    when coalesce(v_cur_balance, 0) > 0 then v_cur_balance
    when coalesce(v_drv_data ->> 'balance', '') ~ '^[0-9]+$' and (v_drv_data ->> 'balance')::bigint > 0
      then (v_drv_data ->> 'balance')::bigint
    else coalesce(v_cur_balance, 0)
  end);

  -- Idempotensi: jika order ini sudah dipotong fee pada siklus aktif sekarang, jangan potong dua kali
  if coalesce(v_order.data ->> v_deduct_key, '') ~ '^[0-9]+$'
     and (v_order.data ->> v_deduct_key)::bigint > 0 then
    return jsonb_build_object(
      'ok', true,
      'already_deducted', true,
      'new_balance', v_cur_balance,
      'deducted', 0
    );
  end if;

  v_new_balance := greatest(0, v_cur_balance - v_fee);
  perform set_config('app.allow_fee_deduct', '1', true);

  if v_role = 'driver' then
    v_drv_data := jsonb_set(coalesce(v_drv_data, '{}'::jsonb), '{balance}', to_jsonb(v_new_balance), true);
    v_drv_data := jsonb_set(v_drv_data, '{isBusy}', 'false'::jsonb, true);
    v_drv_data := jsonb_set(v_drv_data, '{activeOrderId}', 'null'::jsonb, true);
    v_drv_data := jsonb_set(v_drv_data, '{updatedAt}', to_jsonb(v_now_ms), true);
    if v_new_balance < 1500 then
      v_drv_data := jsonb_set(v_drv_data, '{isOnline}', 'false'::jsonb, true);
    end if;
    update public.drivers
    set balance = v_new_balance,
        is_online = case when v_new_balance < 1500 then false else v_drv_online end,
        data = v_drv_data,
        updated_at = now()
    where id = v_account_id;
  else
    v_drv_data := jsonb_set(coalesce(v_drv_data, '{}'::jsonb), '{balance}', to_jsonb(v_new_balance), true);
    v_drv_data := jsonb_set(v_drv_data, '{updatedAt}', to_jsonb(v_now_ms), true);
    if v_new_balance < 1500 then
      v_drv_data := jsonb_set(v_drv_data, '{isOnline}', 'false'::jsonb, true);
    end if;
    update public.merchants
    set balance = v_new_balance,
        is_online = case when v_new_balance < 1500 then false else v_drv_online end,
        data = v_drv_data,
        updated_at = now()
    where id = v_account_id;
  end if;

  perform set_config('app.allow_fee_deduct', '0', true);

  update public.orders
  set data = (jsonb_set(
        jsonb_set(
          coalesce(data, '{}'::jsonb),
          array[v_deduct_key],
          to_jsonb(v_now_ms),
          true
        ),
        array[v_amount_key],
        to_jsonb(v_fee),
        true
      ) - case when v_role = 'driver' then 'pendingDriverFeeDeduct' else 'pendingMerchantFeeDeduct' end),
      updated_at = now()
  where id = v_order.id;

  return jsonb_build_object(
    'ok', true,
    'already_deducted', false,
    'new_balance', v_new_balance,
    'deducted', v_fee
  );
end;
$$;

grant execute on function public.complete_order_deduct_fee(text, text, text, bigint) to anon, authenticated;

-- Trigger otomatis pemotongan saldo Driver & Merchant Rp 1.500 di sisi server
-- saat order berstatus completed (atau Food courier_delivering/arrived).
-- Idempoten: bekerja bersama RPC complete_order_deduct_fee dan TIDAK pernah memotong 2x.
create or replace function public.auto_deduct_order_fee_on_complete()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_old_data jsonb := case when tg_op = 'UPDATE' then coalesce(old.data, '{}'::jsonb) else '{}'::jsonb end;
  v_new_data jsonb := coalesce(new.data, '{}'::jsonb);
  v_status text := lower(trim(coalesce(new.status, v_new_data ->> 'status', '')));
  v_food_status text := lower(trim(coalesce(v_new_data ->> 'foodStatus', '')));
  v_service text := lower(trim(coalesce(new.service_type, v_new_data ->> 'serviceType', v_new_data ->> 'service', '')));
  v_drv_id text := nullif(trim(coalesce(new.driver_id, v_new_data ->> 'driverId', v_new_data ->> 'driver_id', '')), '');
  v_merch_id text := nullif(trim(coalesce(new.merchant_id, v_new_data ->> 'merchantId', v_new_data ->> 'merchant_id', '')), '');
  v_is_food boolean := (v_service like '%food%') or (lower(coalesce(v_new_data ->> 'isFoodOrder', 'false')) = 'true') or (v_merch_id is not null);
  v_handed_over boolean := (coalesce(v_new_data ->> 'merchantHandedOverAt', '') ~ '^[0-9]+$' and (v_new_data ->> 'merchantHandedOverAt')::bigint > 0);
  v_drv_done boolean := (
    (coalesce(v_old_data ->> 'driverFeeDeductedAt', '') ~ '^[0-9]+$' and (v_old_data ->> 'driverFeeDeductedAt')::bigint > 0)
    or (coalesce(v_new_data ->> 'driverFeeDeductedAt', '') ~ '^[0-9]+$' and (v_new_data ->> 'driverFeeDeductedAt')::bigint > 0)
  );
  v_merch_done boolean := (
    (coalesce(v_old_data ->> 'merchantFeeDeductedAt', '') ~ '^[0-9]+$' and (v_old_data ->> 'merchantFeeDeductedAt')::bigint > 0)
    or (coalesce(v_new_data ->> 'merchantFeeDeductedAt', '') ~ '^[0-9]+$' and (v_new_data ->> 'merchantFeeDeductedAt')::bigint > 0)
  );
  v_now_ms bigint := (extract(epoch from clock_timestamp()) * 1000)::bigint;
  v_drv public.drivers%rowtype;
  v_merch public.merchants%rowtype;
  v_cur_bal bigint := 0;
  v_next_bal bigint := 0;
  v_acc_data jsonb := '{}'::jsonb;
begin
  if v_status in ('completed', 'selesai') and not v_drv_done and v_drv_id is not null then
    select * into v_drv from public.drivers where id = v_drv_id for update;
    if found then
      v_cur_bal := greatest(0, case
        when coalesce(v_drv.balance, 0) > 0 then v_drv.balance
        when coalesce(v_drv.data ->> 'balance', '') ~ '^[0-9]+$' and (v_drv.data ->> 'balance')::bigint > 0
          then (v_drv.data ->> 'balance')::bigint
        else coalesce(v_drv.balance, 0)
      end);
      v_next_bal := greatest(0, v_cur_bal - 1500);
      v_acc_data := jsonb_set(coalesce(v_drv.data, '{}'::jsonb), '{balance}', to_jsonb(v_next_bal), true);
      v_acc_data := jsonb_set(v_acc_data, '{isBusy}', 'false'::jsonb, true);
      v_acc_data := jsonb_set(v_acc_data, '{activeOrderId}', 'null'::jsonb, true);
      v_acc_data := jsonb_set(v_acc_data, '{updatedAt}', to_jsonb(v_now_ms), true);
      if v_next_bal < 1500 then
        v_acc_data := jsonb_set(v_acc_data, '{isOnline}', 'false'::jsonb, true);
      end if;

      perform set_config('app.allow_fee_deduct', '1', true);
      update public.drivers
      set balance = v_next_bal,
          is_online = case when v_next_bal < 1500 then false else v_drv.is_online end,
          data = v_acc_data,
          updated_at = now()
      where id = v_drv_id;
      perform set_config('app.allow_fee_deduct', '0', true);

      v_new_data := jsonb_set(v_new_data, '{driverFeeDeductedAt}', to_jsonb(v_now_ms), true);
      v_new_data := jsonb_set(v_new_data, '{driverFeeDeducted}', to_jsonb(1500), true);
      v_new_data := v_new_data - 'pendingDriverFeeDeduct';
    end if;
  end if;

  if v_is_food
     and (v_status in ('completed', 'selesai') or v_food_status in ('courier_delivering', 'arrived', 'completed', 'selesai') or v_handed_over)
     and not v_merch_done
     and v_merch_id is not null then
    select * into v_merch from public.merchants where id = v_merch_id for update;
    if found then
      v_cur_bal := greatest(0, case
        when coalesce(v_merch.balance, 0) > 0 then v_merch.balance
        when coalesce(v_merch.data ->> 'balance', '') ~ '^[0-9]+$' and (v_merch.data ->> 'balance')::bigint > 0
          then (v_merch.data ->> 'balance')::bigint
        else coalesce(v_merch.balance, 0)
      end);
      v_next_bal := greatest(0, v_cur_bal - 1500);
      v_acc_data := jsonb_set(coalesce(v_merch.data, '{}'::jsonb), '{balance}', to_jsonb(v_next_bal), true);
      v_acc_data := jsonb_set(v_acc_data, '{updatedAt}', to_jsonb(v_now_ms), true);
      if v_next_bal < 1500 then
        v_acc_data := jsonb_set(v_acc_data, '{isOnline}', 'false'::jsonb, true);
      end if;

      perform set_config('app.allow_fee_deduct', '1', true);
      update public.merchants
      set balance = v_next_bal,
          is_online = case when v_next_bal < 1500 then false else v_merch.is_online end,
          data = v_acc_data,
          updated_at = now()
      where id = v_merch_id;
      perform set_config('app.allow_fee_deduct', '0', true);

      v_new_data := jsonb_set(v_new_data, '{merchantFeeDeductedAt}', to_jsonb(v_now_ms), true);
      v_new_data := jsonb_set(v_new_data, '{merchantFeeDeducted}', to_jsonb(1500), true);
      v_new_data := v_new_data - 'pendingMerchantFeeDeduct';
    end if;
  end if;

  if v_drv_done then
    v_new_data := v_new_data - 'pendingDriverFeeDeduct';
  end if;
  if v_merch_done then
    v_new_data := v_new_data - 'pendingMerchantFeeDeduct';
  end if;

  new.data := v_new_data;
  return new;
end;
$$;

drop trigger if exists trg_orders_z_auto_fee_deduct on public.orders;
create trigger trg_orders_z_auto_fee_deduct before insert or update on public.orders
for each row execute function public.auto_deduct_order_fee_on_complete();

-- RPC Rekonsiliasi Otomatis (untuk order dengan penanda pending / penyelesaian terbaru yang belum terpotong)
create or replace function public.reconcile_unpaid_order_fees(
  p_lookback_hours integer default 48
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  v_hours integer := greatest(1, least(168, coalesce(p_lookback_hours, 48)));
  v_row record;
  v_res jsonb;
  v_drv_cnt integer := 0;
  v_merch_cnt integer := 0;
begin
  for v_row in
    select
      o.id,
      lower(trim(coalesce(o.status, o.data ->> 'status', ''))) as st,
      lower(trim(coalesce(o.data ->> 'foodStatus', ''))) as fst,
      nullif(trim(coalesce(o.driver_id, o.data ->> 'driverId', o.data ->> 'driver_id', '')), '') as drv_id,
      nullif(trim(coalesce(o.merchant_id, o.data ->> 'merchantId', o.data ->> 'merchant_id', '')), '') as merch_id,
      (coalesce(o.data ->> 'driverFeeDeductedAt', '') ~ '^[0-9]+$' and (o.data ->> 'driverFeeDeductedAt')::bigint > 0) as drv_done,
      (coalesce(o.data ->> 'merchantFeeDeductedAt', '') ~ '^[0-9]+$' and (o.data ->> 'merchantFeeDeductedAt')::bigint > 0) as merch_done,
      (coalesce(o.data ->> 'pendingDriverFeeDeduct', '') ~ '^[0-9]+$' and (o.data ->> 'pendingDriverFeeDeduct')::bigint > 0) as has_pend_drv,
      (coalesce(o.data ->> 'pendingMerchantFeeDeduct', '') ~ '^[0-9]+$' and (o.data ->> 'pendingMerchantFeeDeduct')::bigint > 0) as has_pend_merch,
      (coalesce(o.data ->> 'feeSettlementV2At', '') ~ '^[0-9]+$' and (o.data ->> 'feeSettlementV2At')::bigint > 0) as has_v2
    from public.orders o
    where (
      o.updated_at >= now() - make_interval(hours => v_hours)
      or (coalesce(o.data ->> 'pendingDriverFeeDeduct', '') ~ '^[0-9]+$' and (o.data ->> 'pendingDriverFeeDeduct')::bigint > 0)
      or (coalesce(o.data ->> 'pendingMerchantFeeDeduct', '') ~ '^[0-9]+$' and (o.data ->> 'pendingMerchantFeeDeduct')::bigint > 0)
    )
    and (
      lower(trim(coalesce(o.status, o.data ->> 'status', ''))) in ('completed', 'selesai')
      or lower(trim(coalesce(o.data ->> 'foodStatus', ''))) in ('courier_delivering', 'arrived', 'completed', 'selesai')
    )
    limit 60
  loop
    if (v_row.has_pend_drv or v_row.has_v2 or v_row.st in ('completed', 'selesai'))
       and not v_row.drv_done
       and v_row.drv_id is not null then
      begin
        v_res := public.complete_order_deduct_fee('driver', v_row.drv_id, v_row.id, 1500);
        if coalesce((v_res ->> 'already_deducted')::boolean, false) = false then
          v_drv_cnt := v_drv_cnt + 1;
        end if;
      exception when others then
        null;
      end;
    end if;

    if (v_row.has_pend_merch or v_row.has_v2 or v_row.st in ('completed', 'selesai') or v_row.fst in ('courier_delivering', 'arrived', 'completed', 'selesai'))
       and not v_row.merch_done
       and v_row.merch_id is not null then
      begin
        v_res := public.complete_order_deduct_fee('merchant', v_row.merch_id, v_row.id, 1500);
        if coalesce((v_res ->> 'already_deducted')::boolean, false) = false then
          v_merch_cnt := v_merch_cnt + 1;
        end if;
      exception when others then
        null;
      end;
    end if;
  end loop;

  return jsonb_build_object(
    'ok', true,
    'driver_deducted', v_drv_cnt,
    'merchant_deducted', v_merch_cnt
  );
end;
$$;

grant execute on function public.reconcile_unpaid_order_fees(integer) to anon, authenticated;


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

create or replace function public.protect_call_signaling()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_same_session boolean := coalesce(old.data ->> 'callSessionId', '') <> ''
    and coalesce(new.data ->> 'callSessionId', old.data ->> 'callSessionId', '') = coalesce(old.data ->> 'callSessionId', '');
begin
  if v_same_session then
    if old.status = 'ended' and new.status in ('ringing', 'answered', 'connected') then
      new.status := 'ended';
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{status}', '"ended"'::jsonb, true);
    elsif old.status in ('answered', 'connected') and new.status = 'ringing' then
      new.status := old.status;
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{status}', to_jsonb(old.status), true);
    end if;

    if jsonb_typeof(old.data -> 'offer') = 'object' and (
      jsonb_typeof(new.data -> 'offer') <> 'object'
      or coalesce(nullif(new.data ->> 'offerUpdatedAt', '')::bigint, 0) < coalesce(nullif(old.data ->> 'offerUpdatedAt', '')::bigint, 0)
    ) then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{offer}', old.data -> 'offer', true);
      if old.data ? 'offerUpdatedAt' then
        new.data := jsonb_set(new.data, '{offerUpdatedAt}', old.data -> 'offerUpdatedAt', true);
      end if;
    end if;

    if jsonb_typeof(old.data -> 'answer') = 'object' and (
      jsonb_typeof(new.data -> 'answer') <> 'object'
      or coalesce(nullif(new.data ->> 'answerUpdatedAt', '')::bigint, 0) < coalesce(nullif(old.data ->> 'answerUpdatedAt', '')::bigint, 0)
    ) then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{answer}', old.data -> 'answer', true);
      if old.data ? 'answerUpdatedAt' then
        new.data := jsonb_set(new.data, '{answerUpdatedAt}', old.data -> 'answerUpdatedAt', true);
      end if;
    end if;

    if jsonb_typeof(old.data -> 'callerIceCandidates') = 'array'
       and jsonb_array_length(old.data -> 'callerIceCandidates') > coalesce(case when jsonb_typeof(new.data -> 'callerIceCandidates') = 'array' then jsonb_array_length(new.data -> 'callerIceCandidates') else 0 end, 0) then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{callerIceCandidates}', old.data -> 'callerIceCandidates', true);
    end if;

    if jsonb_typeof(old.data -> 'calleeIceCandidates') = 'array'
       and jsonb_array_length(old.data -> 'calleeIceCandidates') > coalesce(case when jsonb_typeof(new.data -> 'calleeIceCandidates') = 'array' then jsonb_array_length(new.data -> 'calleeIceCandidates') else 0 end, 0) then
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{calleeIceCandidates}', old.data -> 'calleeIceCandidates', true);
    end if;
  end if;
  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_calls_guard on public.calls;
create trigger trg_calls_guard before update on public.calls
for each row execute function public.protect_call_signaling();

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
  using (
    (
      lower(coalesce(data ->> 'isSuspended', 'false')) <> 'true'
      and lower(coalesce(data ->> 'deletedByAdmin', 'false')) <> 'true'
      and lower(coalesce(status, '')) <> 'deleted'
      and (
        lower(coalesce(status, '')) in ('active', 'approved')
        or lower(coalesce(data ->> 'activationStatus', '')) in ('approved', 'active')
        or lower(coalesce(data ->> 'isActivated', 'false')) = 'true'
      )
    )
    or public.is_admin()
    or auth_uid is null
    or public.is_owner_id(auth_uid, email)
  );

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
    (
      lower(coalesce(data ->> 'deletedByAdmin', 'false')) <> 'true'
      and lower(coalesce(status, '')) <> 'deleted'
      and (
        lower(coalesce(status, '')) = 'approved'
        or lower(coalesce(data ->> 'approvalStatus', '')) = 'approved'
      )
    )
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
-- 8. KEAMANAN STORAGE BUCKETS (gageh-public & gageh-private) — Anti-Rollback
-- ----------------------------------------------------------------------------
do $$
begin
  execute 'drop policy if exists "gageh_public_read" on storage.objects';
  execute $p$
    create policy "gageh_public_read" on storage.objects for select
      using (bucket_id = 'gageh-public')
  $p$;

  execute 'drop policy if exists "gageh_public_insert" on storage.objects';
  execute $p$
    create policy "gageh_public_insert" on storage.objects for insert to anon, authenticated
      with check (
        bucket_id = 'gageh-public'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('anon', 'pax')
        )
      )
  $p$;

  execute 'drop policy if exists "gageh_public_update" on storage.objects';
  execute $p$
    create policy "gageh_public_update" on storage.objects for update to anon, authenticated
      using (
        bucket_id = 'gageh-public'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('anon', 'pax')
        )
      )
      with check (
        bucket_id = 'gageh-public'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('anon', 'pax')
        )
      )
  $p$;

  execute 'drop policy if exists "gageh_public_delete" on storage.objects';
  execute $p$
    create policy "gageh_public_delete" on storage.objects for delete to authenticated
      using (
        bucket_id = 'gageh-public'
        and (public.is_admin() or (storage.foldername(name))[1] = auth.uid()::text)
      )
  $p$;

  execute 'drop policy if exists "gageh_private_select" on storage.objects';
  execute $p$
    create policy "gageh_private_select" on storage.objects for select to anon, authenticated
      using (
        bucket_id = 'gageh-private'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('pax', 'anon')
          or (storage.foldername(name))[2] in ('order_messages', 'orders', 'topups')
        )
      )
  $p$;

  execute 'drop policy if exists "gageh_private_insert" on storage.objects';
  execute $p$
    create policy "gageh_private_insert" on storage.objects for insert to authenticated
      with check (
        bucket_id = 'gageh-private'
        and (
          public.is_admin()
          or (storage.foldername(name))[1] = auth.uid()::text
          or (storage.foldername(name))[1] in ('pax', 'anon')
        )
      )
  $p$;

  execute 'drop policy if exists "gageh_private_pax_insert" on storage.objects';
  execute $p$
    create policy "gageh_private_pax_insert" on storage.objects for insert to anon
      with check (
        bucket_id = 'gageh-private'
        and (storage.foldername(name))[1] in ('pax', 'anon')
      )
  $p$;

  execute 'drop policy if exists "gageh_private_update" on storage.objects';
  execute $p$
    create policy "gageh_private_update" on storage.objects for update to anon, authenticated
      using (
        bucket_id = 'gageh-private'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('pax', 'anon')
        )
      )
      with check (
        bucket_id = 'gageh-private'
        and (
          public.is_admin()
          or (auth.uid() is not null and (storage.foldername(name))[1] = auth.uid()::text)
          or (storage.foldername(name))[1] in ('pax', 'anon')
        )
      )
  $p$;

  execute 'drop policy if exists "gageh_private_delete" on storage.objects';
  execute $p$
    create policy "gageh_private_delete" on storage.objects for delete to authenticated
      using (
        bucket_id = 'gageh-private'
        and (public.is_admin() or (storage.foldername(name))[1] = auth.uid()::text)
      )
  $p$;
exception when insufficient_privilege or others then
  raise notice 'Skip storage.objects policies (dapat diatur via menu Storage Policies): %', sqlerrm;
end;
$$;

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
    begin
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
    exception when insufficient_privilege or others then
      raise notice 'Skip realtime alter on %: %', tbl, sqlerrm;
    end;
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

-- Pastikan PostgREST langsung memuat ulang schema RPC & trigger terbaru
notify pgrst, 'reload schema';


