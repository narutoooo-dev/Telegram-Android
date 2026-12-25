-- Original peer-settings phone semantics + no-create direct-chat state.
--
-- Why: peerSettings never set need_contacts_exception and set
-- share_contact = not-contact, so the original "Share My Phone
-- Number" checkbox (ContactAddActivity, gated on
-- dialog_bar_exception <- peerSettings.need_contacts_exception) and
-- the original chat top bar "Share my phone number" (gated on
-- share_contact while the user IS a contact) could never appear.
-- getFullUser also answered an empty peerSettings, and
-- MessagesController.savePeerSettings(userFull.settings) overwrote
-- the dialog_bar_* flags with false. Both client paths now read
-- this one server answer.
--
-- Definitions (original Telegram):
--   need_contacts_exception: adding this person as a contact would
--     NOT by itself let them see my number, so the original
--     add_phone_privacy_exception opt-in is needed. True when I
--     have a number, they cannot see it now, and even after I add
--     them they still could not (my Who-can-see = nobody, or they
--     are in my phone disallow exceptions). False when everyone
--     (already visible), contacts (adding them makes it visible),
--     an allow exception already exists, or they already see it
--     through the saved-my-number path.
--   share_contact: they are already my contact, I have a number,
--     and they still cannot see it -- the chat bar offers to share.
--   add_contact: they are not my contact yet.
-- No phone number is returned, only booleans + my own privacy mode.

create or replace function public.flash_peer_phone_settings(p_other uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid();
  v_is_contact boolean;
  v_mutual boolean;
  v_has_my_phone boolean;
  v_my_privacy text;
  v_they_see boolean;
  v_i_see boolean;
  v_disallow boolean;
  v_visible_after_add boolean;
  v_need_exception boolean;
begin
  if v_me is null or p_other is null or p_other = v_me then
    return jsonb_build_object(
      'is_contact', false, 'mutual_contact', false,
      'has_my_phone', false, 'my_phone_privacy', 'contacts',
      'they_can_see_my_phone', false, 'i_can_see_their_phone', false,
      'need_contacts_exception', false, 'share_contact', false,
      'add_contact', false);
  end if;
  if not exists (select 1 from public.profiles p
                  where p.id = p_other and p.deleted_at is null) then
    -- Bot / unknown peer: no phone sharing surface, as original.
    return jsonb_build_object(
      'is_contact', false, 'mutual_contact', false,
      'has_my_phone', false, 'my_phone_privacy', 'contacts',
      'they_can_see_my_phone', false, 'i_can_see_their_phone', false,
      'need_contacts_exception', false, 'share_contact', false,
      'add_contact', false);
  end if;

  v_is_contact := exists (select 1 from public.contacts c
                           where c.owner_id = v_me
                             and c.contact_id = p_other);
  v_mutual := v_is_contact and exists (
    select 1 from public.contacts c
     where c.owner_id = p_other and c.contact_id = v_me);
  v_has_my_phone :=
    exists (select 1 from public.profile_private pp
             where pp.user_id = v_me and pp.phone_e164 is not null)
    or exists (select 1 from public.phone_identities pi
                where pi.user_id = v_me);
  v_my_privacy := public.flash_phone_setting(v_me, 'phone');
  v_they_see := v_has_my_phone
    and public.flash_phone_visible_to(v_me, p_other);
  v_i_see := public.flash_phone_visible_to(p_other, v_me);
  v_disallow := public.flash_privacy_exception(
    v_me, 'phone', p_other, 'disallow');

  -- Would they see my number right after I add them as a contact
  -- (without the exception)? allow-exception / everyone / contacts
  -- (they become my contact) / already-visible saved-by-phone: yes.
  -- nobody or a disallow exception: no.
  v_visible_after_add := v_they_see
    or (not v_disallow and v_my_privacy in ('everyone', 'contacts'));
  v_need_exception := v_has_my_phone and not v_visible_after_add;

  return jsonb_build_object(
    'is_contact', v_is_contact,
    'mutual_contact', v_mutual,
    'has_my_phone', v_has_my_phone,
    'my_phone_privacy', v_my_privacy,
    'they_can_see_my_phone', v_they_see,
    'i_can_see_their_phone', v_i_see,
    'need_contacts_exception', v_need_exception,
    'share_contact', v_is_contact and v_has_my_phone
                     and not v_they_see,
    'add_contact', not v_is_contact);
end $$;

revoke all on function public.flash_peer_phone_settings(uuid)
  from public, anon;
grant execute on function public.flash_peer_phone_settings(uuid)
  to authenticated;

-- Direct-chat existence WITHOUT creating it. Opening a chat with
-- someone never talked to must paint instantly (empty, original
-- greeting) and must not mint an empty server dialog; the client
-- answers history empty at once and checks here in the background.
-- If a real history exists (other device / they wrote first and
-- dialogs have not synced yet) it returns the chat + count so the
-- client can fetch and merge it into the open chat. First send
-- still goes through create_direct_chat exactly as before.
create or replace function public.flash_direct_chat_state(p_other uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid();
  v_chat uuid;
  v_count bigint;
begin
  if v_me is null or p_other is null then
    return jsonb_build_object('chat_id', null, 'count', 0);
  end if;
  select c.id into v_chat
    from public.chats c
   where c.type = 'direct'
     and c.bot_id is null
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = v_me)
     and (case when p_other = v_me
               then not exists (select 1 from public.chat_members m
                                 where m.chat_id = c.id
                                   and m.user_id <> v_me)
               else exists (select 1 from public.chat_members m
                             where m.chat_id = c.id
                               and m.user_id = p_other)
          end)
   order by c.created_at asc
   limit 1;
  if v_chat is null then
    return jsonb_build_object('chat_id', null, 'count', 0);
  end if;
  select count(*) into v_count
    from public.messages m where m.chat_id = v_chat;
  return jsonb_build_object('chat_id', v_chat, 'count', v_count);
end $$;

revoke all on function public.flash_direct_chat_state(uuid)
  from public, anon;
grant execute on function public.flash_direct_chat_state(uuid)
  to authenticated;
