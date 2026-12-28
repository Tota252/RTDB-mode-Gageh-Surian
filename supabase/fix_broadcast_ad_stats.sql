-- =====================================================================
-- Statistik Tayangan & Klik Iklan Broadcast (Gageh Surian)
-- Aman & idempotent: jalankan sekali di SQL Editor Supabase.
-- Fitur:
--   1. Tabel public.broadcast_ad_stats menyimpan views & clicks per iklan.
--   2. RPC public.increment_ad_metric(p_broadcast_id, p_kind) agar HP
--      pengguna (anon/authenticated) bisa menambah hitungan view/click
--      secara aman hanya untuk broadcast iklan yang sedang aktif.
--   3. RPC public.reset_ad_metrics(p_broadcast_id) khusus admin.
--   4. Trigger otomatis: saat iklan dinonaktifkan atau dihapus dari
--      public.broadcasts, statistik views & clicks langsung direset ke 0.
-- =====================================================================

create table if not exists public.broadcast_ad_stats (
  broadcast_id text primary key,
  views bigint not null default 0 check (views >= 0),
  clicks bigint not null default 0 check (clicks >= 0),
  updated_at timestamptz not null default now()
);

alter table public.broadcast_ad_stats enable row level security;

drop policy if exists broadcast_ad_stats_admin_select on public.broadcast_ad_stats;
create policy broadcast_ad_stats_admin_select on public.broadcast_ad_stats
  for select to authenticated
  using (public.is_admin());

drop policy if exists broadcast_ad_stats_admin_write on public.broadcast_ad_stats;
create policy broadcast_ad_stats_admin_write on public.broadcast_ad_stats
  for all to authenticated
  using (public.is_admin())
  with check (public.is_admin());

grant select, insert, update, delete on public.broadcast_ad_stats to authenticated;

-- ---------------------------------------------------------------------
-- RPC: tambah jumlah tampilan ('view') atau klik ('click') iklan aktif
-- ---------------------------------------------------------------------
create or replace function public.increment_ad_metric(
  p_broadcast_id text,
  p_kind text
)
returns boolean
language plpgsql
security definer
set search_path = public
as $$
declare
  v_id text := trim(coalesce(p_broadcast_id, ''));
  v_kind text := lower(trim(coalesce(p_kind, '')));
  v_is_valid_ad boolean := false;
begin
  if v_id = '' or v_kind not in ('view', 'click') then
    return false;
  end if;

  select true
    into v_is_valid_ad
  from public.broadcasts b
  where b.id = v_id
    and coalesce(lower(b.data->>'active'), 'true') <> 'false'
    and coalesce(lower(b.data->>'isActive'), 'true') <> 'false'
    and coalesce(lower(b.data->>'status'), 'active') not in ('inactive', 'deleted', 'off')
    and (
      coalesce(lower(b.data->>'isAd'), 'false') = 'true'
      or lower(coalesce(b.data->>'mediaType', '')) = 'ad'
      or lower(coalesce(b.data->>'broadcastType', '')) = 'ad'
    )
  limit 1;

  if not coalesce(v_is_valid_ad, false) then
    return false;
  end if;

  insert into public.broadcast_ad_stats (broadcast_id, views, clicks, updated_at)
  values (
    v_id,
    case when v_kind = 'view' then 1 else 0 end,
    case when v_kind = 'click' then 1 else 0 end,
    now()
  )
  on conflict (broadcast_id) do update
  set
    views = public.broadcast_ad_stats.views + case when v_kind = 'view' then 1 else 0 end,
    clicks = public.broadcast_ad_stats.clicks + case when v_kind = 'click' then 1 else 0 end,
    updated_at = now();

  return true;
end;
$$;

grant execute on function public.increment_ad_metric(text, text) to anon, authenticated;

-- ---------------------------------------------------------------------
-- RPC: reset manual jumlah tampilan & klik iklan ke 0 (khusus admin)
-- ---------------------------------------------------------------------
create or replace function public.reset_ad_metrics(p_broadcast_id text)
returns boolean
language plpgsql
security definer
set search_path = public
as $$
declare
  v_id text := trim(coalesce(p_broadcast_id, ''));
begin
  if not public.is_admin() then
    raise exception 'Hanya admin yang dapat mereset statistik iklan';
  end if;
  if v_id = '' then
    return false;
  end if;

  insert into public.broadcast_ad_stats (broadcast_id, views, clicks, updated_at)
  values (v_id, 0, 0, now())
  on conflict (broadcast_id) do update
  set
    views = 0,
    clicks = 0,
    updated_at = now();

  return true;
end;
$$;

grant execute on function public.reset_ad_metrics(text) to authenticated;

-- ---------------------------------------------------------------------
-- Trigger otomatis: reset/hapus statistik saat iklan nonaktif/dihapus
-- ---------------------------------------------------------------------
create or replace function public.trg_fn_broadcasts_reset_ad_stats()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
begin
  if tg_op = 'DELETE' then
    delete from public.broadcast_ad_stats where broadcast_id = old.id;
    return old;
  end if;

  if tg_op = 'UPDATE' then
    if coalesce(lower(new.data->>'active'), 'true') = 'false'
       or coalesce(lower(new.data->>'isActive'), 'true') = 'false'
       or coalesce(lower(new.data->>'status'), 'active') in ('inactive', 'deleted', 'off')
       or coalesce(lower(new.data->>'deletedByAdmin'), 'false') = 'true' then
      delete from public.broadcast_ad_stats where broadcast_id = new.id;
    end if;
    return new;
  end if;

  return new;
end;
$$;

drop trigger if exists trg_broadcasts_reset_ad_stats on public.broadcasts;
create trigger trg_broadcasts_reset_ad_stats
  after update or delete on public.broadcasts
  for each row
  execute function public.trg_fn_broadcasts_reset_ad_stats();
