-- claim_device_token with install hash (login alert push routing).
-- Overload keeps old clients (2 args) working.
create or replace function public.claim_device_token(
  p_token text, p_package text, p_device_key_hash text)
returns boolean language plpgsql security definer
set search_path to 'public'
as $function$
begin
  if auth.uid() is null or p_token is null or length(p_token) < 20 then
    return false;
  end if;
  insert into public.device_tokens(user_id, token, platform, package_name,
      device_key_hash)
  values (auth.uid(), p_token, 'android', p_package, p_device_key_hash)
  on conflict (token) do update
    set user_id = auth.uid(),
        package_name = excluded.package_name,
        device_key_hash = excluded.device_key_hash,
        updated_at = now();
  return true;
end $function$;
revoke all on function public.claim_device_token(text,text,text) from public, anon;
grant execute on function public.claim_device_token(text,text,text) to authenticated;
