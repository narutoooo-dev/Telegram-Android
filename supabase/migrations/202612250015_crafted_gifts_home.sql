create or replace function public.flash_gifts_home(p_owner uuid default null)
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_uid uuid := auth.uid();
        v_owner uuid := coalesce(p_owner, auth.uid());
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  return jsonb_build_object(
    'catalog', coalesce((select jsonb_agg(to_jsonb(g)
                           order by g.stars_price)
                           from public.gifts_catalog g
                          where not g.is_craft_only
                            and (g.is_active
                             or public.is_owner_or_admin())), '[]'::jsonb),
    'owned', coalesce((select jsonb_agg(
        (case when o.name_hidden and o.acquired_from is distinct from v_uid
                   and not public.is_owner_or_admin()
              then to_jsonb(o) - 'acquired_from'
              else to_jsonb(o) end)
        || jsonb_build_object('gifts_catalog', to_jsonb(g),
                              'gift_craft_models', to_jsonb(m))
        order by o.pinned_to_top desc, o.pinned_order nulls last,
                 o.created_at desc)
                         from public.gift_ownership o
                         join public.gifts_catalog g on g.id = o.gift_id
                         left join public.gift_craft_models m
                           on m.id = o.craft_model_id
                        where o.owner_id = v_owner
                          and o.status = 'owned'
                          and (o.owner_id = v_uid or o.is_displayed
                               or public.is_owner_or_admin()
                               or (o.owner_chat_id is not null
                                   and public.is_chat_member(
                                         o.owner_chat_id)))),
                      '[]'::jsonb),
    'stars_balance', case when v_owner = v_uid then
                       coalesce((select sb.balance
                                   from public.stars_balances sb
                                  where sb.user_id = v_uid), 0) end,
    'rating', public.flash_star_rating(v_owner)
  );
end $$;
