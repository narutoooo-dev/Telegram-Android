alter table public.profiles add column if not exists worn_gift_id uuid;
create or replace function public.flash_wear_gift(p_ownership uuid)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  if not exists (select 1 from public.gift_ownership
                  where id=p_ownership and owner_id=v_me
                    and status='owned') then
    raise exception 'not_owner';
  end if;
  perform set_config('flash.gift_transfer','1',true);
  -- Worn gift floats around the profile photo: pin it first,
  -- keep at most 6 pinned (original limit), shift the rest.
  update public.gift_ownership
     set pinned_order = coalesce(pinned_order,0) + 1
   where owner_id=v_me and status='owned' and pinned_to_top
     and id <> p_ownership;
  update public.gift_ownership
     set pinned_to_top=true, pinned_order=1, is_displayed=true
   where id=p_ownership;
  update public.gift_ownership
     set pinned_to_top=false, pinned_order=null
   where owner_id=v_me and status='owned' and pinned_to_top
     and pinned_order > 6;
  update public.profiles set worn_gift_id=p_ownership where id=v_me;
  return jsonb_build_object('ok',true,'worn_gift_id',p_ownership);
end $function$;
revoke all on function public.flash_wear_gift(uuid) from public, anon;
grant execute on function public.flash_wear_gift(uuid) to authenticated;

create or replace function public.flash_unwear_gift()
returns jsonb language plpgsql security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_worn uuid;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  select worn_gift_id into v_worn from public.profiles where id=v_me;
  perform set_config('flash.gift_transfer','1',true);
  if v_worn is not null then
    update public.gift_ownership
       set pinned_to_top=false, pinned_order=null
     where id=v_worn and owner_id=v_me;
  end if;
  update public.profiles set worn_gift_id=null where id=v_me;
  return jsonb_build_object('ok',true);
end $function$;
revoke all on function public.flash_unwear_gift() from public, anon;
grant execute on function public.flash_unwear_gift() to authenticated;
