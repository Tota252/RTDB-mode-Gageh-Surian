-- ============================================================================
-- GAGEH SURIAN — FIX BUKTI TRANSFER (PRIVATE STORAGE & PATH NORMALISASI)
-- Aman dijalankan ulang (idempoten) & bebas rollback pada storage.objects.
-- Jalankan di Supabase Dashboard -> SQL Editor -> Run.
-- ============================================================================

-- 1. Bersihkan URL /storage/v1/object/(sign|public|authenticated)/gageh-private/<path>
--    menjadi path objek bersih <path> di kolom SQL & JSONB data.
--    (URL bertanda tangan sementara bisa kedaluwarsa dan tidak boleh disimpan permanen.)

-- 1a. public.topups
update public.topups
set proof_path = nullif(
  btrim(
    regexp_replace(
      split_part(proof_path, '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where proof_path is not null
  and (
    proof_path ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
    or proof_path ~* '^(sb-private://|gageh-private/)'
    or proof_path like '%?%'
  );

update public.topups
set proof_path = coalesce(
  nullif(
    btrim(
      regexp_replace(
        split_part(
          coalesce(nullif(data->>'proofImage', ''), nullif(data->>'proofUrl', ''), nullif(data->>'buktiTransfer', ''), nullif(data->>'transferProof', ''), ''),
          '?',
          1
        ),
        '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
        '',
        'i'
      )
    ),
    ''
  ),
  proof_path
)
where (proof_path is null or btrim(proof_path) = '')
  and coalesce(nullif(data->>'proofImage', ''), nullif(data->>'proofUrl', ''), nullif(data->>'buktiTransfer', ''), nullif(data->>'transferProof', ''), '') <> ''
  and coalesce(nullif(data->>'proofImage', ''), nullif(data->>'proofUrl', ''), nullif(data->>'buktiTransfer', ''), nullif(data->>'transferProof', ''), '') !~* '^data:image/'
  and (
    coalesce(nullif(data->>'proofImage', ''), nullif(data->>'proofUrl', ''), nullif(data->>'buktiTransfer', ''), nullif(data->>'transferProof', ''), '') !~* '^https?://'
    or coalesce(nullif(data->>'proofImage', ''), nullif(data->>'proofUrl', ''), nullif(data->>'buktiTransfer', ''), nullif(data->>'transferProof', ''), '') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

update public.topups
set data = jsonb_set(
  coalesce(data, '{}'::jsonb),
  '{proofImage}',
  to_jsonb(proof_path),
  true
)
where proof_path is not null
  and btrim(proof_path) <> ''
  and (
    coalesce(data->>'proofImage', '') = ''
    or (data->>'proofImage') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

update public.topups
set data = jsonb_set(
  coalesce(data, '{}'::jsonb),
  '{proofUrl}',
  to_jsonb(proof_path),
  true
)
where proof_path is not null
  and btrim(proof_path) <> ''
  and (
    (data->>'proofUrl') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

-- 1b. public.orders
update public.orders
set buyer_payment_proof_path = nullif(
  btrim(
    regexp_replace(
      split_part(buyer_payment_proof_path, '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where buyer_payment_proof_path is not null
  and (
    buyer_payment_proof_path ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
    or buyer_payment_proof_path ~* '^(sb-private://|gageh-private/)'
    or buyer_payment_proof_path like '%?%'
  );

update public.orders
set admin_to_merchant_proof_path = nullif(
  btrim(
    regexp_replace(
      split_part(admin_to_merchant_proof_path, '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where admin_to_merchant_proof_path is not null
  and (
    admin_to_merchant_proof_path ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
    or admin_to_merchant_proof_path ~* '^(sb-private://|gageh-private/)'
    or admin_to_merchant_proof_path like '%?%'
  );

update public.orders
set buyer_payment_proof_path = nullif(
  btrim(
    regexp_replace(
      split_part(data->>'buyerPaymentProofUrl', '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where (buyer_payment_proof_path is null or btrim(buyer_payment_proof_path) = '')
  and coalesce(data->>'buyerPaymentProofUrl', '') <> ''
  and (data->>'buyerPaymentProofUrl') !~* '^data:image/'
  and (
    (data->>'buyerPaymentProofUrl') !~* '^https?://'
    or (data->>'buyerPaymentProofUrl') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

update public.orders
set admin_to_merchant_proof_path = nullif(
  btrim(
    regexp_replace(
      split_part(coalesce(nullif(data->>'adminToMerchantProofUrl', ''), nullif(data->>'forwardedPaymentProofUrl', '')), '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where (admin_to_merchant_proof_path is null or btrim(admin_to_merchant_proof_path) = '')
  and coalesce(nullif(data->>'adminToMerchantProofUrl', ''), nullif(data->>'forwardedPaymentProofUrl', ''), '') <> ''
  and coalesce(nullif(data->>'adminToMerchantProofUrl', ''), nullif(data->>'forwardedPaymentProofUrl', ''), '') !~* '^data:image/'
  and (
    coalesce(nullif(data->>'adminToMerchantProofUrl', ''), nullif(data->>'forwardedPaymentProofUrl', ''), '') !~* '^https?://'
    or coalesce(nullif(data->>'adminToMerchantProofUrl', ''), nullif(data->>'forwardedPaymentProofUrl', ''), '') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

update public.orders
set data = jsonb_set(coalesce(data, '{}'::jsonb), '{buyerPaymentProofUrl}', to_jsonb(buyer_payment_proof_path), true)
where buyer_payment_proof_path is not null
  and btrim(buyer_payment_proof_path) <> ''
  and (
    coalesce(data->>'buyerPaymentProofUrl', '') = ''
    or (data->>'buyerPaymentProofUrl') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

update public.orders
set data = jsonb_set(
  jsonb_set(coalesce(data, '{}'::jsonb), '{adminToMerchantProofUrl}', to_jsonb(admin_to_merchant_proof_path), true),
  '{forwardedPaymentProofUrl}',
  to_jsonb(admin_to_merchant_proof_path),
  true
)
where admin_to_merchant_proof_path is not null
  and btrim(admin_to_merchant_proof_path) <> ''
  and (
    coalesce(data->>'adminToMerchantProofUrl', '') = ''
    or coalesce(data->>'forwardedPaymentProofUrl', '') = ''
    or (data->>'adminToMerchantProofUrl') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
    or (data->>'forwardedPaymentProofUrl') ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
  );

-- 1c. public.order_messages
update public.order_messages
set image_path = nullif(
  btrim(
    regexp_replace(
      split_part(image_path, '?', 1),
      '^.*(/storage/v1/object/(sign|public|authenticated)/gageh-private/|sb-private://|gageh-private/)',
      '',
      'i'
    )
  ),
  ''
)
where image_path is not null
  and (
    image_path ~* '/storage/v1/object/(sign|public|authenticated)/gageh-private/'
    or image_path ~* '^(sb-private://|gageh-private/)'
    or image_path like '%?%'
  );

-- 2. Pastikan bucket gageh-public & gageh-private tersedia
do $$
begin
  insert into storage.buckets (id, name, public)
  values ('gageh-public', 'gageh-public', true)
  on conflict (id) do update set public = true;

  insert into storage.buckets (id, name, public)
  values ('gageh-private', 'gageh-private', false)
  on conflict (id) do update set public = false;
exception when insufficient_privilege or others then
  raise notice 'Skip storage.buckets (cek lewat menu Storage di Dashboard): %', sqlerrm;
end;
$$;

-- 3. Perbarui kebijakan storage.objects untuk gageh-private
--    (mengizinkan folder 'pax', 'anon', dan subfolder 'topups', 'orders', 'order_messages')
do $$
begin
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
  $p$;
exception when insufficient_privilege or others then
  raise notice 'Skip storage.objects policies (dapat diatur via menu Storage Policies): %', sqlerrm;
end;
$$;

notify pgrst, 'reload schema';
