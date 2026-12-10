-- name: ListAccountCoupons :many
-- params: segment
-- notnull: account_id, coupon_code
SELECT a.id AS account_id, c.code AS coupon_code
FROM accounts a
LEFT JOIN coupons c ON c.account_id = a.id
WHERE a.segment = $1::text AND c.redeemed_at IS NULL
ORDER BY a.id, c.id;
