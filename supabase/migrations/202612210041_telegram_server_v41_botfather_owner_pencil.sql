-- v41 BotFather owner pencil (Naruto: «فين القلم؟»).
-- Root cause was client-side (bot_can_edit never set), but the server
-- had matching holes this migration closes, non-destructively:
--  * BotFather was identified everywhere by username='botfather' and
--    owner_id was null, while bots_update_own RLS let ANY appointed
--    admin update the row directly (name/photo/username/verified),
--    bypassing the owner-only admin_edit_botfather RPC.
--  * No owner RPC existed for the original profile-edit screen
--    (name/photo/description/username), and no audit for it.
--  * Blocking a bot was impossible (blocks.blocked_id FK -> profiles),
--    so Delete-and-Block/Stop/Restart could never work for BotFather.
--  * commands jsonb was empty (only commands_text), /privacy had no
--    reply, and @botfather was not reserved after a rename.
-- is_system is BotFather's stable identity across an owner rename.
-- Apply BEFORE the matching APK; the client also degrades pre-v41.

alter table public.bots
  add column if not exists is_system boolean not null default false,
  add column if not exists privacy_text text not null default '';

update public.bots
   set is_system = true,
       can_join_groups = false
 where username = 'botfather';

create unique index if not exists bots_one_system_bot
  on public.bots (is_system) where is_system;

-- ---------- stopped bots (Delete-and-Block / Stop / Restart) ----------
create table if not exists public.bot_blocks (
  user_id uuid not null references public.profiles(id) on delete cascade,
  bot_id uuid not null references public.bots(id) on delete cascade,
  created_at timestamptz not null default now(),
  primary key (user_id, bot_id)
);
alter table public.bot_blocks enable row level security;
drop policy if exists bot_blocks_own on public.bot_blocks;
create policy bot_blocks_own on public.bot_blocks
  for all using (user_id = auth.uid())
  with check (user_id = auth.uid()
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid() and p.is_banned));
revoke all on public.bot_blocks from anon;
grant select, insert, update, delete on public.bot_blocks to authenticated;

-- ---------- guards: system bot is owner-only, @botfather reserved ----------
create or replace function public.is_platform_owner()
returns boolean language sql stable security definer
set search_path to 'public'
as $function$
  select exists (select 1 from public.profiles
                  where id = auth.uid() and role = 'owner'
                    and not is_banned);
$function$;

create or replace function public.guard_bot_privileges()
returns trigger language plpgsql security definer
set search_path to 'public'
as $function$
begin
  -- System bot (BotFather): only Naruto (role=owner) may change ANY
  -- field, directly or via RPC. Appointed admins keep Admin texts
  -- access only through admin_edit_botfather, which is owner-only
  -- too; ordinary users never. Service role (auth.uid() null) passes.
  if (old.is_system or new.is_system)
     and auth.uid() is not null
     and not public.is_platform_owner() then
    raise exception 'botfather_protected';
  end if;
  -- @botfather is reserved forever for the system bot, even after an
  -- owner rename; nobody else may take it, and is_system cannot be
  -- claimed by another bot.
  if lower(new.username) = 'botfather' and not new.is_system then
    raise exception 'username_taken';
  end if;
  if new.is_system and not old.is_system
     and auth.uid() is not null
     and not public.is_platform_owner() then
    raise exception 'botfather_protected';
  end if;
  if auth.uid() is not null and not public.is_owner_or_admin() then
    new.is_verified := old.is_verified;
    new.is_official := old.is_official;
    new.is_scam := old.is_scam;
    new.is_fake := old.is_fake;
    new.suspended_until := old.suspended_until;
    new.suspension_reason := old.suspension_reason;
    new.deleted_at := old.deleted_at;
    new.owner_id := old.owner_id;
    new.username := old.username;
    new.numeric_id := old.numeric_id;
    new.is_system := old.is_system;
  end if;
  return new;
end $function$;

create or replace function public.guard_system_bot_delete()
returns trigger language plpgsql security definer
set search_path to 'public'
as $function$
begin
  if old.is_system and auth.uid() is not null
     and not public.is_platform_owner() then
    raise exception 'botfather_protected';
  end if;
  return old;
end $function$;
drop trigger if exists guard_system_bot_delete on public.bots;
create trigger guard_system_bot_delete
  before delete on public.bots
  for each row execute function public.guard_system_bot_delete();

-- Reserved username on profiles/chats too (owner included: his own
-- account must not swallow @botfather either).
create or replace function public.guard_reserved_username()
returns trigger language plpgsql security definer
set search_path to 'public'
as $function$
begin
  if lower(coalesce(new.username, '')) = 'botfather' then
    raise exception 'username_taken';
  end if;
  return new;
end $function$;
drop trigger if exists guard_reserved_username on public.profiles;
create trigger guard_reserved_username
  before insert or update of username on public.profiles
  for each row execute function public.guard_reserved_username();
drop trigger if exists guard_reserved_username on public.chats;
create trigger guard_reserved_username
  before insert or update of username on public.chats
  for each row execute function public.guard_reserved_username();

-- ---------- owner profile edit (original pencil screen) ----------
-- Null parameter = leave unchanged; p_photo_url '' = clear photo.
-- Verified/official/active/maintenance/texts are never touched here:
-- texts/commands/maintenance/privacy stay in Admin.
create or replace function public.owner_edit_bot_profile(
  p_bot uuid, p_name text default null, p_about text default null,
  p_description text default null, p_photo_url text default null,
  p_username text default null)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
declare
  v_bot public.bots%rowtype;
  v_username text;
  v_changed text[] := '{}';
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  select * into v_bot from public.bots where id = p_bot;
  if not found then raise exception 'bot_not_found'; end if;
  if v_bot.is_system then
    if not public.is_platform_owner() then
      raise exception 'owner_only';
    end if;
  elsif v_bot.owner_id is distinct from auth.uid() then
    raise exception 'owner_only';
  end if;

  if p_name is not null then
    if char_length(trim(p_name)) not between 1 and 128 then
      raise exception 'bad_name';
    end if;
    v_changed := v_changed || 'name';
  end if;
  if p_about is not null then
    if char_length(p_about) > 120 then raise exception 'bad_name'; end if;
    v_changed := v_changed || 'about';
  end if;
  if p_description is not null then
    if char_length(p_description) > 1000 then
      raise exception 'bad_name';
    end if;
    v_changed := v_changed || 'description';
  end if;
  if p_photo_url is not null then
    if trim(p_photo_url) <> ''
       and trim(p_photo_url) not like 'https://%'
       and (trim(p_photo_url) like '%://%'
            or trim(p_photo_url) like '% %'
            or char_length(trim(p_photo_url)) > 512) then
      raise exception 'bad_config';
    end if;
    v_changed := v_changed || 'photo';
  end if;
  if p_username is not null then
    v_username := lower(trim(both ' @' from p_username));
    -- Original bot rule: usernames end in "bot"; the system bot may
    -- also reclaim its reserved @botfather.
    if not (v_username ~ '^[a-z][a-z0-9_]{3,28}bot$'
            or (v_bot.is_system and v_username = 'botfather')) then
      raise exception 'username_must_end_bot';
    end if;
    if v_username <> lower(v_bot.username) and (
         exists (select 1 from public.bots
                  where lower(username) = v_username and id <> p_bot)
      or exists (select 1 from public.profiles
                  where lower(username) = v_username)
      or exists (select 1 from public.chats
                  where lower(username) = v_username)
      or exists (select 1 from public.premium_usernames
                  where username = v_username)) then
      raise exception 'username_taken';
    end if;
    v_changed := v_changed || 'username';
  end if;

  update public.bots set
    display_name = coalesce(nullif(trim(coalesce(p_name, '')), ''),
                            display_name),
    about_text = coalesce(p_about, about_text),
    description = coalesce(p_description, description),
    photo_url = case when p_photo_url is null then photo_url
                     else nullif(trim(p_photo_url), '') end,
    username = coalesce(v_username, username),
    updated_at = now()
   where id = p_bot
   returning * into v_bot;

  -- Direct-chat titles follow the bot name for every user.
  if p_name is not null then
    update public.chats set title = v_bot.display_name
     where bot_id = p_bot and type = 'direct';
  end if;

  perform public.admin_audit('edit_bot_profile', 'bot', p_bot::text,
    jsonb_build_object('fields', v_changed,
                       'username', v_bot.username,
                       'is_system', v_bot.is_system));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where id = p_bot);
end $function$;
revoke all on function public.owner_edit_bot_profile(
  uuid, text, text, text, text, text) from public, anon;
grant execute on function public.owner_edit_bot_profile(
  uuid, text, text, text, text, text) to authenticated;

-- ---------- Admin texts: key on is_system, sync commands, privacy ----------
-- Signature gains p_privacy (defaulted) so older Admin builds keep
-- working; drop the 9-arg overload to avoid PostgREST ambiguity.
drop function if exists public.admin_edit_botfather(
  text, text, text, text, text, boolean, boolean, boolean, text);
create or replace function public.admin_edit_botfather(
  p_name text, p_description text, p_welcome text, p_commands text,
  p_photo_url text, p_verified boolean, p_official boolean,
  p_active boolean, p_maintenance text, p_privacy text default null)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
declare v_commands jsonb;
begin
  if not public.is_platform_owner() then
    raise exception 'owner_only';
  end if;
  if char_length(trim(coalesce(p_name, ''))) not between 1 and 128 then
    raise exception 'bad_name';
  end if;
  if char_length(coalesce(p_description, '')) > 1000 then
    raise exception 'bad_name';
  end if;
  if coalesce(trim(p_photo_url), '') <> ''
     and trim(p_photo_url) not like 'https://%'
     and trim(p_photo_url) like '%://%' then
    raise exception 'bad_config';
  end if;
  -- commands jsonb mirrors the Admin-edited commands_text so the
  -- original profile/chat command list is never empty or stale.
  select coalesce(jsonb_agg(jsonb_build_object(
           'command', trim(leading '/' from split_part(trim(line), ' ', 1)),
           'description', trim(regexp_replace(
             trim(line), '^[^ ]+ *- *', '')))
           order by ord), '[]'::jsonb)
    into v_commands
    from unnest(string_to_array(coalesce(p_commands, ''), E'\n'))
         with ordinality as t(line, ord)
   where trim(line) like '/%';
  update public.bots set display_name = trim(p_name),
    description = coalesce(p_description, ''),
    welcome_message = coalesce(p_welcome, ''),
    commands_text = coalesce(p_commands, ''),
    commands = (select case when exists (
                  select 1 from jsonb_array_elements(v_commands) e
                   where e->>'command' = 'privacy')
                then v_commands
                else v_commands || jsonb_build_object(
                       'command', 'privacy',
                       'description', 'Privacy policy') end),
    photo_url = nullif(trim(coalesce(p_photo_url, '')), ''),
    is_verified = coalesce(p_verified, true),
    is_official = coalesce(p_official, true),
    is_active = coalesce(p_active, true),
    maintenance_message = coalesce(p_maintenance, ''),
    privacy_text = coalesce(p_privacy, privacy_text),
    updated_at = now()
   where is_system;
  if not found then raise exception 'bot_not_found'; end if;
  perform public.admin_audit('edit_botfather', 'bot', 'botfather',
    jsonb_build_object('name', p_name, 'active', p_active));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where is_system);
end $function$;
revoke all on function public.admin_edit_botfather(
  text, text, text, text, text, boolean, boolean, boolean, text, text)
  from public, anon;
grant execute on function public.admin_edit_botfather(
  text, text, text, text, text, boolean, boolean, boolean, text, text)
  to authenticated;

-- Seed commands jsonb from the existing commands_text once.
update public.bots b set commands = coalesce((
  select jsonb_agg(jsonb_build_object(
           'command', trim(leading '/' from split_part(trim(line), ' ', 1)),
           'description', trim(regexp_replace(
             trim(line), '^[^ ]+ *- *', '')))
           order by ord)
    from unnest(string_to_array(b.commands_text, E'\n'))
         with ordinality as t(line, ord)
   where trim(line) like '/%'), '[]'::jsonb)
   || jsonb_build_object('command', 'privacy',
                         'description', 'Privacy policy')
 where b.is_system
   and not exists (select 1 from jsonb_array_elements(b.commands) e
                    where e->>'command' = 'privacy');

-- ---------- bot_open_chat + botfather_handle: stable identity ----------
-- @botfather alias keeps opening the system bot after a rename;
-- /privacy replies with the Admin privacy text; a stopped (blocked)
-- BotFather stays silent until Restart.
do $do$
declare v_def text; v_new text;
begin
  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace
     and proname = 'bot_open_chat';
  v_new := replace(v_def,
    'where lower(username) = lower(trim(p_bot_username))',
    'where (lower(username) = lower(trim(p_bot_username))'
    || ' or (lower(trim(p_bot_username)) = ''botfather'' and is_system))');
  if v_new = v_def then
    raise exception 'v41 bot_open_chat anchor not found';
  end if;
  execute v_new;

  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace
     and proname = 'botfather_handle';
  v_new := replace(v_def,
    'select * into v_bf from public.bots where username = ''botfather'';',
    'select * into v_bf from public.bots where is_system;');
  if v_new = v_def then
    raise exception 'v41 botfather_handle identity anchor not found';
  end if;
  v_def := v_new;
  v_new := replace(v_def,
    'if not v_bf.is_active then',
    'if exists (select 1 from public.bot_blocks'
    || ' where user_id = auth.uid() and bot_id = v_bf.id) then'
    || ' return jsonb_build_object(''ok'', true, ''blocked'', true);'
    || ' elsif not v_bf.is_active then');
  if v_new = v_def then
    raise exception 'v41 botfather_handle blocked anchor not found';
  end if;
  v_def := v_new;
  v_new := replace(v_def,
    'elsif v_cmd in (''/start'',''/help'') then',
    'elsif v_cmd = ''/privacy'' then'
    || ' v_reply := coalesce(nullif(v_bf.privacy_text, ''''),'
    || ' ''This bot only uses your account to create and manage'
    || ' your bots. Bot tokens are stored hashed and shown once.'');'
    || ' elsif v_cmd in (''/start'',''/help'') then');
  if v_new = v_def then
    raise exception 'v41 botfather_handle privacy anchor not found';
  end if;
  execute v_new;
end $do$;

-- Token hashes must never reach clients: bots_read RLS + realtime
-- would otherwise expose webhook_secret_hash to any signed-in user.
revoke select (webhook_secret_hash), insert (webhook_secret_hash),
       update (webhook_secret_hash) on public.bots from anon, authenticated;

-- Realtime already publishes bots; bot_blocks joins for Stop sync.
do $do$
begin
  if not exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public'
                    and tablename = 'bot_blocks') then
    alter publication supabase_realtime add table public.bot_blocks;
  end if;
end $do$;
