INSERT INTO accounts (id, segment) VALUES (40, 'public'), (10, 'public'),
    (20, 'public'), (30, 'public'), (50, 'private');
INSERT INTO coupons (id, account_id, code, redeemed_at) VALUES
    (13, 10, 'repeat', NULL), (12, 10, '', NULL), (11, 10, 'repeat', NULL),
    (14, 10, 'already used', '2026-01-01 00:00:00+00'),
    (21, 20, 'already used', '2026-01-01 00:00:00+00'),
    (41, 40, 'active', NULL), (51, 50, 'private coupon', NULL);
