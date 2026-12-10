SELECT pg_temp.expect('all unsent, in ID order',
    ARRAY(SELECT jsonb_build_array(id, recipient, body) FROM pg_temp.subject(NULL)),
    ARRAY['[10,"ada@example.test","first"]', '[30,"ada@example.test",null]',
          '[40,null,"unknown address"]', '[50,"",""]', '[60,"grace@example.test","other address"]']::jsonb[]);
SELECT pg_temp.expect('multiple unsent notices for one recipient',
    ARRAY(SELECT jsonb_build_array(id, recipient, body) FROM pg_temp.subject('ada@example.test')),
    ARRAY['[10,"ada@example.test","first"]', '[30,"ada@example.test",null]']::jsonb[]);
SELECT pg_temp.expect('empty string is an exact address',
    ARRAY(SELECT jsonb_build_array(id, recipient, body) FROM pg_temp.subject('')),
    ARRAY['[50,"",""]']::jsonb[]);
SELECT pg_temp.expect('no matching address',
    ARRAY(SELECT jsonb_build_array(id, recipient, body) FROM pg_temp.subject('missing@example.test')),
    ARRAY[]::jsonb[]);
