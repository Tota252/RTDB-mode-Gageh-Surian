-- ============================================================================
-- GAGEH SURIAN — PERBAIKAN KATALOG MERCHANT ONLINE & PENDAFTARAN MERCHANT
-- Aman dijalankan di Supabase SQL Editor (bebas storage.objects / tanpa rollback).
-- Jalankan seluruh skrip ini di Supabase Dashboard -> SQL Editor -> Run.
-- ============================================================================

-- 1. Lepaskan auth_uid dari baris merchant yang SUDAH dihapus Admin (bukan suspend)
--    agar akun Google tersebut dapat mendaftar ulang tanpa error merchants_auth_uid_key.
update public.merchants
set auth_uid = null,
    updated_at = now()
where auth_uid is not null
  and lower(coalesce(data ->> 'isSuspended', 'false')) <> 'true'
  and (
    lower(coalesce(status, '')) = 'deleted'
    or lower(coalesce(data ->> 'deletedByAdmin', 'false')) = 'true'
  );

-- 2. Ganti constraint UNIQUE penuh pada merchants.auth_uid menjadi PARTIAL UNIQUE INDEX
--    (tetap unik untuk akun aktif/pending/suspend, tetapi tidak mengunci baris yang sudah dihapus).
alter table public.merchants drop constraint if exists merchants_auth_uid_key;
drop index if exists public.merchants_auth_uid_active_uidx;
create unique index merchants_auth_uid_active_uidx
  on public.merchants (auth_uid)
  where auth_uid is not null
    and (
      lower(coalesce(data ->> 'isSuspended', 'false')) = 'true'
      or (
        lower(coalesce(status, '')) <> 'deleted'
        and lower(coalesce(data ->> 'deletedByAdmin', 'false')) <> 'true'
      )
    );

-- 3. Sinkronkan data lama merchant yang sudah disetujui agar status SQL = 'active'
update public.merchants
set status = 'active',
    data = jsonb_set(
      jsonb_set(coalesce(data, '{}'::jsonb), '{activationStatus}', '"approved"'::jsonb, true),
      '{isActivated}', 'true'::jsonb, true
    ),
    updated_at = now()
where lower(coalesce(data ->> 'isSuspended', 'false')) <> 'true'
  and lower(coalesce(data ->> 'deletedByAdmin', 'false')) <> 'true'
  and lower(coalesce(status, '')) <> 'deleted'
  and lower(coalesce(data ->> 'activationStatus', '')) <> 'rejected'
  and (
    lower(coalesce(data ->> 'activationStatus', '')) in ('approved', 'active')
    or lower(coalesce(data ->> 'isActivated', 'false')) = 'true'
    or lower(coalesce(status, '')) in ('active', 'approved')
  )
  and lower(coalesce(status, '')) <> 'active';

-- 4. Sinkronkan data lama food_menus agar kolom status selalu selaras dengan approvalStatus
update public.food_menus
set status = case
      when lower(coalesce(data ->> 'deletedByAdmin', 'false')) = 'true' then 'deleted'
      when lower(coalesce(data ->> 'approvalStatus', '')) = 'approved' then 'approved'
      when lower(coalesce(data ->> 'approvalStatus', '')) = 'rejected' then 'rejected'
      else coalesce(nullif(lower(trim(status)), ''), 'pending')
    end,
    updated_at = now()
where lower(coalesce(status, '')) is distinct from case
      when lower(coalesce(data ->> 'deletedByAdmin', 'false')) = 'true' then 'deleted'
      when lower(coalesce(data ->> 'approvalStatus', '')) = 'approved' then 'approved'
      when lower(coalesce(data ->> 'approvalStatus', '')) = 'rejected' then 'rejected'
      else coalesce(nullif(lower(trim(status)), ''), 'pending')
    end;

-- 5. Perbarui trigger protect_account_privileged_fields agar:
--    - Tetap melindungi saldo & mendukung app.allow_fee_deduct = '1'
--    - Menyelaraskan status = 'active' saat Admin menyetujui merchant/driver
--    - Melepas auth_uid otomatis saat Admin menghapus permanen merchant (bukan suspend)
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
    -- Admin / service role / RPC server: jaga konsistensi kolom status & JSONB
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

-- 6. Perbarui trigger protect_food_menu_status agar Admin approvalStatus selalu menyelaraskan kolom status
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

-- 7. Perbarui policy baca publik merchants & food_menus agar membaca status SQL MAUPUN JSONB yang sudah disetujui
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

notify pgrst, 'reload schema';
