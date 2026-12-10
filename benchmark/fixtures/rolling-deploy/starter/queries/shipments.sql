-- name: ListShipmentDetails :many
-- params: trackingCode
SELECT id, delivery_note, delivery_zone
FROM shipments
WHERE tracking_code = $1::text
ORDER BY id;
