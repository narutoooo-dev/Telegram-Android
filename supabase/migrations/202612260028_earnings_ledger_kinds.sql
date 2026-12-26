alter table public.stars_ledger drop constraint stars_ledger_kind_check;
alter table public.stars_ledger add constraint stars_ledger_kind_check
  check (kind = any (array['purchase','gift_send','gift_receive','auction_bid','auction_refund','premium','transfer_in','transfer_out','admin_adjust','refund','paid_reaction','paid_reaction_revenue','direct_message','direct_message_revenue','rating_adjust','paid_message','paid_post','suggested_post','stars_refund','giveaway_escrow','giveaway_refund','giveaway_revenue','marketplace_buy','marketplace_sale','marketplace_commission','marketplace_bid_hold','marketplace_bid_refund','earnings_withdraw']));
alter table public.wallet_ledger drop constraint wallet_ledger_kind_check;
alter table public.wallet_ledger add constraint wallet_ledger_kind_check
  check (kind = any (array['transfer_out','transfer_in','fee','admin_grant','admin_deduct','earnings_withdraw']));
