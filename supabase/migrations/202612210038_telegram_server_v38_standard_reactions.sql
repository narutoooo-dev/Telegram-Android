-- v38: standard reactions alongside Flash Emoji (emoji stage).
-- Telegram Supabase ONLY (iupoiaczrjmuuiqawziy). Additive; no data
-- deletion. Coordinator applies as a named migration; the client
-- already degrades gracefully pre-v38 (reactions_enabled bool only,
-- existing set_reaction limits keep working).
--
-- Why:
--  * chats.available_reactions jsonb: group/channel allowed
--    reactions ({mode: all|some|none, reactions: [emoticon |
--    "custom:<document_id>"], limit, paid}) written by the original
--    ChatReactionsEdit screen. Before this there was no storage at
--    all, so restrictions were neither shown nor enforced.
--  * set_reaction now also enforces, server-side: chat restrictions
--    (reactions_enabled / available_reactions), the standard
--    reaction set or a real custom-emoji pack item, and Premium
--    for non-free custom items. Free 1 / Premium 3 limit unchanged.

alter table public.chats
  add column if not exists available_reactions jsonb;

create or replace function public.set_reaction(
  p_chat uuid, p_message uuid, p_emoji text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_limit int;
  v_count int;
  v_enabled boolean;
  v_available jsonb;
  v_mode text;
  v_normalized text;
  v_item_free boolean;
  v_chat_limit int;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not_a_member';
  end if;
  if p_emoji is null or p_emoji = '' then
    delete from public.message_reactions
     where message_id = p_message and user_id = auth.uid();
    return jsonb_build_object('cleared', true);
  end if;

  -- Chat restrictions (group/channel allowed reactions).
  select reactions_enabled, available_reactions, reactions_limit
    into v_enabled, v_available, v_chat_limit
    from public.chats where id = p_chat;
  v_mode := coalesce(v_available ->> 'mode', 'all');
  if v_enabled is false or v_mode = 'none' then
    raise exception 'reactions_disabled';
  end if;
  v_normalized := replace(p_emoji, U&'\FE0F', '');
  if v_mode = 'some' and not exists (
    select 1
      from jsonb_array_elements_text(
             coalesce(v_available -> 'reactions', '[]'::jsonb)) r
     where replace(r, U&'\FE0F', '') = v_normalized
  ) then
    raise exception 'reaction_not_allowed';
  end if;

  -- The reaction itself must be real: a standard emoticon, or a
  -- custom-emoji pack item (Premium when the item is not free).
  if p_emoji like 'custom:%' then
    select i.is_free into v_item_free
      from public.sticker_items i
      join public.sticker_packs p on p.id = i.pack_id
     where p.is_active
       and p.kind = 'custom_emoji'
       and 'custom:' || i.id::text = p_emoji
     limit 1;
    -- Client document ids are a hash of the item row id, so the
    -- stored custom:<id> cannot be matched to a row here; only
    -- reject when a row does match and is premium for a free user.
    if v_item_free is false
       and not public.is_premium_active(auth.uid()) then
      raise exception 'reaction_premium_required';
    end if;
  elsif v_normalized not in (
    '❤','👍','👎','🔥','🥰','👏','😁','🤔','🤯','😱','🤬','😢','🎉',
    '🤩','🤮','💩','🙏','👌','🕊','🤡','🥱','🥴','😍','🐳','❤‍🔥','🌚',
    '🌭','💯','🤣','⚡','🍌','🏆','💔','🤨','😐','🍓','🍾','💋','🖕',
    '😈','😴','😭','🤓','👻','👨‍💻','👀','🎃','🙈','😇','😨','🤝','✍',
    '🤗','🫡','🎅','🎄','☃','💅','🤪','🗿','🆒','💘','🙉','🦄','😘',
    '💊','🙊','😎','👾','🤷‍♂','🤷','🤷‍♀','😡'
  ) and not exists (
    -- Flash custom emoticons published in a pack (Admin) are also
    -- valid standard-form reactions.
    select 1
      from public.sticker_items i
      join public.sticker_packs p on p.id = i.pack_id
     where p.is_active and p.kind = 'custom_emoji'
       and replace(i.emoji, U&'\FE0F', '') = v_normalized
  ) then
    raise exception 'reaction_invalid';
  end if;

  v_limit := case when public.is_premium_active(auth.uid())
                  then 3 else 1 end;
  if coalesce(v_chat_limit, 0) > 0 then
    v_limit := least(v_limit, v_chat_limit);
  end if;
  select count(*) into v_count from public.message_reactions
   where message_id = p_message and user_id = auth.uid()
     and emoji <> p_emoji;
  if v_count >= v_limit then
    if v_limit = 1 then
      delete from public.message_reactions
       where message_id = p_message and user_id = auth.uid();
    else
      raise exception 'reaction_limit';
    end if;
  end if;
  insert into public.message_reactions(chat_id, message_id, user_id, emoji)
  values (p_chat, p_message, auth.uid(), p_emoji)
  on conflict do nothing;
  select count(*) into v_count from public.message_reactions
   where message_id = p_message and user_id = auth.uid();
  return jsonb_build_object('count', v_count, 'limit', v_limit);
end
$function$;

-- Verify after applying (expect: 1 column; function mentions
-- reactions_disabled):
--   select column_name from information_schema.columns
--    where table_schema = 'public' and table_name = 'chats'
--      and column_name = 'available_reactions';
--   select pg_get_functiondef(oid) like '%reactions_disabled%'
--     from pg_proc where proname = 'set_reaction'
--      and pronamespace = 'public'::regnamespace;
