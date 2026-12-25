-- ============================================================================
-- Gageh Surian — Perbaikan Upload Foto Menu Merchant (Storage RLS gageh-public)
-- Mengatasi error:
--   "Upload foto gagal [HTTP 400] (gageh-public/<uid>/food_menus/...):
--    new row violates row-level security policy"
--
-- Aman dijalankan ulang (idempotent) di Supabase Dashboard -> SQL Editor -> Run.
-- ============================================================================

-- 1. Pastikan bucket gageh-public ada & bersifat public
do $$
begin
  insert into storage.buckets (id, name, public)
  values ('gageh-public', 'gageh-public', true)
  on conflict (id) do update set public = true;
exception when insufficient_privilege then
  raise warning 'Tidak cukup izin untuk mengubah storage.buckets. Pastikan bucket "gageh-public" ada dan Public = ON di Supabase Dashboard -> Storage.';
when others then
  raise warning 'Cek bucket gageh-public: %', sqlerrm;
end $$;

-- 2. Pastikan seluruh policy gageh-public (SELECT, INSERT, UPDATE + WITH CHECK, DELETE) aktif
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
        and (
          public.is_admin()
          or (storage.foldername(name))[1] = auth.uid()::text
        )
      )
  $p$;
exception when insufficient_privilege then
  raise warning 'SQL Editor tidak memiliki izin pemilik pada storage.objects. Silakan buat policy secara manual di Supabase Dashboard -> Storage -> Policies untuk bucket "gageh-public" (SELECT, INSERT, UPDATE untuk role anon & authenticated).';
when others then
  raise warning 'Gagal memperbarui policy storage.objects: %', sqlerrm;
end $$;

-- 3. Reload schema cache PostgREST
notify pgrst, 'reload schema';

-- 4. Tampilkan policy aktif pada storage.objects untuk verifikasi cepat
select
  policyname,
  cmd,
  roles,
  qual,
  with_check
from pg_policies
where schemaname = 'storage'
  and tablename = 'objects'
  and policyname like 'gageh_public%'
order by policyname;
