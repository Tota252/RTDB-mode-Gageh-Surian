-- ============================================================================
-- Gageh Surian — Wajib Login Google, Nama & WhatsApp Aktif Penumpang (v3.2.0)
-- Menutup celah bypass di sisi server Supabase sehingga BAIK aplikasi terbaru
-- MAUPUN aplikasi lama yang BELUM update tidak bisa daftar/login/memesan tanpa
-- Akun Google terverifikasi, Nama lengkap (>= 2 karakter), dan WhatsApp aktif
-- (8-16 digit).
--
-- Aman dijalankan ulang (idempotent) di Supabase Dashboard -> SQL Editor -> Run.
-- ============================================================================

-- 1. Helper: Cek user sedang login dengan Akun Google / email terverifikasi
create or replace function public.is_verified_google_user()
returns boolean
language sql
stable
as $$
  select auth.uid() is not null
    and lower(trim(coalesce(auth.jwt() ->> 'email', ''))) ~ '^[^[:space:]@]+@[^[:space:]@]+\.[^[:space:]@]+$'
    and (
      lower(coalesce((auth.jwt() -> 'app_metadata' ->> 'provider'), '')) = 'google'
      or coalesce((auth.jwt() -> 'app_metadata' -> 'providers'), '[]'::jsonb) ? 'google'
      or lower(coalesce((auth.jwt() -> 'user_metadata' ->> 'email_verified'), 'false')) = 'true'
    );
$$;

-- 2. Helper: Cek kelengkapan profil Penumpang (Google auth_uid + email + nama + WA aktif)
create or replace function public.is_passenger_profile_complete(
  p_email text,
  p_name text,
  p_phone text,
  p_data jsonb,
  p_auth_uid uuid
)
returns boolean
language sql
immutable
as $$
  select p_auth_uid is not null
    and lower(trim(coalesce(p_email, ''))) ~ '^[^[:space:]@]+@[^[:space:]@]+\.[^[:space:]@]+$'
    and length(trim(coalesce(nullif(p_name, ''), p_data ->> 'name', ''))) >= 2
    and lower(trim(coalesce(nullif(p_name, ''), p_data ->> 'name', ''))) not in ('penumpang', 'pengguna', 'user', '-')
    and length(
      regexp_replace(
        coalesce(
          nullif(trim(p_phone), ''),
          nullif(trim(p_data ->> 'wa'), ''),
          nullif(trim(p_data ->> 'phone'), ''),
          nullif(trim(p_data ->> 'no_hp'), ''),
          ''
        ),
        '\D',
        '',
        'g'
      )
    ) between 8 and 16;
$$;

-- 3. Perketat trigger tabel public.passengers (tolak INSERT/UPDATE tanpa Google/Nama/WA)
create or replace function public.protect_passenger_privileged_fields()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_jwt_email text := lower(trim(coalesce(auth.jwt() ->> 'email', '')));
  v_eff_name text;
  v_eff_phone text;
  v_wa_digits text;
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if not public.is_verified_google_user() then
      raise exception 'Penumpang wajib login menggunakan Akun Google yang terverifikasi. Silakan perbarui aplikasi.'
        using errcode = '42501';
    end if;

    if tg_op = 'INSERT' then
      new.auth_uid := auth.uid();
      new.email := v_jwt_email;
      new.status := 'active';
      new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{email}', to_jsonb(v_jwt_email), true);
      new.data := jsonb_set(new.data, '{authUid}', to_jsonb(auth.uid()::text), true);
    elsif tg_op = 'UPDATE' then
      new.status := old.status;
      if old.auth_uid is not null then
        if old.auth_uid <> auth.uid() then
          raise exception 'Tidak diizinkan mengubah akun Penumpang milik pengguna lain.'
            using errcode = '42501';
        end if;
        new.auth_uid := old.auth_uid;
        new.email := old.email;
      else
        if coalesce(trim(old.email), '') <> '' and lower(trim(old.email)) <> v_jwt_email then
          raise exception 'Email Akun Google tidak cocok dengan akun Penumpang ini.'
            using errcode = '42501';
        end if;
        new.auth_uid := auth.uid();
        new.email := v_jwt_email;
        new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{email}', to_jsonb(v_jwt_email), true);
        new.data := jsonb_set(new.data, '{authUid}', to_jsonb(auth.uid()::text), true);
      end if;
    end if;

    v_eff_name := trim(coalesce(nullif(new.name, ''), new.data ->> 'name', ''));
    v_eff_phone := coalesce(
      nullif(trim(new.phone), ''),
      nullif(trim(new.data ->> 'wa'), ''),
      nullif(trim(new.data ->> 'phone'), ''),
      nullif(trim(new.data ->> 'no_hp'), ''),
      ''
    );
    v_wa_digits := regexp_replace(v_eff_phone, '\D', '', 'g');

    if not public.is_passenger_profile_complete(new.email, v_eff_name, v_eff_phone, new.data, new.auth_uid) then
      raise exception 'Data Penumpang belum lengkap. Wajib login Akun Google serta mengisi Nama lengkap dan Nomor WhatsApp aktif (8-16 digit).'
        using errcode = '23514';
    end if;

    new.name := v_eff_name;
    new.phone := v_wa_digits;
    new.data := jsonb_set(coalesce(new.data, '{}'::jsonb), '{name}', to_jsonb(v_eff_name), true);
    new.data := jsonb_set(new.data, '{wa}', to_jsonb(v_eff_phone), true);
    new.data := jsonb_set(new.data, '{phone}', to_jsonb(v_eff_phone), true);
  end if;

  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists trg_passengers_guard on public.passengers;
create trigger trg_passengers_guard before insert or update on public.passengers
for each row execute function public.protect_passenger_privileged_fields();

-- 4. Perketat RLS tabel public.passengers (tutup akses tulis anon)
drop policy if exists passengers_insert on public.passengers;
create policy passengers_insert on public.passengers for insert to authenticated
  with check (public.is_admin() or (public.is_verified_google_user() and auth_uid = auth.uid()));

drop policy if exists passengers_update on public.passengers;
create policy passengers_update on public.passengers for update to authenticated
  using (public.is_admin() or public.is_owner_id(auth_uid, email) or (auth_uid is null and public.is_verified_google_user() and (coalesce(trim(email), '') = '' or lower(trim(email)) = lower(trim(coalesce(auth.jwt() ->> 'email', ''))))))
  with check (public.is_admin() or public.is_owner_id(auth_uid, email));

-- 5. Blokir pembuatan ORDER baru dari aplikasi lama / Penumpang yang belum lengkap datanya
create or replace function public.require_complete_passenger_on_order_insert()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
declare
  v_pax_id text := coalesce(nullif(trim(new.passenger_id), ''), nullif(trim(new.data ->> 'paxId'), ''), '');
  v_pax public.passengers%rowtype;
begin
  if coalesce(auth.role(), '') in ('anon', 'authenticated') and not public.is_admin() then
    if not public.is_verified_google_user() then
      raise exception 'Silakan perbarui aplikasi ke versi terbaru dan login menggunakan Akun Google untuk memesan.'
        using errcode = '42501';
    end if;

    if v_pax_id = '' then
      raise exception 'Akun Penumpang tidak valid. Wajib login Akun Google terlebih dahulu.'
        using errcode = '23514';
    end if;

    select * into v_pax
    from public.passengers
    where id = v_pax_id
    limit 1;

    if not found then
      raise exception 'Akun Penumpang belum terdaftar. Silakan perbarui aplikasi dan login dengan Akun Google.'
        using errcode = '23514';
    end if;

    if v_pax.auth_uid is null or v_pax.auth_uid <> auth.uid() then
      raise exception 'Sesi Akun Google tidak cocok dengan akun Penumpang ini. Silakan login ulang.'
        using errcode = '42501';
    end if;

    if not public.is_passenger_profile_complete(v_pax.email, v_pax.name, v_pax.phone, v_pax.data, v_pax.auth_uid) then
      raise exception 'Data akun Penumpang belum lengkap (Google, Nama, dan Nomor WhatsApp aktif wajib diisi).'
        using errcode = '23514';
    end if;
  end if;

  return new;
end;
$$;

drop trigger if exists trg_orders_a_require_complete_passenger on public.orders;
create trigger trg_orders_a_require_complete_passenger before insert on public.orders
for each row execute function public.require_complete_passenger_on_order_insert();

drop policy if exists orders_insert on public.orders;
create policy orders_insert on public.orders for insert to authenticated
  with check (public.is_admin() or public.is_verified_google_user());

grant select on table public.passengers to anon;
grant select, insert, update, delete on table public.passengers to authenticated;
grant select on table public.orders to anon;
grant select, insert, update, delete on table public.orders to authenticated;

notify pgrst, 'reload schema';
