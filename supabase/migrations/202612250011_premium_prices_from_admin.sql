-- Premium screen prices come from Admin payment_plans and must show
-- in the original screen even before a checkout provider is enabled;
-- "configured" still gates actual checkout in the client/server.
create or replace function public.list_payment_plans(p_kind text default null)
returns jsonb
language plpgsql stable security definer set search_path = public as $$
declare v_status jsonb := public.payment_status();
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  return jsonb_build_object(
    'configured', v_status->'configured',
    'provider', v_status->'provider',
    'reason', v_status->'reason',
    'plans', coalesce((
      select jsonb_agg(to_jsonb(p) order by p.sort_order, p.amount_minor)
        from public.payment_plans p
       where p.is_active and (p_kind is null or p.kind = p_kind)),
      '[]'::jsonb));
end $$;
