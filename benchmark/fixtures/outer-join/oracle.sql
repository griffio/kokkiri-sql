SELECT pg_temp.expect('active, already redeemed, and absent coupons',
    ARRAY(SELECT jsonb_build_array(account_id, coupon_code) FROM pg_temp.subject('public')),
    ARRAY['[10,"repeat"]', '[10,""]', '[10,"repeat"]', '[20,null]', '[30,null]', '[40,"active"]']::jsonb[]);
SELECT pg_temp.expect('another segment',
    ARRAY(SELECT jsonb_build_array(account_id, coupon_code) FROM pg_temp.subject('private')),
    ARRAY['[50,"private coupon"]']::jsonb[]);
SELECT pg_temp.expect('no accounts in segment',
    ARRAY(SELECT jsonb_build_array(account_id, coupon_code) FROM pg_temp.subject('missing')),
    ARRAY[]::jsonb[]);
