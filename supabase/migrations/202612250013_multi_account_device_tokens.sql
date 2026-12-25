-- Multi-account (2026-12-25): one device/FCM token must serve every
-- signed-in account on that device. The old UNIQUE(token) plus
-- claim_device_token reassigned the token to whichever account
-- registered last, so adding a second account silently stole the
-- first account's push. Now one row per (user, token); claiming
-- only ever touches the caller's own row.
alter table public.device_tokens
  drop constraint if exists device_tokens_token_key;
create unique index if not exists device_tokens_user_token_key
  on public.device_tokens (user_id, token);

create or replace function public.claim_device_token(
  p_token text, p_package text, p_device_key_hash text)
returns boolean
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if auth.uid() is null or p_token is null or length(p_token) < 20 then
    return false;
  end if;
  insert into public.device_tokens(user_id, token, platform, package_name,
      device_key_hash)
  values (auth.uid(), p_token, 'android', p_package, p_device_key_hash)
  on conflict (user_id, token) do update
    set package_name = excluded.package_name,
        device_key_hash = excluded.device_key_hash,
        updated_at = now();
  return true;
end
$function$;

create or replace function public.claim_device_token(
  p_token text, p_package text)
returns boolean
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if auth.uid() is null or p_token is null or length(p_token) < 20 then
    return false;
  end if;
  insert into public.device_tokens(user_id, token, platform, package_name)
  values (auth.uid(), p_token, 'android', p_package)
  on conflict (user_id, token) do update
    set package_name = excluded.package_name,
        updated_at = now();
  return true;
end
$function$;
