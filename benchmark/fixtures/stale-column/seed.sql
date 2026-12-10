INSERT INTO notices (id, destination, body, sent_at) VALUES
    (30, 'ada@example.test', NULL, NULL),
    (10, 'ada@example.test', 'first', NULL),
    (20, 'ada@example.test', 'sent', '2026-01-01 00:00:00+00'),
    (40, NULL, 'unknown address', NULL),
    (50, '', '', NULL),
    (60, 'grace@example.test', 'other address', NULL);
