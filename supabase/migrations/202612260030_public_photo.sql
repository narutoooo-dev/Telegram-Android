-- Public / fallback photo (original Telegram): separate storage,
-- server decides per viewer. Allowed viewers see the main photo;
-- everyone else sees the public photo or nothing.
alter table public.profiles
  add column if not exists fallback_avatar_url text;

insert into public.app_config(key, value)
values ('public_photo', '{"enabled":true}'::jsonb)
on conflict (key) do nothing;

create or replace function public.flash_public_photo_enabled()
returns boolean language sql stable security definer
set search_path to 'public'
as $function$
  select coalesce((select (value->>'enabled')::boolean
                     from public.app_config where key='public_photo'), true)
$function$;

-- flash_profiles_for: fallback substitution + strip fallback column
-- for non-self viewers.
create or replace function public.flash_profiles_for(p_ids uuid[])
 returns setof jsonb
 language plpgsql stable security definer
 set search_path to 'public'
 set plan_cache_mode to 'force_generic_plan'
as $function$
declare r record; v jsonb; v_gifts boolean;
  v_my boolean; v_peer boolean;
begin
  if p_ids is null then return; end if;
  for r in select p.* from public.profiles p where p.id = any(p_ids)
  loop
    v := to_jsonb(r) - 'phone_hash' - 'recovery_email'
         - 'recovery_email_verified_at' - 'restriction_reason';
    if auth.uid() is distinct from r.id then
      v := v - 'fallback_avatar_url';
    end if;
    if not public.flash_privacy_allows(r.id, 'photo') then
      v := jsonb_set(v, '{avatar_url}',
        case when public.flash_public_photo_enabled()
                  and r.fallback_avatar_url is not null
             then to_jsonb(r.fallback_avatar_url)
             else 'null'::jsonb end);
    end if;
    if not public.flash_privacy_allows(r.id, 'about') then
      v := jsonb_set(v, '{bio}', '""'::jsonb); end if;
    if not public.flash_privacy_allows(r.id, 'birthday') then
      v := jsonb_set(v, '{birthday}', 'null'::jsonb); end if;
    if not public.flash_privacy_allows(r.id, 'last_seen') then
      v := jsonb_set(v, '{last_seen_at}', 'null'::jsonb); end if;
    select coalesce((us.privacy ->> 'display_gifts_button')::boolean, true)
      into v_gifts from public.user_settings us where us.user_id = r.id;
    v_my := false; v_peer := false;
    if auth.uid() is not null and auth.uid() <> r.id then
      select coalesce(c.noforwards, false)
               and (c.noforwards_both or c.noforwards_by = auth.uid()),
             coalesce(c.noforwards, false)
               and (c.noforwards_both or c.noforwards_by = r.id)
        into v_my, v_peer
        from public.chats c
       where c.type = 'direct'
         and exists (select 1 from public.chat_members a
                      where a.chat_id = c.id and a.user_id = auth.uid())
         and exists (select 1 from public.chat_members b
                      where b.chat_id = c.id and b.user_id = r.id)
       limit 1;
      v_my := coalesce(v_my, false);
      v_peer := coalesce(v_peer, false);
    end if;
    v := v || jsonb_build_object(
      '_noforwards_my_enabled', v_my,
      '_noforwards_peer_enabled', v_peer,
      '_contact', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id),
      '_mutual_contact', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id)
        and exists (select 1 from public.contacts c2
         where c2.owner_id = r.id and c2.contact_id = auth.uid()),
      '_close_friend', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id
           and c.is_close_friend),
      '_calls_allowed', public.flash_privacy_allows(r.id, 'calls'),
      '_display_gifts_button', coalesce(v_gifts, true),
      '_common_chats', case when auth.uid() is null or auth.uid() = r.id
        then 0 else (select count(*) from public.chat_members a
          join public.chat_members b on b.chat_id = a.chat_id
          join public.chats ch on ch.id = a.chat_id
         where a.user_id = auth.uid() and b.user_id = r.id
           and ch.type <> 'direct') end);
    v := v || jsonb_build_object('usernames', public.flash_usernames_json(r.id, null, auth.uid() = r.id));
    return next v;
  end loop;
end;
$function$;

-- Admin: feature toggle + remove violating public photo (audit).
create or replace function public.admin_public_photo(
  p_enabled boolean default null, p_remove_user uuid default null)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  if p_enabled is not null then
    insert into public.app_config(key, value)
    values ('public_photo', jsonb_build_object('enabled', p_enabled))
    on conflict (key) do update
      set value = jsonb_build_object('enabled', p_enabled),
          updated_at = now();
    perform public.admin_audit('public_photo_toggle', 'app_config',
      'public_photo', jsonb_build_object('enabled', p_enabled));
  end if;
  if p_remove_user is not null then
    update public.profiles set fallback_avatar_url = null
     where id = p_remove_user;
    perform public.admin_audit('public_photo_remove', 'user',
      p_remove_user::text, '{}'::jsonb);
  end if;
  return jsonb_build_object('enabled',
    public.flash_public_photo_enabled());
end $function$;
revoke all on function public.admin_public_photo(boolean,uuid)
  from public, anon;
grant execute on function public.admin_public_photo(boolean,uuid)
  to authenticated;
