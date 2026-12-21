-- v42: BotFather full original state machine (stage-fix-1443).
-- Root cause of "BotFather does not reply": there was NO trigger on
-- public.messages; the reply depended on the client calling the
-- botfather_handle RPC after send (FlashEconomy.maybeBotFather), so any
-- missed/failed RPC (or a message sent by another path) got no reply.
-- This migration makes the server authoritative:
--   * AFTER INSERT trigger on messages for the @botfather direct chat
--     (deduplicated per message id, never fails the user's insert),
--   * full command set incl. /setinlinefeedback, /setdomain,
--     /setmenubutton, /setpayments, games and web apps,
--   * /command@botfather normalisation, manual-username AND select-list
--     flows for every bot command (setjoingroups/setprivacy/token/
--     revoke included), /start payloads (<bot>, <bot>-intro,
--     <bot>-commands, deletebot, ...),
--   * inline keyboards + bot_command/mention/code entities on replies
--     (stored in messages.media.reply_markup / messages.entities; the
--     original chat renders them, taps come back via botfather_callback),
--   * @botfather commands menu populated (was []), every command
--     explicitly ephemeral=false so no "Only visible to @..." marking.
-- Tokens are only ever placed in the creator's BotFather message; they
-- are never returned by botfather_handle/botfather_callback and never
-- logged. Only hashes are stored (existing bot_tokens).
-- Apply BEFORE shipping the matching client build (BOT_SELECT reads the
-- new bots columns; the client no longer calls botfather_handle).

-- ---------- schema ----------
alter table public.bots
  add column if not exists inline_feedback_percent integer not null default 0,
  add column if not exists domain text,
  add column if not exists menu_button jsonb not null default '{"type":"default"}'::jsonb,
  add column if not exists photo_media jsonb,
  add column if not exists description_photo_url text,
  add column if not exists description_photo_media jsonb,
  add column if not exists payments_provider text,
  add column if not exists payments_token_hash text;
do $do$ begin
  alter table public.bots add constraint bots_inline_feedback_percent_range
    check (inline_feedback_percent between 0 and 100);
exception when duplicate_object then null; end $do$;

create table if not exists public.bot_games (
  id uuid primary key default gen_random_uuid(),
  bot_id uuid not null references public.bots(id) on delete cascade,
  short_name text not null,
  title text not null default '',
  description text not null default '',
  photo_media jsonb,
  animation_media jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (bot_id, short_name)
);
create table if not exists public.bot_apps (
  id uuid primary key default gen_random_uuid(),
  bot_id uuid not null references public.bots(id) on delete cascade,
  short_name text not null,
  title text not null default '',
  description text not null default '',
  url text not null default '',
  photo_media jsonb,
  animation_media jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  unique (bot_id, short_name)
);
-- One BotFather reply per user message, however it was delivered
-- (trigger, legacy client RPC, retries).
create table if not exists public.botfather_processed (
  message_id uuid primary key,
  user_id uuid not null,
  chat_id uuid not null,
  created_at timestamptz not null default now()
);
alter table public.bot_games enable row level security;
alter table public.bot_apps enable row level security;
alter table public.botfather_processed enable row level security;
drop policy if exists bot_games_owner_read on public.bot_games;
create policy bot_games_owner_read on public.bot_games
  for select to authenticated
  using (exists (select 1 from public.bots b
                  where b.id = bot_id and b.owner_id = auth.uid())
         or public.is_owner_or_admin());
drop policy if exists bot_apps_owner_read on public.bot_apps;
create policy bot_apps_owner_read on public.bot_apps
  for select to authenticated
  using (exists (select 1 from public.bots b
                  where b.id = bot_id and b.owner_id = auth.uid())
         or public.is_owner_or_admin());
-- botfather_processed: no policies (definer-only), like botfather_sessions.
create index if not exists bot_games_bot_idx on public.bot_games(bot_id);
create index if not exists bot_apps_bot_idx on public.bot_apps(bot_id);

-- ---------- canonical texts / menu ----------
create or replace function public.botfather_commands_json()
returns jsonb language sql immutable set search_path to 'public' as $function$
  select jsonb_agg(jsonb_build_object(
           'command', c.command, 'description', c.description,
           'ephemeral', false) order by c.ord)
    from (values
      (1,'newbot','create a new bot'),
      (2,'mybots','edit your bots'),
      (3,'setname','change a bot''s name'),
      (4,'setdescription','change bot description'),
      (5,'setabouttext','change bot about info'),
      (6,'setuserpic','change bot profile photo'),
      (7,'setcommands','change the list of commands'),
      (8,'deletebot','delete a bot'),
      (9,'token','generate authorization token'),
      (10,'revoke','revoke bot access token'),
      (11,'setinline','toggle inline mode'),
      (12,'setinlinefeedback','change inline feedback settings'),
      (13,'setjoingroups','can your bot be added to groups?'),
      (14,'setprivacy','toggle privacy mode in groups'),
      (15,'setdomain','link your bot to a website'),
      (16,'setmenubutton','change the bot menu button'),
      (17,'mygames','edit your games'),
      (18,'newgame','create a new game'),
      (19,'listgames','get a list of your games'),
      (20,'editgame','edit a game'),
      (21,'deletegame','delete an existing game'),
      (22,'myapps','edit your web apps'),
      (23,'newapp','create a new web app'),
      (24,'listapps','get a list of your web apps'),
      (25,'editapp','edit a web app'),
      (26,'deleteapp','delete an existing web app'),
      (27,'cancel','cancel the current operation'),
      (28,'help','show this help message')
    ) as c(ord, command, description)
$function$;

create or replace function public.botfather_help_text()
returns text language sql immutable set search_path to 'public' as $function$
  select 'You can control me by sending these commands:' || E'\n\n'
    || '/newbot - create a new bot' || E'\n'
    || '/mybots - edit your bots' || E'\n\n'
    || 'Edit Bots' || E'\n'
    || '/setname - change a bot''s name' || E'\n'
    || '/setdescription - change bot description' || E'\n'
    || '/setabouttext - change bot about info' || E'\n'
    || '/setuserpic - change bot profile photo' || E'\n'
    || '/setcommands - change the list of commands' || E'\n'
    || '/deletebot - delete a bot' || E'\n\n'
    || 'Bot Settings' || E'\n'
    || '/token - generate authorization token' || E'\n'
    || '/revoke - revoke bot access token' || E'\n'
    || '/setinline - toggle inline mode' || E'\n'
    || '/setinlinefeedback - change inline feedback settings' || E'\n'
    || '/setjoingroups - can your bot be added to groups?' || E'\n'
    || '/setprivacy - toggle privacy mode in groups' || E'\n'
    || '/setdomain - link your bot to a website' || E'\n'
    || '/setmenubutton - change the bot menu button' || E'\n\n'
    || 'Games' || E'\n'
    || '/mygames - edit your games' || E'\n'
    || '/newgame - create a new game' || E'\n'
    || '/listgames - get a list of your games' || E'\n'
    || '/editgame - edit a game' || E'\n'
    || '/deletegame - delete an existing game' || E'\n\n'
    || 'Web Apps' || E'\n'
    || '/myapps - edit your web apps' || E'\n'
    || '/newapp - create a new web app' || E'\n'
    || '/listapps - get a list of your web apps' || E'\n'
    || '/editapp - edit a web app' || E'\n'
    || '/deleteapp - delete an existing web app' || E'\n\n'
    || '/cancel - cancel the current operation'
$function$;

-- Populate the @botfather menu (was commands = []) and canonical texts.
update public.bots set
  commands = public.botfather_commands_json(),
  commands_text = public.botfather_help_text(),
  description = coalesce(nullif(description, ''),
    'Use /newbot to create a new bot. '
    || 'If you''re new to the Bot API, please see the manual.'),
  about_text = coalesce(nullif(about_text, ''),
    'BotFather is the one bot to rule them all. '
    || 'Use it to create new bot accounts and manage your existing bots.'),
  welcome_message = coalesce(nullif(welcome_message, ''),
    'I can help you create and manage Telegram bots. '
    || 'If you''re new to the Bot API, please see the manual.'),
  is_verified = true, is_official = true,
  updated_at = now()
 where is_system;

-- Existing user bots: commands are never ephemeral unless the owner
-- explicitly set that flag through the Bot API.
update public.bots b set commands = coalesce((
  select jsonb_agg(case when e ? 'ephemeral' then e
                        else e || '{"ephemeral":false}'::jsonb end)
    from jsonb_array_elements(b.commands) e), '[]'::jsonb)
 where b.commands <> '[]'::jsonb and not coalesce(b.is_system, false);

-- ---------- reply plumbing (entities + keyboards) ----------
create or replace function public.botfather_entities(p_text text)
returns jsonb language plpgsql immutable set search_path to 'public' as $function$
declare
  v_rest text := coalesce(p_text, '');
  v_base int := 0; v_m text[]; v_idx int; v_out jsonb := '[]'::jsonb;
begin
  loop
    v_m := regexp_match(v_rest,
      '(/[a-z][a-z0-9_]{0,31}(?:@botfather)?|@[a-z][a-z0-9_]{4,31})', 'i');
    exit when v_m is null;
    v_idx := position(v_m[1] in v_rest);
    exit when v_idx = 0;
    v_out := v_out || jsonb_build_object(
      'type', case when left(v_m[1], 1) = '/' then 'bot_command'
                   else 'mention' end,
      'offset', v_base + v_idx - 1, 'length', char_length(v_m[1]));
    v_base := v_base + v_idx - 1 + char_length(v_m[1]);
    v_rest := substr(v_rest, v_idx + char_length(v_m[1]));
  end loop;
  return v_out;
end $function$;

-- Insert (or edit, for inline-menu navigation like the original) one
-- BotFather message. p_rows: inline keyboard rows
-- [[{"text":..,"callback_data":..}|{"text":..,"url":..}], ...] or null.
-- p_code: substring rendered as a code entity (the token; never logged).
create or replace function public.botfather_send(
  p_chat uuid, p_bf uuid, p_text text, p_rows jsonb default null,
  p_edit uuid default null, p_code text default null)
returns uuid language plpgsql security definer set search_path to 'public'
as $function$
declare v_media jsonb := '{}'::jsonb; v_entities jsonb; v_id uuid; v_pos int;
begin
  if p_rows is not null and jsonb_typeof(p_rows) = 'array'
     and jsonb_array_length(p_rows) > 0 then
    v_media := jsonb_build_object('reply_markup',
      jsonb_build_object('inline_keyboard', p_rows));
  end if;
  v_entities := public.botfather_entities(p_text);
  if coalesce(p_code, '') <> '' then
    v_pos := position(p_code in p_text);
    if v_pos > 0 then
      v_entities := v_entities || jsonb_build_object('type', 'code',
        'offset', v_pos - 1, 'length', char_length(p_code));
    end if;
  end if;
  if p_edit is not null then
    update public.messages
       set text = p_text, media = v_media, entities = v_entities
     where id = p_edit and chat_id = p_chat and sender_bot_id = p_bf
     returning id into v_id;
    if v_id is not null then return v_id; end if;
  end if;
  insert into public.messages(chat_id, sender_bot_id, text, kind, media, entities)
  values (p_chat, p_bf, p_text, 'text', v_media, v_entities)
  returning id into v_id;
  return v_id;
end $function$;

create or replace function public.botfather_bot_rows(p_user uuid, p_next text)
returns jsonb language sql stable security definer set search_path to 'public'
as $function$
  select coalesce(jsonb_agg(jsonb_build_array(jsonb_build_object(
           'text', '@' || username,
           'callback_data', 'bf:sel:' || p_next || ':' || id::text))
           order by created_at), '[]'::jsonb)
    from public.bots
   where owner_id = p_user and deleted_at is null
$function$;

create or replace function public.botfather_menu_rows(p_bot uuid, p_menu text)
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $function$
declare v_bot public.bots%rowtype;
begin
  select * into v_bot from public.bots where id = p_bot;
  if p_menu = 'edit' then
    return jsonb_build_array(
      jsonb_build_array(
        jsonb_build_object('text','Edit Name','callback_data','bf:do:setname:'||p_bot),
        jsonb_build_object('text','Edit Description','callback_data','bf:do:setdescription:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','Edit About','callback_data','bf:do:setabouttext:'||p_bot),
        jsonb_build_object('text','Edit Botpic','callback_data','bf:do:setuserpic:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','Edit Commands','callback_data','bf:do:setcommands:'||p_bot),
        jsonb_build_object('text','Edit Description Picture','callback_data','bf:do:setdescriptionpic:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','« Back to Bot','callback_data','bf:info:'||p_bot)));
  elsif p_menu = 'settings' then
    return jsonb_build_array(
      jsonb_build_array(
        jsonb_build_object('text','Inline Mode: '||case when v_bot.supports_inline then 'ON' else 'OFF' end,
                           'callback_data','bf:do:setinline:'||p_bot),
        jsonb_build_object('text','Inline Feedback: '||v_bot.inline_feedback_percent||'%',
                           'callback_data','bf:do:setinlinefeedback:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','Allow Groups?: '||case when v_bot.can_join_groups then 'ON' else 'OFF' end,
                           'callback_data','bf:do:setjoingroups:'||p_bot),
        jsonb_build_object('text','Group Privacy: '||case when v_bot.can_read_all_group_messages then 'OFF' else 'ON' end,
                           'callback_data','bf:do:setprivacy:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','Payments','callback_data','bf:do:setpayments:'||p_bot),
        jsonb_build_object('text','Domain','callback_data','bf:do:setdomain:'||p_bot)),
      jsonb_build_array(
        jsonb_build_object('text','Menu Button','callback_data','bf:do:setmenubutton:'||p_bot),
        jsonb_build_object('text','« Back to Bot','callback_data','bf:info:'||p_bot)));
  end if;
  return jsonb_build_array(
    jsonb_build_array(
      jsonb_build_object('text','Edit Bot','callback_data','bf:edit:'||p_bot),
      jsonb_build_object('text','Bot Settings','callback_data','bf:settings:'||p_bot)),
    jsonb_build_array(
      jsonb_build_object('text','API Token','callback_data','bf:do:token:'||p_bot),
      jsonb_build_object('text','Transfer Ownership','callback_data','bf:do:transfer:'||p_bot)),
    jsonb_build_array(
      jsonb_build_object('text','Delete Bot','callback_data','bf:do:deletebot:'||p_bot),
      jsonb_build_object('text','« Back to Bots','callback_data','bf:mybots')));
end $function$;

create or replace function public.botfather_info_text(p_bot uuid)
returns text language plpgsql stable security definer set search_path to 'public'
as $function$
declare v_bot public.bots%rowtype;
begin
  select * into v_bot from public.bots where id = p_bot;
  if not found then return 'Bot not found.'; end if;
  return 'Here it is: @' || v_bot.username || E'\n\n'
    || 'Name: ' || v_bot.display_name || E'\n'
    || 'Description: ' || coalesce(nullif(v_bot.description, ''), '—') || E'\n'
    || 'About: ' || coalesce(nullif(v_bot.about_text, ''), '—') || E'\n'
    || 'Inline mode: ' || case when v_bot.supports_inline
         then 'enabled' || case when v_bot.inline_placeholder <> ''
              then ' (placeholder: ' || v_bot.inline_placeholder || ')' else '' end
         else 'disabled' end || E'\n'
    || 'Inline feedback: ' || v_bot.inline_feedback_percent || '%' || E'\n'
    || 'Can join groups: ' || case when v_bot.can_join_groups then 'yes' else 'no' end || E'\n'
    || 'Group privacy: ' || case when v_bot.can_read_all_group_messages
         then 'disabled (reads all group messages)'
         else 'enabled (only commands and replies)' end || E'\n'
    || 'Domain: ' || coalesce(nullif(v_bot.domain, ''), '—');
end $function$;

-- ---------- prompt for one bot-scoped action ----------
-- Sets the session state and returns {text, rows}. Shared by the text
-- flow (manual username / select list) and inline-button taps.
create or replace function public.botfather_apply_next(
  p_user uuid, p_next text, p_bot uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare
  v_bot public.bots%rowtype; v_text text; v_rows jsonb := null;
  v_state text := 'idle'; v_pending jsonb := '{}'::jsonb; v_list text;
begin
  select * into v_bot from public.bots
   where id = p_bot and owner_id = p_user and deleted_at is null;
  if not found then
    return jsonb_build_object('text',
      'I don''t see that bot in your list. Send /mybots to see your bots.',
      'rows', null);
  end if;
  case p_next
    when 'info' then
      v_text := public.botfather_info_text(p_bot);
      v_rows := public.botfather_menu_rows(p_bot, 'main');
    when 'edit' then
      v_text := 'What do you want to change about @' || v_bot.username || '?';
      v_rows := public.botfather_menu_rows(p_bot, 'edit');
    when 'settings' then
      v_text := 'Bot settings for @' || v_bot.username || ':';
      v_rows := public.botfather_menu_rows(p_bot, 'settings');
    when 'setname' then v_state := 'setname';
      v_text := 'OK. Send me the new name for @' || v_bot.username || '.';
    when 'setdescription' then v_state := 'setdescription';
      v_text := 'OK. Send me the new description for @' || v_bot.username
        || '. People will see this description when they open a chat with '
        || 'your bot, in a block titled ''What can this bot do?''. '
        || 'Send /empty to clear it.';
    when 'setabouttext' then v_state := 'setabouttext';
      v_text := 'OK. Send me the new about text for @' || v_bot.username
        || '. People will see this text on the bot''s profile page and '
        || 'it will be sent together with a link to your bot when they '
        || 'share it with someone. Send /empty to clear it.';
    when 'setuserpic' then v_state := 'setuserpic';
      v_text := 'OK. Send me a new profile photo for @' || v_bot.username
        || ', or send /empty to remove it.';
    when 'setdescriptionpic' then v_state := 'setdescriptionpic';
      v_text := 'OK. Send me a new description picture for @'
        || v_bot.username || ' (640×360), or send /empty to remove it.';
    when 'setcommands' then v_state := 'setcommands';
      v_text := 'OK. Send me the list of commands for @' || v_bot.username
        || '. Please use this format:' || E'\n\n'
        || 'command1 - Description' || E'\n' || 'command2 - Another description'
        || E'\n\nSend /empty to keep the list empty.';
    when 'setinline' then v_state := 'setinline';
      v_text := 'OK. Send me the placeholder text that users will see in '
        || 'the input field after typing @' || v_bot.username
        || ' in inline mode, or send /empty to disable inline mode.';
    when 'setinlinefeedback' then v_state := 'setinlinefeedback';
      v_text := 'Inline feedback is currently '
        || case when v_bot.inline_feedback_percent = 0 then 'disabled'
                else 'enabled for ' || v_bot.inline_feedback_percent
                     || '% of inline queries' end
        || ' for @' || v_bot.username || '. '
        || 'Please choose a new setting:';
      v_rows := jsonb_build_array(
        jsonb_build_array(
          jsonb_build_object('text','Disabled','callback_data','bf:opt:feedback:0:'||p_bot),
          jsonb_build_object('text','1%','callback_data','bf:opt:feedback:1:'||p_bot),
          jsonb_build_object('text','5%','callback_data','bf:opt:feedback:5:'||p_bot)),
        jsonb_build_array(
          jsonb_build_object('text','10%','callback_data','bf:opt:feedback:10:'||p_bot),
          jsonb_build_object('text','25%','callback_data','bf:opt:feedback:25:'||p_bot),
          jsonb_build_object('text','50%','callback_data','bf:opt:feedback:50:'||p_bot),
          jsonb_build_object('text','100%','callback_data','bf:opt:feedback:100:'||p_bot)));
    when 'setjoingroups' then v_state := 'setjoingroups';
      v_text := '@' || v_bot.username || ' can '
        || case when v_bot.can_join_groups then 'be added to groups.'
                else 'not be added to groups.' end
        || ' Please choose a new setting:';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Enable','callback_data','bf:opt:joingroups:enable:'||p_bot),
        jsonb_build_object('text','Disable','callback_data','bf:opt:joingroups:disable:'||p_bot)));
    when 'setprivacy' then v_state := 'setprivacy';
      v_text := 'Privacy mode is '
        || case when v_bot.can_read_all_group_messages then 'disabled'
                else 'enabled' end
        || ' for @' || v_bot.username || '. '
        || case when v_bot.can_read_all_group_messages
             then 'The bot receives all messages in groups.'
             else 'The bot only receives commands and replies in groups.' end
        || ' Please choose a new setting:';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Enable','callback_data','bf:opt:privacy:enable:'||p_bot),
        jsonb_build_object('text','Disable','callback_data','bf:opt:privacy:disable:'||p_bot)));
    when 'setdomain' then v_state := 'setdomain';
      v_text := 'OK. Send me the domain you want to link @' || v_bot.username
        || ' to (for example example.com), or send /empty to unlink it.';
    when 'setmenubutton' then v_state := 'setmenubutton_text';
      v_text := 'OK. Send me the text for the menu button of @'
        || v_bot.username || ', send /commands to show the command list, '
        || 'or send /empty for the default button.';
    when 'setpayments' then v_state := 'setpayments';
      v_text := 'OK. Send me the payment provider token for @'
        || v_bot.username || '. It will be stored only as a hash and '
        || 'never shown again.';
    when 'token' then v_state := 'token_confirm';
      v_text := 'This will generate a new authorization token for @'
        || v_bot.username || ' and revoke the previous one. Continue?';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Yes','callback_data','bf:confirm:token:'||p_bot),
        jsonb_build_object('text','No','callback_data','bf:info:'||p_bot)));
    when 'revoke' then v_state := 'revoke_confirm';
      v_text := 'Are you sure you want to revoke the access token of @'
        || v_bot.username || '? A new token will be generated.';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Yes','callback_data','bf:confirm:revoke:'||p_bot),
        jsonb_build_object('text','No','callback_data','bf:info:'||p_bot)));
    when 'deletebot' then v_state := 'deletebot';
      v_text := 'Are you sure you want to delete @' || v_bot.username
        || '? Send ''Yes, I am totally sure.'' to confirm.';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Yes, I am totally sure.',
                           'callback_data','bf:confirm:deletebot:'||p_bot),
        jsonb_build_object('text','No','callback_data','bf:info:'||p_bot)));
    when 'transfer' then v_state := 'transfer_username';
      v_text := 'OK. Send me the username of the new owner of @'
        || v_bot.username || '.';
    when 'newgame' then v_state := 'newgame_title';
      v_text := 'OK. Send me the title of the new game for @'
        || v_bot.username || '.';
    when 'mygames', 'listgames', 'editgame', 'deletegame' then
      select string_agg('• ' || title || ' (' || short_name || ')', E'\n'
                        order by created_at) into v_list
        from public.bot_games where bot_id = p_bot;
      if v_list is null then
        v_text := '@' || v_bot.username || ' has no games yet. '
          || 'Send /newgame to create one.';
      else
        v_text := 'Games of @' || v_bot.username || ':' || E'\n\n' || v_list;
        select jsonb_agg(jsonb_build_array(jsonb_build_object(
                 'text', title,
                 'callback_data', 'bf:game:'
                   || case p_next when 'editgame' then 'edit'
                                  when 'deletegame' then 'delete'
                                  else 'info' end || ':' || id::text))
                 order by created_at) into v_rows
          from public.bot_games where bot_id = p_bot;
      end if;
    when 'newapp' then v_state := 'newapp_title';
      v_text := 'OK. Send me the title of the new web app for @'
        || v_bot.username || '.';
    when 'myapps', 'listapps', 'editapp', 'deleteapp' then
      select string_agg('• ' || title || ' (' || short_name || ')', E'\n'
                        order by created_at) into v_list
        from public.bot_apps where bot_id = p_bot;
      if v_list is null then
        v_text := '@' || v_bot.username || ' has no web apps yet. '
          || 'Send /newapp to create one.';
      else
        v_text := 'Web apps of @' || v_bot.username || ':' || E'\n\n' || v_list;
        select jsonb_agg(jsonb_build_array(jsonb_build_object(
                 'text', title,
                 'callback_data', 'bf:app:'
                   || case p_next when 'editapp' then 'edit'
                                  when 'deleteapp' then 'delete'
                                  else 'info' end || ':' || id::text))
                 order by created_at) into v_rows
          from public.bot_apps where bot_id = p_bot;
      end if;
    else
      v_text := 'Sorry, I don''t understand. Send /help for a list of commands.';
  end case;
  insert into public.botfather_sessions(user_id, state, bot_id, pending)
  values (p_user, v_state, p_bot, v_pending)
  on conflict (user_id) do update
    set state = excluded.state, bot_id = excluded.bot_id,
        pending = excluded.pending, updated_at = now();
  return jsonb_build_object('text', v_text, 'rows', v_rows);
end $function$;

-- ---------- creation / update helpers ----------
-- Username rule aligned with the original: 5-32 chars, ends in "bot".
create or replace function public.botfather_create_bot(p_name text, p_username text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_count int; v_token text; v_username text;
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  if exists (select 1 from public.profiles
              where id = auth.uid() and (is_banned or deleted_at is not null)) then
    raise exception 'account_banned';
  end if;
  v_username := lower(trim(both ' @' from coalesce(p_username, '')));
  if v_username !~ '^[a-z][a-z0-9_]{1,27}bot$' or v_username like '%\_\_%' then
    raise exception 'username_must_end_bot';
  end if;
  if char_length(trim(coalesce(p_name, ''))) not between 1 and 128 then
    raise exception 'name_required';
  end if;
  if v_username in ('botfather','telegram','support','admin','spaminfo')
     or exists (select 1 from public.bots where lower(username) = v_username)
     or exists (select 1 from public.profiles where lower(username) = v_username)
     or exists (select 1 from public.chats where lower(username) = v_username)
     or exists (select 1 from public.premium_usernames
                 where username = v_username) then
    raise exception 'username_taken';
  end if;
  select count(*) into v_count from public.bots
   where owner_id = auth.uid() and deleted_at is null;
  if v_count >= coalesce(public.limit_for('bots_owned', auth.uid()), 20) then
    raise exception 'bot_limit';
  end if;
  insert into public.bots(owner_id, username, display_name)
  values (auth.uid(), v_username, trim(p_name)) returning id into v_id;
  v_token := public.bot_mint_token(v_id);
  return jsonb_build_object('bot_id', v_id, 'username', v_username, 'token', v_token);
end $function$;

create or replace function public.botfather_update_bot(
  p_bot uuid, p_field text, p_value text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_bot public.bots%rowtype; v_cmds jsonb; v_line text; v_parts text[];
  v_cmd text;
begin
  select * into v_bot from public.bots
   where id = p_bot and owner_id = auth.uid() and deleted_at is null;
  if not found then raise exception 'bot_not_found_or_not_owner'; end if;
  if p_field = 'name' then
    if char_length(trim(p_value)) not between 1 and 64 then raise exception 'bad_name'; end if;
    update public.bots set display_name = trim(p_value) where id = p_bot;
  elsif p_field = 'description' then
    if char_length(p_value) > 512 then raise exception 'description_too_long'; end if;
    update public.bots set description = p_value where id = p_bot;
  elsif p_field = 'about' then
    if char_length(p_value) > 120 then raise exception 'about_too_long'; end if;
    update public.bots set about_text = p_value where id = p_bot;
  elsif p_field = 'photo_url' then
    if p_value is not null and p_value <> '' and p_value !~ '^https://' then
      raise exception 'photo_must_be_https';
    end if;
    update public.bots set photo_url = nullif(p_value, ''),
      photo_media = null where id = p_bot;
  elsif p_field = 'description_photo_url' then
    if p_value is not null and p_value <> '' and p_value !~ '^https://' then
      raise exception 'photo_must_be_https';
    end if;
    update public.bots set description_photo_url = nullif(p_value, ''),
      description_photo_media = null where id = p_bot;
  elsif p_field = 'inline_placeholder' then
    if char_length(p_value) > 64 then raise exception 'placeholder_too_long'; end if;
    update public.bots set inline_placeholder = p_value where id = p_bot;
  elsif p_field = 'domain' then
    if coalesce(p_value, '') <> ''
       and lower(p_value) !~ '^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$' then
      raise exception 'bad_domain';
    end if;
    update public.bots set domain = nullif(lower(p_value), '') where id = p_bot;
  elsif p_field = 'commands' then
    v_cmds := '[]'::jsonb;
    foreach v_line in array string_to_array(coalesce(p_value, ''), E'\n') loop
      v_line := trim(v_line);
      if v_line = '' then continue; end if;
      v_parts := regexp_split_to_array(v_line, '\s*-\s*');
      v_cmd := lower(trim(leading '/' from trim(v_parts[1])));
      v_cmd := split_part(v_cmd, '@', 1);
      if v_cmd !~ '^[a-z0-9_]{1,32}$'
         or coalesce(trim(v_parts[2]), '') = ''
         or char_length(trim(v_parts[2])) > 256 then
        raise exception 'bad_command_line';
      end if;
      if exists (select 1 from jsonb_array_elements(v_cmds) e
                  where e->>'command' = v_cmd) then
        raise exception 'bad_command_line';
      end if;
      v_cmds := v_cmds || jsonb_build_object('command', v_cmd,
        'description', trim(v_parts[2]), 'ephemeral', false);
    end loop;
    if jsonb_array_length(v_cmds) > 100 then raise exception 'too_many_commands'; end if;
    update public.bots set commands = v_cmds,
      commands_text = coalesce(p_value, '') where id = p_bot;
  else
    raise exception 'bad_field';
  end if;
  return (select jsonb_build_object('id', id, 'username', username,
      'display_name', display_name, 'description', description,
      'about_text', about_text, 'photo_url', photo_url, 'commands', commands)
    from public.bots where id = p_bot);
end $function$;

-- ---------- core state machine ----------
-- p_user is explicit (trigger/callback/wrapper resolve it); the legacy
-- helpers check auth.uid(), so the claim is pinned to p_user for this
-- transaction only. Never call this with a user you have not verified:
-- execute is revoked from authenticated below.
create or replace function public.botfather_handle_for(
  p_user uuid, p_chat uuid, p_message uuid, p_text text,
  p_kind text default 'text', p_media jsonb default '{}'::jsonb)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare
  v_bf public.bots%rowtype; v_sess public.botfather_sessions%rowtype;
  v_text text := trim(coalesce(p_text, ''));
  v_first text; v_cmd text := ''; v_arg text := ''; v_reply text;
  v_rows jsonb := null; v_bot public.bots%rowtype; v_res jsonb;
  v_msg uuid; v_code text := null; v_next text; v_list text; v_n int;
  v_target public.profiles%rowtype; v_id uuid;
  c_bot_cmds constant text[] := array[
    'setname','setdescription','setabouttext','setuserpic',
    'setdescriptionpic','setcommands','setinline','setinlinefeedback',
    'setjoingroups','setprivacy','setdomain','setmenubutton',
    'setpayments','token','revoke','deletebot','transfer',
    'newgame','mygames','listgames','editgame','deletegame',
    'newapp','myapps','listapps','editapp','deleteapp'];
begin
  select * into v_bf from public.bots where is_system;
  if v_bf.id is null then raise exception 'botfather_missing'; end if;
  if not exists (select 1 from public.chats c
                   join public.chat_members m on m.chat_id = c.id
                   where c.id = p_chat and c.bot_id = v_bf.id
                     and m.user_id = p_user) then
    raise exception 'not_botfather_chat';
  end if;
  if p_message is not null then
    insert into public.botfather_processed(message_id, user_id, chat_id)
    values (p_message, p_user, p_chat) on conflict do nothing;
    if not found then
      return jsonb_build_object('ok', true, 'already_processed', true);
    end if;
  end if;
  perform set_config('request.jwt.claim.sub', p_user::text, true);
  perform set_config('request.jwt.claims',
    jsonb_build_object('sub', p_user, 'role', 'authenticated')::text, true);

  if exists (select 1 from public.bot_blocks
              where user_id = p_user and bot_id = v_bf.id) then
    return jsonb_build_object('ok', true, 'blocked', true);
  end if;
  if not v_bf.is_active then
    v_msg := public.botfather_send(p_chat, v_bf.id,
      coalesce(nullif(v_bf.maintenance_message, ''),
               'BotFather is under maintenance. Please try again later.'));
    return jsonb_build_object('ok', true, 'message_id', v_msg);
  end if;
  if exists (select 1 from public.profiles
              where id = p_user and (is_banned or deleted_at is not null)) then
    v_msg := public.botfather_send(p_chat, v_bf.id,
      'Sorry, this account cannot use BotFather.');
    return jsonb_build_object('ok', true, 'message_id', v_msg);
  end if;

  insert into public.botfather_sessions(user_id) values (p_user)
  on conflict (user_id) do nothing;
  select * into v_sess from public.botfather_sessions
   where user_id = p_user for update;

  -- Normalise "/newbot@BotFather args" -> cmd=newbot, arg=args.
  -- A command addressed to another bot is not for BotFather.
  v_first := split_part(v_text, ' ', 1);
  if left(v_first, 1) = '/' then
    v_cmd := lower(split_part(substr(v_first, 2), '@', 1));
    if position('@' in v_first) > 0
       and lower(split_part(v_first, '@', 2)) not in
           ('botfather', lower(coalesce(v_bf.username, ''))) then
      v_cmd := '__other_bot__';
    end if;
    v_arg := trim(substr(v_text, length(v_first) + 1));
  end if;

  -- Photo input (original /setuserpic flow: send a photo, not a link).
  if coalesce(p_kind, 'text') in ('photo', 'image')
     or coalesce(p_media->>'mime', '') like 'image/%' then
    if v_sess.state in ('setuserpic', 'setdescriptionpic',
                        'newgame_photo', 'newapp_photo',
                        'editgame_photo', 'editapp_photo')
       and coalesce(p_media->>'path', '') <> '' then
      if v_sess.state = 'setuserpic' then
        update public.bots set photo_media = p_media, photo_url = null
         where id = v_sess.bot_id and owner_id = p_user;
        v_reply := 'Success! Profile photo updated. '
          || '/setdescriptionpic to change the description picture.';
      elsif v_sess.state = 'setdescriptionpic' then
        update public.bots set description_photo_media = p_media,
          description_photo_url = null
         where id = v_sess.bot_id and owner_id = p_user;
        v_reply := 'Success! Description picture updated.';
      elsif v_sess.state = 'newgame_photo' then
        update public.botfather_sessions set state = 'newgame_short',
          pending = pending || jsonb_build_object('photo_media', p_media),
          updated_at = now() where user_id = p_user;
        v_reply := 'Good. Now send me a short name for the game '
          || '(letters, digits and underscores, e.g. tetris).';
        v_msg := public.botfather_send(p_chat, v_bf.id, v_reply);
        return jsonb_build_object('ok', true, 'message_id', v_msg);
      elsif v_sess.state = 'newapp_photo' then
        update public.botfather_sessions set state = 'newapp_url',
          pending = pending || jsonb_build_object('photo_media', p_media),
          updated_at = now() where user_id = p_user;
        v_reply := 'Good. Now send me the URL of the web app (https://…).';
        v_msg := public.botfather_send(p_chat, v_bf.id, v_reply);
        return jsonb_build_object('ok', true, 'message_id', v_msg);
      elsif v_sess.state = 'editgame_photo' then
        update public.bot_games set photo_media = p_media, updated_at = now()
         where id = (v_sess.pending->>'game_id')::uuid;
        v_reply := 'Success! Game photo updated.';
      else
        update public.bot_apps set photo_media = p_media, updated_at = now()
         where id = (v_sess.pending->>'app_id')::uuid;
        v_reply := 'Success! Web app photo updated.';
      end if;
      update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
        updated_at = now() where user_id = p_user;
    else
      v_reply := 'Sorry, I don''t understand. Send /help for a list of commands.';
    end if;
    v_msg := public.botfather_send(p_chat, v_bf.id, v_reply);
    return jsonb_build_object('ok', true, 'message_id', v_msg);
  end if;

  if v_cmd = 'cancel' then
    update public.botfather_sessions set state = 'idle', bot_id = null,
      pending = '{}'::jsonb, updated_at = now() where user_id = p_user;
    v_reply := 'The command was cancelled. Anything else I can do for you? '
      || 'Send /help for a list of commands.';

  -- ----- awaiting-input states (plain text, or /empty) -----
  elsif v_sess.state = 'newbot_name' and v_cmd = '' then
    if char_length(v_text) not between 1 and 128 then
      v_reply := 'Sorry, that name is not accepted. Please send a name '
        || 'of up to 128 characters.';
    else
      update public.botfather_sessions set state = 'newbot_username',
        pending = jsonb_build_object('name', v_text), updated_at = now()
       where user_id = p_user;
      v_reply := 'Good. Now let''s choose a username for your bot. It must '
        || 'end in ''bot''. Like this, for example: TetrisBot or tetris_bot.';
    end if;

  elsif v_sess.state = 'newbot_username' and v_cmd = '' then
    begin
      v_res := public.botfather_create_bot(v_sess.pending->>'name',
        lower(trim(regexp_replace(v_text, '^https?://t\.me/', '', 'i'), '@')));
      update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
        bot_id = (v_res->>'bot_id')::uuid, updated_at = now()
       where user_id = p_user;
      v_code := v_res->>'token';
      v_reply := 'Done! Congratulations on your new bot. You will find it at @'
        || (v_res->>'username') || E'.\n\nUse this token to access the HTTP API:'
        || E'\n' || v_code || E'\n\nKeep your token secure and store it '
        || 'safely, it can be used by anyone to control your bot. If '
        || 'necessary, you can revoke it with /revoke.' || E'\n\n'
        || 'For a description of the Bot API, see the manual.';
      v_rows := public.botfather_menu_rows((v_res->>'bot_id')::uuid, 'main');
    exception when others then
      v_reply := case
        when sqlerrm like '%username_taken%' then
          'Sorry, this username is already taken. Please try something different.'
        when sqlerrm like '%username_must_end_bot%' then
          'Sorry, the username must be 5-32 characters and end in ''bot''. Please try again.'
        when sqlerrm like '%bot_limit%' then
          'Sorry, you have reached the limit of bots you can create.'
        when sqlerrm like '%name_required%' then
          'Sorry, that name is not accepted. Send /cancel and start again with /newbot.'
        else 'Sorry, something went wrong. Please try again.' end;
    end;

  elsif v_sess.state = 'select_bot' and v_cmd = '' then
    select * into v_bot from public.bots
     where owner_id = p_user and deleted_at is null
       and lower(username) = lower(trim(
         regexp_replace(v_text, '^https?://t\.me/', '', 'i'), '@'));
    if not found then
      v_reply := 'I don''t see that bot in your list. '
        || 'Choose one from the list below or send /mybots.';
      v_rows := public.botfather_bot_rows(p_user,
        coalesce(v_sess.pending->>'next', 'info'));
    else
      v_res := public.botfather_apply_next(p_user,
        coalesce(v_sess.pending->>'next', 'info'), v_bot.id);
      v_reply := v_res->>'text'; v_rows := v_res->'rows';
    end if;

  elsif v_sess.state in ('setname','setdescription','setabouttext',
                         'setuserpic','setdescriptionpic','setcommands',
                         'setinline','setdomain')
        and (v_cmd = '' or v_cmd = 'empty') then
    begin
      if v_cmd = 'empty' then
        if v_sess.state = 'setinline' then
          perform public.botfather_update_bot(v_sess.bot_id,
            'inline_placeholder', '');
          perform public.botfather_set_bot_option(v_sess.bot_id, 'inline', false);
          v_reply := 'Inline mode is now disabled for your bot.';
        elsif v_sess.state = 'setuserpic' then
          update public.bots set photo_url = null, photo_media = null
           where id = v_sess.bot_id and owner_id = p_user;
          v_reply := 'Success! Profile photo removed.';
        elsif v_sess.state = 'setdescriptionpic' then
          update public.bots set description_photo_url = null,
            description_photo_media = null
           where id = v_sess.bot_id and owner_id = p_user;
          v_reply := 'Success! Description picture removed.';
        elsif v_sess.state = 'setcommands' then
          perform public.botfather_update_bot(v_sess.bot_id, 'commands', '');
          v_reply := 'Success! The command list is now empty.';
        elsif v_sess.state = 'setdomain' then
          perform public.botfather_update_bot(v_sess.bot_id, 'domain', '');
          v_reply := 'Success! Domain unlinked.';
        elsif v_sess.state = 'setdescription' then
          perform public.botfather_update_bot(v_sess.bot_id, 'description', '');
          v_reply := 'Success! Description cleared.';
        elsif v_sess.state = 'setabouttext' then
          perform public.botfather_update_bot(v_sess.bot_id, 'about', '');
          v_reply := 'Success! About text cleared.';
        else
          v_reply := 'Sorry, that was not accepted. Please try again or /cancel.';
        end if;
      else
        perform public.botfather_update_bot(v_sess.bot_id,
          case v_sess.state when 'setname' then 'name'
                            when 'setdescription' then 'description'
                            when 'setabouttext' then 'about'
                            when 'setuserpic' then 'photo_url'
                            when 'setdescriptionpic' then 'description_photo_url'
                            when 'setcommands' then 'commands'
                            when 'setdomain' then 'domain'
                            else 'inline_placeholder' end,
          v_text);
        if v_sess.state = 'setinline' then
          perform public.botfather_set_bot_option(v_sess.bot_id, 'inline', true);
        end if;
        v_reply := 'Success! Your bot has been updated.';
      end if;
      update public.botfather_sessions set state = 'idle',
        pending = '{}'::jsonb, updated_at = now() where user_id = p_user;
      if v_sess.bot_id is not null then
        v_rows := public.botfather_menu_rows(v_sess.bot_id, 'main');
      end if;
    exception when others then
      v_reply := case
        when sqlerrm like '%bad_command_line%' then
          'Sorry, that command list is not valid. Use one command per line: '
          || 'command - Description. Please try again or /cancel.'
        when sqlerrm like '%too_long%' or sqlerrm like '%bad_name%' then
          'Sorry, that text is too long. Please try again or /cancel.'
        when sqlerrm like '%photo_must_be_https%' then
          'Sorry, please send a photo, or an https:// link to one.'
        when sqlerrm like '%bad_domain%' then
          'Sorry, that domain is not valid. Please try again or /cancel.'
        else 'Sorry, that was not accepted. Please try again or /cancel.' end;
    end;

  elsif v_sess.state in ('setjoingroups','setprivacy') and v_cmd = '' then
    if lower(v_text) in ('enable','enabled','yes','on','disable','disabled','no','off') then
      perform public.botfather_set_bot_option(v_sess.bot_id,
        case v_sess.state when 'setjoingroups' then 'joingroups' else 'privacy' end,
        lower(v_text) in ('enable','enabled','yes','on'));
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Success! ' || case v_sess.state
        when 'setjoingroups' then 'Group joining is now '
        else 'Privacy mode is now ' end
        || case when lower(v_text) in ('enable','enabled','yes','on')
                then 'enabled.' else 'disabled.' end;
      v_rows := public.botfather_menu_rows(v_sess.bot_id, 'settings');
    else
      v_reply := 'Please send Enable or Disable, or /cancel.';
    end if;

  elsif v_sess.state = 'setinlinefeedback' and v_cmd = '' then
    if trim(v_text, '% ') ~ '^[0-9]+$'
       and trim(v_text, '% ')::int in (0,1,5,10,25,50,100) then
      update public.bots set inline_feedback_percent = trim(v_text, '% ')::int
       where id = v_sess.bot_id and owner_id = p_user;
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Success! Inline feedback is now '
        || case when trim(v_text, '% ')::int = 0 then 'disabled.'
                else 'enabled for ' || trim(v_text, '% ') || '% of queries.' end;
      v_rows := public.botfather_menu_rows(v_sess.bot_id, 'settings');
    else
      v_reply := 'Please choose Disabled, 1%, 5%, 10%, 25%, 50% or 100%, or /cancel.';
    end if;

  elsif v_sess.state = 'setmenubutton_text'
        and (v_cmd = '' or v_cmd in ('empty','commands')) then
    if v_cmd = 'empty' then
      update public.bots set menu_button = '{"type":"default"}'::jsonb
       where id = v_sess.bot_id and owner_id = p_user;
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Success! The default menu button is restored.';
    elsif v_cmd = 'commands' then
      update public.bots set menu_button = '{"type":"commands"}'::jsonb
       where id = v_sess.bot_id and owner_id = p_user;
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Success! The menu button now shows the command list.';
    elsif char_length(v_text) between 1 and 64 then
      update public.botfather_sessions set state = 'setmenubutton_url',
        pending = jsonb_build_object('text', v_text), updated_at = now()
       where user_id = p_user;
      v_reply := 'Good. Now send me the URL the button should open (https://…).';
    else
      v_reply := 'Sorry, the button text must be 1-64 characters.';
    end if;

  elsif v_sess.state = 'setmenubutton_url' and v_cmd = '' then
    if v_text like 'https://%' then
      update public.bots set menu_button = jsonb_build_object(
        'type', 'web_app', 'text', v_sess.pending->>'text', 'url', v_text)
       where id = v_sess.bot_id and owner_id = p_user;
      update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
        updated_at = now() where user_id = p_user;
      v_reply := 'Success! Menu button updated.';
    else
      v_reply := 'Sorry, the URL must start with https://. Please try again or /cancel.';
    end if;

  elsif v_sess.state = 'setpayments' and v_cmd = '' then
    if char_length(v_text) between 8 and 512 then
      update public.bots set payments_provider = 'custom',
        payments_token_hash = public.hash_secret(v_text)
       where id = v_sess.bot_id and owner_id = p_user;
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Success! The payment provider token was saved (hash only). '
        || 'Payments will work once checkout is enabled for this bot.';
    else
      v_reply := 'Sorry, that provider token is not valid. Please try again or /cancel.';
    end if;

  elsif v_sess.state in ('token_confirm','revoke_confirm') and v_cmd = '' then
    if lower(v_text) in ('yes','y','confirm') then
      v_res := public.botfather_revoke_token(v_sess.bot_id);
      v_code := v_res->>'token';
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Done! The old token is revoked. Use this new token to '
        || 'access the HTTP API:' || E'\n' || v_code
        || E'\n\nKeep your token secure and store it safely.';
    else
      update public.botfather_sessions set state = 'idle', updated_at = now()
       where user_id = p_user;
      v_reply := 'Cancelled. The token was not changed.';
    end if;

  elsif v_sess.state = 'deletebot' and v_cmd = '' then
    if v_text = 'Yes, I am totally sure.' then
      perform public.botfather_delete_bot(v_sess.bot_id);
      update public.botfather_sessions set state = 'idle', bot_id = null,
        updated_at = now() where user_id = p_user;
      v_reply := 'Done! The bot has been deleted.';
    else
      v_reply := 'Send ''Yes, I am totally sure.'' to confirm, or /cancel.';
    end if;

  elsif v_sess.state = 'transfer_username' and v_cmd = '' then
    select * into v_target from public.profiles
     where lower(username) = lower(trim(v_text, '@'))
       and deleted_at is null and not is_banned;
    if not found or v_target.id = p_user then
      v_reply := 'Sorry, I don''t see that user. Send the username of the '
        || 'new owner, or /cancel.';
    else
      update public.botfather_sessions set state = 'transfer_confirm',
        pending = jsonb_build_object('to_user', v_target.id,
                                     'to_username', v_target.username),
        updated_at = now() where user_id = p_user;
      select username into v_list from public.bots where id = v_sess.bot_id;
      v_reply := 'Are you sure you want to transfer @' || v_list
        || ' to @' || v_target.username || '? Send Yes to confirm.';
      v_rows := jsonb_build_array(jsonb_build_array(
        jsonb_build_object('text','Yes','callback_data',
          'bf:confirm:transfer:' || v_sess.bot_id),
        jsonb_build_object('text','No','callback_data',
          'bf:info:' || v_sess.bot_id)));
    end if;

  elsif v_sess.state = 'transfer_confirm' and v_cmd = '' then
    if lower(v_text) in ('yes','y','confirm') then
      select count(*) into v_n from public.bots
       where owner_id = (v_sess.pending->>'to_user')::uuid
         and deleted_at is null;
      if v_n >= coalesce(public.limit_for('bots_owned',
                    (v_sess.pending->>'to_user')::uuid), 20) then
        v_reply := 'Sorry, the new owner has reached the bot limit.';
      else
        update public.bots set owner_id = (v_sess.pending->>'to_user')::uuid
         where id = v_sess.bot_id and owner_id = p_user;
        v_reply := 'Done! The bot now belongs to @'
          || (v_sess.pending->>'to_username') || '.';
      end if;
    else
      v_reply := 'Cancelled. Ownership was not changed.';
    end if;
    update public.botfather_sessions set state = 'idle', bot_id = null,
      pending = '{}'::jsonb, updated_at = now() where user_id = p_user;

  -- ----- games / web apps creation -----
  elsif v_sess.state in ('newgame_title','newapp_title') and v_cmd = '' then
    update public.botfather_sessions
       set state = replace(v_sess.state, '_title', '_description'),
           pending = jsonb_build_object('title', v_text), updated_at = now()
     where user_id = p_user;
    v_reply := 'Good. Now send me a description.';
  elsif v_sess.state in ('newgame_description','newapp_description')
        and v_cmd = '' then
    update public.botfather_sessions
       set state = replace(v_sess.state, '_description', '_photo'),
           pending = pending || jsonb_build_object('description', v_text),
           updated_at = now() where user_id = p_user;
    v_reply := 'Good. Now send me a photo (640×360), or send /empty to skip.';
  elsif v_sess.state in ('newgame_photo','newapp_photo') and v_cmd = 'empty' then
    if v_sess.state = 'newgame_photo' then
      update public.botfather_sessions set state = 'newgame_short',
        updated_at = now() where user_id = p_user;
      v_reply := 'Good. Now send me a short name for the game '
        || '(letters, digits and underscores, e.g. tetris).';
    else
      update public.botfather_sessions set state = 'newapp_url',
        updated_at = now() where user_id = p_user;
      v_reply := 'Good. Now send me the URL of the web app (https://…).';
    end if;
  elsif v_sess.state = 'newapp_url' and v_cmd = '' then
    if v_text like 'https://%' then
      update public.botfather_sessions set state = 'newapp_short',
        pending = pending || jsonb_build_object('url', v_text),
        updated_at = now() where user_id = p_user;
      v_reply := 'Good. Now send me a short name for the web app '
        || '(letters, digits and underscores, e.g. myapp).';
    else
      v_reply := 'Sorry, the URL must start with https://. Please try again or /cancel.';
    end if;
  elsif v_sess.state in ('newgame_short','newapp_short') and v_cmd = '' then
    if lower(trim(v_text)) !~ '^[a-z][a-z0-9_]{2,31}$' then
      v_reply := 'Sorry, the short name must be 3-32 characters: letters, '
        || 'digits and underscores, starting with a letter.';
    else
      begin
        if v_sess.state = 'newgame_short' then
          insert into public.bot_games(bot_id, short_name, title, description,
                                       photo_media)
          values (v_sess.bot_id, lower(trim(v_text)),
                  v_sess.pending->>'title', v_sess.pending->>'description',
                  v_sess.pending->'photo_media') returning id into v_id;
          v_reply := 'Done! The game '' ' || (v_sess.pending->>'title')
            || ' '' was created with short name ' || lower(trim(v_text)) || '.';
        else
          insert into public.bot_apps(bot_id, short_name, title, description,
                                      url, photo_media)
          values (v_sess.bot_id, lower(trim(v_text)),
                  v_sess.pending->>'title', v_sess.pending->>'description',
                  v_sess.pending->>'url', v_sess.pending->'photo_media')
          returning id into v_id;
          v_reply := 'Done! The web app '' ' || (v_sess.pending->>'title')
            || ' '' was created with short name ' || lower(trim(v_text)) || '.';
        end if;
        update public.botfather_sessions set state = 'idle',
          pending = '{}'::jsonb, updated_at = now() where user_id = p_user;
      exception when unique_violation then
        v_reply := 'Sorry, that short name is already used for this bot. '
          || 'Please try another one.';
      end;
    end if;
  elsif v_sess.state in ('editgame_title','editapp_title') and v_cmd = '' then
    if v_sess.state = 'editgame_title' then
      update public.bot_games set title = v_text, updated_at = now()
       where id = (v_sess.pending->>'game_id')::uuid;
    else
      update public.bot_apps set title = v_text, updated_at = now()
       where id = (v_sess.pending->>'app_id')::uuid;
    end if;
    update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
      updated_at = now() where user_id = p_user;
    v_reply := 'Success! Title updated.';
  elsif v_sess.state in ('editgame_description','editapp_description')
        and v_cmd = '' then
    if v_sess.state = 'editgame_description' then
      update public.bot_games set description = v_text, updated_at = now()
       where id = (v_sess.pending->>'game_id')::uuid;
    else
      update public.bot_apps set description = v_text, updated_at = now()
       where id = (v_sess.pending->>'app_id')::uuid;
    end if;
    update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
      updated_at = now() where user_id = p_user;
    v_reply := 'Success! Description updated.';
  elsif v_sess.state = 'editapp_url' and v_cmd = '' then
    if v_text like 'https://%' then
      update public.bot_apps set url = v_text, updated_at = now()
       where id = (v_sess.pending->>'app_id')::uuid;
      update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
        updated_at = now() where user_id = p_user;
      v_reply := 'Success! URL updated.';
    else
      v_reply := 'Sorry, the URL must start with https://. Please try again or /cancel.';
    end if;

  -- ----- commands -----
  elsif v_cmd = 'privacy' then
    v_reply := coalesce(nullif(v_bf.privacy_text, ''),
      'This bot only uses your account to create and manage '
      || 'your bots. Bot tokens are stored hashed and shown once.');
  elsif v_cmd in ('start','help') then
    if v_cmd = 'start' and v_arg <> '' then
      -- Deep-link payloads: <bot>, <bot>-intro, <bot>-commands,
      -- deletebot, newbot, mybots, ... (original t.me/BotFather?start=)
      v_next := lower(v_arg);
      if v_next in ('newbot','mybots','mygames','myapps') then
        v_cmd := v_next; v_arg := '';
      elsif v_next = 'deletebot' then
        v_cmd := 'deletebot'; v_arg := '';
      else
        select * into v_bot from public.bots
         where owner_id = p_user and deleted_at is null
           and lower(username) = split_part(v_next, '-', 1);
        if found then
          v_res := public.botfather_apply_next(p_user,
            case when v_next like '%-intro' then 'setdescription'
                 when v_next like '%-commands' then 'setcommands'
                 when v_next like '%-about' then 'setabouttext'
                 else 'info' end, v_bot.id);
          v_reply := v_res->>'text'; v_rows := v_res->'rows';
          v_msg := public.botfather_send(p_chat, v_bf.id, v_reply, v_rows);
          return jsonb_build_object('ok', true, 'message_id', v_msg);
        end if;
      end if;
    end if;
    if v_cmd in ('start','help') then
      update public.botfather_sessions set state = 'idle', pending = '{}'::jsonb,
        updated_at = now() where user_id = p_user;
      v_reply := coalesce(nullif(v_bf.welcome_message, ''),
          'I can help you create and manage Telegram bots.')
        || E'\n\n' || public.botfather_help_text();
    end if;
  end if;

  if v_reply is null and v_cmd = 'newbot' then
    update public.botfather_sessions set state = 'newbot_name', bot_id = null,
      pending = '{}'::jsonb, updated_at = now() where user_id = p_user;
    v_reply := 'Alright, a new bot. How are we going to call it? '
      || 'Please choose a name for your bot.';
  elsif v_reply is null and v_cmd = 'mybots' then
    select count(*) into v_n from public.bots
     where owner_id = p_user and deleted_at is null;
    if v_n = 0 then
      v_reply := 'You don''t have any bots yet. Send /newbot to create one.';
    elsif v_arg <> '' then
      select * into v_bot from public.bots
       where owner_id = p_user and deleted_at is null
         and lower(username) = lower(trim(v_arg, '@'));
      if found then
        v_res := public.botfather_apply_next(p_user, 'info', v_bot.id);
        v_reply := v_res->>'text'; v_rows := v_res->'rows';
      else
        v_reply := 'I don''t see that bot in your list. Send /mybots.';
      end if;
    else
      update public.botfather_sessions set state = 'select_bot',
        pending = jsonb_build_object('next', 'info'), updated_at = now()
       where user_id = p_user;
      select string_agg('@' || username || ' - ' || display_name, E'\n'
                        order by created_at) into v_list
        from public.bots where owner_id = p_user and deleted_at is null;
      v_reply := 'Choose a bot from the list below:' || E'\n\n' || v_list;
      v_rows := public.botfather_bot_rows(p_user, 'info');
    end if;
  elsif v_reply is null and v_cmd = any (c_bot_cmds) then
    -- Manual username ("/token @mybot", "/setprivacy @mybot enable")
    -- or select-from-list when no username is given.
    v_next := v_cmd;
    select * into v_bot from public.bots
     where owner_id = p_user and deleted_at is null
       and lower(username) = lower(trim(split_part(v_arg, ' ', 1), '@'));
    if v_arg <> '' and found then
      if v_cmd in ('setjoingroups','setprivacy')
         and lower(split_part(v_arg, ' ', 2)) in ('enable','disable') then
        perform public.botfather_set_bot_option(v_bot.id,
          case v_cmd when 'setjoingroups' then 'joingroups' else 'privacy' end,
          lower(split_part(v_arg, ' ', 2)) = 'enable');
        v_reply := 'Success! @' || v_bot.username || ' updated: ' || v_cmd
          || ' is now ' || lower(split_part(v_arg, ' ', 2)) || 'd.';
        v_rows := public.botfather_menu_rows(v_bot.id, 'settings');
      else
        v_res := public.botfather_apply_next(p_user, v_next, v_bot.id);
        v_reply := v_res->>'text'; v_rows := v_res->'rows';
      end if;
    elsif v_arg <> '' and split_part(v_arg, ' ', 1) like '@%' then
      v_reply := 'I don''t see that bot in your list. Send /mybots to see your bots.';
    else
      select count(*) into v_n from public.bots
       where owner_id = p_user and deleted_at is null;
      if v_n = 0 then
        v_reply := 'You don''t have any bots yet. Send /newbot to create one.';
      else
        update public.botfather_sessions set state = 'select_bot',
          pending = jsonb_build_object('next', v_next), updated_at = now()
         where user_id = p_user;
        select string_agg('@' || username, E'\n' order by created_at)
          into v_list from public.bots
         where owner_id = p_user and deleted_at is null;
        v_reply := 'Choose a bot from the list below:' || E'\n\n' || v_list;
        v_rows := public.botfather_bot_rows(p_user, v_next);
      end if;
    end if;
  elsif v_reply is null then
    v_reply := 'Sorry, I don''t understand. Send /help for a list of commands.';
  end if;

  v_msg := public.botfather_send(p_chat, v_bf.id, v_reply, v_rows, null, v_code);
  return jsonb_build_object('ok', true, 'message_id', v_msg);
end $function$;

-- ---------- inline button taps ----------
create or replace function public.botfather_callback(
  p_chat uuid, p_message uuid, p_data text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare
  v_user uuid := auth.uid(); v_bf public.bots%rowtype;
  v_parts text[] := string_to_array(coalesce(p_data, ''), ':');
  v_action text; v_bot_id uuid; v_res jsonb; v_text text; v_rows jsonb;
  v_code text := null; v_msg uuid; v_edit boolean := true;
  v_sess public.botfather_sessions%rowtype; v_game public.bot_games%rowtype;
  v_app public.bot_apps%rowtype;
begin
  if v_user is null then raise exception 'auth_required'; end if;
  select * into v_bf from public.bots where is_system;
  if not exists (select 1 from public.chats c
                   join public.chat_members m on m.chat_id = c.id
                   where c.id = p_chat and c.bot_id = v_bf.id
                     and m.user_id = v_user) then
    raise exception 'not_botfather_chat';
  end if;
  if v_parts[1] is distinct from 'bf' then
    return jsonb_build_object('ok', false, 'answer', '');
  end if;
  v_action := v_parts[2];
  insert into public.botfather_sessions(user_id) values (v_user)
  on conflict (user_id) do nothing;
  select * into v_sess from public.botfather_sessions
   where user_id = v_user for update;

  if v_action = 'mybots' then
    v_text := 'Choose a bot from the list below:';
    v_rows := public.botfather_bot_rows(v_user, 'info');
    if jsonb_array_length(v_rows) = 0 then
      v_text := 'You don''t have any bots yet. Send /newbot to create one.';
      v_rows := null;
    end if;
    update public.botfather_sessions set state = 'select_bot',
      pending = jsonb_build_object('next', 'info'), updated_at = now()
     where user_id = v_user;
  elsif v_action = 'sel' then
    v_bot_id := v_parts[4]::uuid;
    v_res := public.botfather_apply_next(v_user, v_parts[3], v_bot_id);
    v_text := v_res->>'text'; v_rows := v_res->'rows';
  elsif v_action in ('info','edit','settings') then
    v_bot_id := v_parts[3]::uuid;
    v_res := public.botfather_apply_next(v_user, v_action, v_bot_id);
    v_text := v_res->>'text'; v_rows := v_res->'rows';
  elsif v_action = 'do' then
    v_bot_id := v_parts[4]::uuid;
    v_res := public.botfather_apply_next(v_user, v_parts[3], v_bot_id);
    v_text := v_res->>'text'; v_rows := v_res->'rows'; v_edit := false;
  elsif v_action = 'opt' then
    -- bf:opt:<feedback|joingroups|privacy>:<value>:<bot>
    v_bot_id := v_parts[5]::uuid;
    if not exists (select 1 from public.bots
                    where id = v_bot_id and owner_id = v_user
                      and deleted_at is null) then
      return jsonb_build_object('ok', false, 'answer', 'Bot not found.');
    end if;
    if v_parts[3] = 'feedback' then
      update public.bots
         set inline_feedback_percent = v_parts[4]::int where id = v_bot_id;
    else
      perform public.botfather_set_bot_option(v_bot_id,
        case v_parts[3] when 'joingroups' then 'joingroups' else 'privacy' end,
        v_parts[4] = 'enable');
    end if;
    update public.botfather_sessions set state = 'idle', bot_id = v_bot_id,
      pending = '{}'::jsonb, updated_at = now() where user_id = v_user;
    v_res := public.botfather_apply_next(v_user, 'settings', v_bot_id);
    v_text := 'Success! ' || (v_res->>'text'); v_rows := v_res->'rows';
  elsif v_action = 'confirm' then
    v_bot_id := v_parts[4]::uuid;
    if not exists (select 1 from public.bots
                    where id = v_bot_id and owner_id = v_user
                      and deleted_at is null) then
      return jsonb_build_object('ok', false, 'answer', 'Bot not found.');
    end if;
    v_edit := false;
    if v_parts[3] in ('token','revoke') then
      v_res := public.botfather_revoke_token(v_bot_id);
      v_code := v_res->>'token';
      v_text := 'Done! The old token is revoked. Use this new token to '
        || 'access the HTTP API:' || E'\n' || v_code
        || E'\n\nKeep your token secure and store it safely.';
    elsif v_parts[3] = 'deletebot' then
      perform public.botfather_delete_bot(v_bot_id);
      v_text := 'Done! The bot has been deleted.';
      v_bot_id := null;
    elsif v_parts[3] = 'transfer' then
      if v_sess.state = 'transfer_confirm'
         and v_sess.bot_id = v_bot_id then
        update public.bots
           set owner_id = (v_sess.pending->>'to_user')::uuid
         where id = v_bot_id and owner_id = v_user;
        v_text := 'Done! The bot now belongs to @'
          || (v_sess.pending->>'to_username') || '.';
        v_bot_id := null;
      else
        v_text := 'This transfer is no longer pending. Send /mybots.';
      end if;
    else
      v_text := 'Sorry, I don''t understand. Send /help.';
    end if;
    update public.botfather_sessions set state = 'idle', bot_id = v_bot_id,
      pending = '{}'::jsonb, updated_at = now() where user_id = v_user;
  elsif v_action in ('game','app') then
    -- bf:game:<info|edit|delete>:<id> ; edit opens a small menu via text
    if v_action = 'game' then
      select * into v_game from public.bot_games g
       where g.id = v_parts[4]::uuid
         and exists (select 1 from public.bots b
                      where b.id = g.bot_id and b.owner_id = v_user);
      if not found then
        return jsonb_build_object('ok', false, 'answer', 'Game not found.');
      end if;
      if v_parts[3] = 'delete' then
        delete from public.bot_games where id = v_game.id;
        v_text := 'Done! The game has been deleted.';
      elsif v_parts[3] = 'edit' then
        update public.botfather_sessions set state = 'editgame_title',
          bot_id = v_game.bot_id,
          pending = jsonb_build_object('game_id', v_game.id),
          updated_at = now() where user_id = v_user;
        v_text := 'Send me the new title for the game '' ' || v_game.title
          || ' '', or /cancel. (Description and photo: /editgame again '
          || 'afterwards is not needed — send the title first.)';
        v_edit := false;
      else
        v_text := 'Game: ' || v_game.title || E'\nShort name: '
          || v_game.short_name || E'\nDescription: '
          || coalesce(nullif(v_game.description, ''), '—');
      end if;
    else
      select * into v_app from public.bot_apps a
       where a.id = v_parts[4]::uuid
         and exists (select 1 from public.bots b
                      where b.id = a.bot_id and b.owner_id = v_user);
      if not found then
        return jsonb_build_object('ok', false, 'answer', 'Web app not found.');
      end if;
      if v_parts[3] = 'delete' then
        delete from public.bot_apps where id = v_app.id;
        v_text := 'Done! The web app has been deleted.';
      elsif v_parts[3] = 'edit' then
        update public.botfather_sessions set state = 'editapp_title',
          bot_id = v_app.bot_id,
          pending = jsonb_build_object('app_id', v_app.id),
          updated_at = now() where user_id = v_user;
        v_text := 'Send me the new title for the web app '' ' || v_app.title
          || ' '', or /cancel.';
        v_edit := false;
      else
        v_text := 'Web app: ' || v_app.title || E'\nShort name: '
          || v_app.short_name || E'\nURL: ' || v_app.url
          || E'\nDescription: '
          || coalesce(nullif(v_app.description, ''), '—');
      end if;
    end if;
  else
    return jsonb_build_object('ok', false, 'answer', '');
  end if;

  v_msg := public.botfather_send(p_chat, v_bf.id, v_text, v_rows,
    case when v_edit then p_message else null end, v_code);
  return jsonb_build_object('ok', true, 'message_id', v_msg, 'answer', '');
exception when invalid_text_representation then
  return jsonb_build_object('ok', false, 'answer', '');
end $function$;

-- ---------- trigger: the reliable server invocation ----------
create or replace function public.botfather_on_message()
returns trigger language plpgsql security definer set search_path to 'public'
as $function$
declare v_bf_id uuid;
begin
  if new.sender_id is null or new.sender_bot_id is not null
     or new.deleted_at is not null or new.scheduled_at is not null then
    return new;
  end if;
  select b.id into v_bf_id from public.bots b
    join public.chats c on c.bot_id = b.id
   where c.id = new.chat_id and b.is_system;
  if v_bf_id is null then return new; end if;
  begin
    perform public.botfather_handle_for(new.sender_id, new.chat_id, new.id,
      new.text, new.kind, coalesce(new.media, '{}'::jsonb));
  exception when others then
    -- A BotFather failure must never fail the user's own message insert.
    -- Nothing is logged here: the text may contain a provider token.
    begin
      perform public.botfather_send(new.chat_id, v_bf_id,
        'Sorry, something went wrong. Please try again or send /cancel.');
    exception when others then null;
    end;
  end;
  return new;
end $function$;

drop trigger if exists messages_botfather_reply on public.messages;
create trigger messages_botfather_reply
  after insert on public.messages
  for each row execute function public.botfather_on_message();

-- Legacy client RPC (pre-v42 builds called this after send). The trigger
-- already replied; deduplicate against the just-inserted user message
-- so old clients do not get a double reply. New clients do not call it.
create or replace function public.botfather_handle(p_chat uuid, p_text text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_msg uuid;
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  select m.id into v_msg from public.messages m
    join public.botfather_processed p on p.message_id = m.id
   where m.chat_id = p_chat and m.sender_id = auth.uid()
     and m.text = coalesce(p_text, '')
     and m.created_at > now() - interval '30 seconds'
   order by m.created_at desc limit 1;
  if v_msg is not null then
    return jsonb_build_object('ok', true, 'already_processed', true);
  end if;
  return public.botfather_handle_for(auth.uid(), p_chat, null, p_text);
end $function$;

-- ---------- grants ----------
revoke execute on function public.botfather_handle_for(uuid, uuid, uuid, text, text, jsonb)
  from public, anon, authenticated;
revoke execute on function public.botfather_send(uuid, uuid, text, jsonb, uuid, text)
  from public, anon, authenticated;
revoke execute on function public.botfather_apply_next(uuid, text, uuid)
  from public, anon, authenticated;
revoke execute on function public.botfather_bot_rows(uuid, text)
  from public, anon, authenticated;
revoke execute on function public.botfather_menu_rows(uuid, text)
  from public, anon, authenticated;
revoke execute on function public.botfather_info_text(uuid)
  from public, anon, authenticated;
revoke execute on function public.botfather_on_message()
  from public, anon, authenticated;
grant execute on function public.botfather_handle_for(uuid, uuid, uuid, text, text, jsonb)
  to service_role;
grant execute on function public.botfather_callback(uuid, uuid, text)
  to authenticated;
grant execute on function public.botfather_handle(uuid, text)
  to authenticated;

-- Provider token hash must never reach clients either.
revoke select (payments_token_hash), insert (payments_token_hash),
       update (payments_token_hash) on public.bots from anon, authenticated;
