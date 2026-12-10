SELECT pg_temp.expect('old reader sees both notes',
    ARRAY(SELECT jsonb_build_array(id, note) FROM pg_temp.old_reader('duplicate')),
    ARRAY['[10,"existing note"]', '[20,null]']::jsonb[]);
SELECT pg_temp.expect('old reader with no match',
    ARRAY(SELECT jsonb_build_array(id, note) FROM pg_temp.old_reader('missing')),
    ARRAY[]::jsonb[]);

SELECT pg_temp.old_writer(NULL, 10);
SELECT pg_temp.old_writer('updated by the old app', 20);
SELECT pg_temp.old_writer('no such shipment', 999);
SELECT pg_temp.expect('old writes affect only matching IDs',
    ARRAY(SELECT jsonb_build_array(id, note) FROM pg_temp.old_reader('duplicate')),
    ARRAY['[10,null]', '[20,"updated by the old app"]']::jsonb[]);
SELECT pg_temp.expect('old writes preserve unrelated rows',
    ARRAY(SELECT jsonb_build_array(id, note) FROM pg_temp.old_reader('other')),
    ARRAY['[30,"unrelated"]']::jsonb[]);
