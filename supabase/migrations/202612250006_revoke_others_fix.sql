-- Fix: auth.refresh_tokens.user_id is varchar (found by two-session simulation)
create or replace function public.revoke_other_sessions()
returns jsonb language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_uid uuid := auth.uid(); v_sid uuid := public.flash_current_auth_session();
  v_count int := 0; v_auth_count int := 0; v_device_key text;
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  if v_sid is null then
    return jsonb_build_object('ok', false, 'reason', 'no_session_claim');
  end if;
  select device_key_hash into v_device_key from public.user_sessions
   where user_id = v_uid and auth_session_id = v_sid;
  with gone as (
    update public.user_sessions set revoked_at = now()
     where user_id = v_uid and auth_session_id <> v_sid
       and revoked_at is null
    returning id, auth_session_id, device_key_hash, device_model, platform)
  insert into public.login_audit_log (user_id, user_session_id, event,
      device_model, platform)
  select v_uid, id, 'session_revoked', device_model, platform from gone;
  get diagnostics v_count = row_count;
  delete from auth.refresh_tokens
   where user_id = v_uid::text and session_id is distinct from v_sid;
  delete from auth.sessions where user_id = v_uid and id <> v_sid;
  get diagnostics v_auth_count = row_count;
  if v_device_key is not null then
    delete from public.device_tokens
     where user_id = v_uid
       and device_key_hash is distinct from v_device_key;
  end if;
  insert into public.login_audit_log (user_id, event)
  values (v_uid, 'other_sessions_revoked');
  return jsonb_build_object('ok', true, 'revoked', v_count,
    'auth_sessions_revoked', v_auth_count);
end $$;

