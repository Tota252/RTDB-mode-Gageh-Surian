-- ============================================================================
-- Gageh Surian — Fix Aksi Admin Kontrol (v3.1.5)
-- Mencakup:
--   1. Notifikasi Realtime (status_notifications)
--   2. Broadcast Media (broadcasts + bucket storage gageh-public)
--   3. Suspend Akun Driver, Penumpang & Merchant (RLS & Realtime)
--   4. Permintaan Upload Ulang Foto Formal Driver (kolom photo_url & RLS)
--
-- Aman dijalankan berulang (idempotent) dan anti-rollback di SQL Editor.
-- ============================================================================

-- 1. Pastikan admin Google aktif & public.is_admin() mengenali Google OAuth
insert into public.admin_users (email)
values ('totarahman2204@gmail.com')
on conflict (email) do nothing;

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

-- 2. Kebijakan RLS status_notifications (kirim realtime admin + tandai terkirim)
alter table public.status_notifications enable row level security;

drop policy if exists status_notif_select on public.status_notifications;
create policy status_notif_select on public.status_notifications
  for select to anon, authenticated
  using (true);

drop policy if exists status_notif_mark_read on public.status_notifications;
create policy status_notif_mark_read on public.status_notifications
  for update to anon, authenticated
  using (true) with check (true);

drop policy if exists status_notif_write on public.status_notifications;
create policy status_notif_write on public.status_notifications
  for insert to authenticated
  with check (public.is_admin());

drop policy if exists status_notif_delete on public.status_notifications;
create policy status_notif_delete on public.status_notifications
  for delete to authenticated
  using (public.is_admin());

-- 3. Kebijakan RLS broadcasts (baca publik, kelola penuh hanya admin)
alter table public.broadcasts enable row level security;

drop policy if exists broadcasts_read on public.broadcasts;
create policy broadcasts_read on public.broadcasts
  for select to anon, authenticated
  using (true);

drop policy if exists broadcasts_write on public.broadcasts;
create policy broadcasts_write on public.broadcasts
  for all to authenticated
  using (public.is_admin()) with check (public.is_admin());

-- 4. Pastikan Admin bisa baca & ubah drivers, passengers, merchants (termasuk suspend & hapus foto formal)
do $$
declare
  tbl text;
begin
  foreach tbl in array array['drivers', 'passengers', 'merchants'] loop
    execute format('grant select, insert, update, delete on table public.%I to authenticated', tbl);
    execute format('grant select on table public.%I to anon', tbl);
    execute format('drop policy if exists %I_admin_all on public.%I', tbl, tbl);
    execute format(
      'create policy %I_admin_all on public.%I for all to authenticated using (public.is_admin()) with check (public.is_admin())',
      tbl, tbl
    );
  end loop;
exception when others then
  raise notice 'Lewati penyesuaian policy akun: %', sqlerrm;
end $$;

grant select, insert, update, delete on table public.status_notifications to authenticated;
grant select, update on table public.status_notifications to anon;
grant select, insert, update, delete on table public.broadcasts to authenticated;
grant select on table public.broadcasts to anon;

-- 5. Pastikan publikasi Supabase Realtime & REPLICA IDENTITY FULL aktif
do $$
declare
  tbl text;
begin
  foreach tbl in array array['drivers', 'passengers', 'merchants', 'status_notifications', 'broadcasts'] loop
    begin
      execute format('alter table public.%I replica identity full', tbl);
    exception when others then
      raise notice 'Lewati replica identity %: %', tbl, sqlerrm;
    end;
    begin
      execute format('alter publication supabase_realtime add table public.%I', tbl);
    exception when duplicate_object then
      null;
    when others then
      raise notice 'Lewati publikasi realtime %: %', tbl, sqlerrm;
    end;
  end loop;
end $$;

-- 6. Pastikan bucket storage gageh-public tersedia & policy upload/hapus aman (anti-rollback)
do $$
begin
  insert into storage.buckets (id, name, public)
  values ('gageh-public', 'gageh-public', true)
  on conflict (id) do update set public = true;
exception when insufficient_privilege then
  raise notice 'Lewati pembuatan bucket gageh-public (atur lewat Dashboard -> Storage jika belum ada).';
when others then
  raise notice 'Lewati bucket gageh-public: %', sqlerrm;
end $$;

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
exception when insufficient_privilege then
  raise notice 'Lewati policy storage.objects gageh-public (izin pemilik tabel diperlukan, atur manual bila perlu).';
when others then
  raise notice 'Lewati policy storage.objects: %', sqlerrm;
end $$;

notify pgrst, 'reload schema';
