-- ============================================================================
-- GAGEH SURIAN — Perbaikan Login Google Admin Kontrol
-- Jalankan di Supabase Dashboard -> SQL Editor -> Run (aman dijalankan ulang)
-- ============================================================================

insert into public.admin_users (email, display_name)
values ('totarahman2204@gmail.com', 'Tota Rahman')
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

grant usage on schema public to anon, authenticated;
grant select on public.admin_users to anon, authenticated;
grant execute on function public.is_admin() to anon, authenticated;

notify pgrst, 'reload schema';
