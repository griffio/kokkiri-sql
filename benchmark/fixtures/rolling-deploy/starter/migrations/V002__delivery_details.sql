ALTER TABLE shipments RENAME COLUMN note TO delivery_note;
ALTER TABLE shipments ADD COLUMN delivery_zone text;
