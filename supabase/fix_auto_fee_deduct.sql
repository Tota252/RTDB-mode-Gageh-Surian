-- ============================================================================
-- GAGEH SURIAN — SKRIP KHUSUS PERBAIKAN PEMOTONGAN SALDO OTOMATIS RP 1.500
-- Aman dijalankan di Supabase SQL Editor (bebas storage.objects / tanpa rollback).
-- Jalankan seluruh skrip ini di Supabase Dashboard -> SQL Editor -> Run.
-- ============================================================================

-- 1. Guard akun Driver & Merchant (menjaga saldo tidak bisa diubah langsung dari client,
--    namun tetap mengizinkan Admin Kontrol & fungsi server `app.allow_fee_deduct = '1'`)
create or replace function public.protect_account_privileged_fields()
returns trigger
language plpgsql
security definer
set search_path = public
as $$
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

-- 2. RPC Admin mengubah saldo secara aman (atomic adjust)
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

-- 3. RPC Pemotongan Biaya Layanan Otomatis (Rp 1.500) Idempoten & Atomik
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

-- 4. Trigger otomatis pemotongan saldo Driver & Merchant langsung di tabel public.orders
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

-- 5. RPC Rekonsiliasi Order Tertunda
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

grant execute on function public.admin_adjust_balance(text, text, bigint) to authenticated;
grant execute on function public.complete_order_deduct_fee(text, text, text, bigint) to anon, authenticated;
grant execute on function public.reconcile_unpaid_order_fees(integer) to anon, authenticated;

-- Reload schema cache PostgREST agar RPC langsung aktif
notify pgrst, 'reload schema';
