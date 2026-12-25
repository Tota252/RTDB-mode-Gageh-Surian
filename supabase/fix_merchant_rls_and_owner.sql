-- ============================================================================
-- Gageh Surian — Perbaikan RLS Akun Merchant & Menu Food
-- Mengatasi error:
--   1. "new row violates row-level security policy for table \"food_menus\""
--   2. Toggle ON/OFF gerai Merchant mental balik ke posisi ON (gagal update
--      tabel "merchants" karena RLS / sesi owner tidak cocok)
--
-- Aman dijalankan ulang (idempotent) di Supabase Dashboard -> SQL Editor -> Run.
-- Catatan: Untuk error upload foto bucket "gageh-public", jalankan juga
--          supabase/fix_merchant_menu_upload.sql bila belum pernah dijalankan.
-- ============================================================================

-- 1. Perbarui helper public.is_owner_id() agar selaras dengan trigger
--    protect_account_privileged_fields(): menerima provider='google',
--    array providers berisi 'google', atau email_verified='true' pada JWT
--    dengan pencocokan email lowercase yang ketat.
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

-- 2. Pastikan hak akses tabel dasar aktif (tetap dikendalikan RLS per baris)
grant select, insert, update on public.merchants to anon, authenticated;
grant select, insert, update, delete on public.food_menus to anon, authenticated;

-- 3. Pastikan RLS aktif pada kedua tabel
alter table public.merchants enable row level security;
alter table public.food_menus enable row level security;

-- 4. Tegaskan ulang policy tabel public.merchants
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

-- 5. Tegaskan ulang policy tabel public.food_menus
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
      where m.id = merchant_id
        and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  );

drop policy if exists food_menus_write on public.food_menus;
create policy food_menus_write on public.food_menus for all to anon, authenticated
  using (
    public.is_admin()
    or exists (
      select 1 from public.merchants m
      where m.id = merchant_id
        and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  )
  with check (
    public.is_admin()
    or exists (
      select 1 from public.merchants m
      where m.id = merchant_id
        and (m.auth_uid is null or public.is_owner_id(m.auth_uid, m.email))
    )
  );

-- 6. Reload schema cache PostgREST
notify pgrst, 'reload schema';

-- 7. Diagnostik (hanya baca) untuk mengecek merchant dengan auth_uid kosong /
--    email duplikat / auth_uid tidak cocok dengan auth.users.
select
  m.id,
  m.store_name,
  m.email,
  m.auth_uid,
  u.email as auth_user_email,
  m.status,
  m.is_online,
  (count(*) over (partition by lower(trim(coalesce(m.email, '')))) > 1) as duplicate_email,
  (m.auth_uid is not null and u.id is null) as orphan_auth_uid,
  (m.auth_uid is not null and u.id is not null and lower(trim(coalesce(m.email, ''))) <> lower(trim(coalesce(u.email, '')))) as email_mismatch,
  m.updated_at
from public.merchants m
left join auth.users u on u.id = m.auth_uid
order by m.updated_at desc nulls last;

-- Opsional (JANGAN dijalankan massal tanpa dicek):
-- Jika ada merchant tertentu yang orphan_auth_uid = true atau email_mismatch = true,
-- reset auth_uid hanya untuk ID merchant tersebut lalu minta merchant Logout & Login
-- ulang dengan Akun Google gerainya:
--   update public.merchants
--   set auth_uid = null, updated_at = now()
--   where id = 'GANTI_ID_MERCHANT';
