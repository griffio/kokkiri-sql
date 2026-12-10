SELECT pg_temp.expect('new reader sees existing notes and NULL zones after migration',
    ARRAY(SELECT jsonb_build_array(id, delivery_note, delivery_zone) FROM pg_temp.subject('duplicate')),
    ARRAY['[10,"existing note",null]', '[20,null,null]']::jsonb[]);
