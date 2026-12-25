-- Support account + original Support badge (2026-12-25).
-- Naruto: Ask a Question -> Ask a volunteer opens @xxx directly, and
-- that account shows the original "support" status everywhere.
-- Separate from verified / official / premium / scam / fake.
-- Server-driven: profiles.is_support is the badge, app_config
-- support_username picks the account the button opens; both are
-- Admin-controlled and realtime (profiles + app_config publications).

alter table public.profiles
  add column if not exists is_support boolean not null default false;

grant select (is_support) on public.profiles to anon, authenticated;
grant update (is_support) on public.profiles to authenticated;

-- Public view gains the badge flag (appended last for OR REPLACE).
create or replace view public.profiles_public as
  select id, username, display_name, bio, avatar_url, is_verified,
         is_official, is_premium, premium_until, role, is_banned,
         created_at, updated_at, last_seen_at, is_scam, is_fake,
         first_name, last_name, birthday, color_index,
         profile_color_index, emoji_status_document_id,
         personal_channel_id, numeric_id, restricted_until,
         restrict_can_send, restrict_can_create, deleted_at,
         is_support
    from public.profiles;

-- Realtime: profiles publication carries an explicit column list;
-- re-add it with is_support so badge flips reach other accounts live.
alter publication supabase_realtime drop table public.profiles;
alter publication supabase_realtime add table public.profiles;

-- A user can never grant themselves the badge (same guard as the
-- other privilege flags; owner/admin writes pass through).
create or replace function public.guard_profile_privileges()
returns trigger
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if coalesce(current_setting('flash.applying_owner_claim', true), '') <> '1'
     and auth.uid() is not null and not public.is_owner_or_admin() then
    new.is_verified := old.is_verified;
    new.is_official := old.is_official;
    new.is_support := old.is_support;
    new.is_scam := old.is_scam;
    new.is_fake := old.is_fake;
    new.is_premium := old.is_premium;
    new.premium_until := old.premium_until;
    new.role := old.role;
    new.is_banned := old.is_banned;
    new.restricted_until := old.restricted_until;
    new.restriction_reason := old.restriction_reason;
    new.restrict_can_send := old.restrict_can_send;
    new.restrict_can_create := old.restrict_can_create;
    new.deleted_at := old.deleted_at;
    new.numeric_id := old.numeric_id;
  end if;
  new.updated_at := now();
  return new;
end $function$;

-- Admin toggle for the badge, beside verified/official/scam/fake.
create or replace function public.admin_set_user_flag(
  p_user uuid, p_field text, p_value boolean)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_role text;
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_official', 'is_support',
                     'is_banned', 'is_scam', 'is_fake') then
    raise exception 'bad_field';
  end if;
  select role into v_role from public.profiles where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  if v_role = 'owner' and (
       p_field in ('is_banned', 'is_scam', 'is_fake')
       or (p_field in ('is_verified', 'is_official', 'is_support')
           and not coalesce(p_value, false) and auth.uid() <> p_user)) then
    raise exception 'owner_protected';
  end if;
  if v_role = 'admin'
     and p_field in ('is_banned', 'is_scam', 'is_fake')
     and coalesce(p_value, false)
     and not exists (select 1 from public.profiles
                      where id = auth.uid() and role = 'owner') then
    raise exception 'admin_protected';
  end if;
  execute format('update public.profiles set %I = $1 where id = $2', p_field)
    using coalesce(p_value, false), p_user;
  perform public.admin_audit('set_user_flag', 'user', p_user::text,
    jsonb_build_object('field', p_field, 'value', p_value));
  return (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
            from public.profiles p where id = p_user);
end $function$;

-- Resolve a username (primary or additional/collectible) to its owner.
create or replace function public.flash_resolve_username_owner(p_username text)
returns uuid
language sql
stable
security definer
set search_path to 'public'
as $function$
  select coalesce(
    (select pu.owner_id from public.premium_usernames pu
      where lower(pu.username) = lower(trim(both '@' from coalesce(p_username, '')))
        and pu.status = 'owned' and pu.owner_id is not null
      limit 1),
    (select p.id from public.profiles p
      where lower(p.username) = lower(trim(both '@' from coalesce(p_username, '')))
      limit 1));
$function$;

-- The account Ask a volunteer opens. Config username wins; fallback is
-- any badge holder so the button never opens the wrong chat silently.
create or replace function public.get_support_account()
returns jsonb
language plpgsql
stable
security definer
set search_path to 'public'
as $function$
declare
  v_username text;
  v_id uuid;
  v jsonb;
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  select value #>> '{}' into v_username
    from public.app_config where key = 'support_username';
  v_id := public.flash_resolve_username_owner(v_username);
  if v_id is null then
    select id into v_id from public.profiles
     where is_support and coalesce(is_banned, false) = false
     order by created_at limit 1;
  end if;
  if v_id is null then return null; end if;
  select to_jsonb(p) - 'phone_hash' - 'recovery_email'
           - 'recovery_email_verified_at' - 'restriction_reason'
    into v from public.profiles p where p.id = v_id;
  v := v || jsonb_build_object(
    'usernames', public.flash_usernames_json(v_id, null, auth.uid() = v_id),
    '_support_username', coalesce(v_username, ''));
  return v;
end $function$;

-- Admin picks the support account by username. The target also gets
-- the badge; other badge holders keep theirs (volunteers), the button
-- follows the config. app_config realtime moves every client live.
create or replace function public.admin_set_support_account(p_username text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_name text := lower(trim(both '@' from coalesce(p_username, '')));
  v_id uuid;
begin
  perform public.admin_assert();
  if v_name = '' then raise exception 'bad_username'; end if;
  v_id := public.flash_resolve_username_owner(v_name);
  if v_id is null then raise exception 'user_not_found'; end if;
  insert into public.app_config (key, value, updated_at)
  values ('support_username', to_jsonb(v_name), now())
  on conflict (key) do update
    set value = excluded.value, updated_at = now();
  update public.profiles set is_support = true where id = v_id;
  perform public.admin_audit('set_support_account', 'user', v_id::text,
    jsonb_build_object('username', v_name));
  return jsonb_build_object('user_id', v_id, 'username', v_name);
end $function$;

revoke all on function public.get_support_account() from public, anon;
grant execute on function public.get_support_account() to authenticated;
revoke all on function public.admin_set_support_account(text) from public, anon;
grant execute on function public.admin_set_support_account(text) to authenticated;
revoke all on function public.flash_resolve_username_owner(text) from public, anon;
grant execute on function public.flash_resolve_username_owner(text) to authenticated;

-- Naruto's pick: @xxx is the support account, badge on.
insert into public.app_config (key, value, updated_at)
values ('support_username', '"xxx"'::jsonb, now())
on conflict (key) do update
  set value = excluded.value, updated_at = now();

update public.profiles p set is_support = true
 where p.id = public.flash_resolve_username_owner('xxx');
