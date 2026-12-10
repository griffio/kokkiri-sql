SELECT pg_temp.expect('new reader sees writes by the old app and NULL zones',
    ARRAY(SELECT jsonb_build_array(id, delivery_note, delivery_zone) FROM pg_temp.subject('duplicate')),
    ARRAY['[10,null,null]', '[20,"updated by the old app",null]']::jsonb[]);
UPDATE shipments SET delivery_zone = 'north' WHERE id = 10;
SELECT pg_temp.expect('new reader sees a stored zone',
    ARRAY(SELECT jsonb_build_array(id, delivery_note, delivery_zone) FROM pg_temp.subject('duplicate')),
    ARRAY['[10,null,"north"]', '[20,"updated by the old app",null]']::jsonb[]);
SELECT pg_temp.expect('new reader with no match',
    ARRAY(SELECT jsonb_build_array(id, delivery_note, delivery_zone) FROM pg_temp.subject('missing')),
    ARRAY[]::jsonb[]);
