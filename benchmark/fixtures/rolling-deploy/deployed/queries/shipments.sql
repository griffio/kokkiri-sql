-- name: ListShipmentNotes :many
-- params: trackingCode
SELECT id, note
FROM shipments
WHERE tracking_code = $1::text
ORDER BY id;

-- name: SetShipmentNote :execrows
-- params: note?, shipmentId
UPDATE shipments SET note = $1::text WHERE id = $2::bigint;
