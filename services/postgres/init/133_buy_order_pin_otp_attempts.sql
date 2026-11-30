-- Fixed-price buy orders: server-side attempt limits for the employee pickup PIN
-- and the employee home-delivery customer OTP (staff "pickup" / "deliver").
-- Wrong attempts are counted on the (row-locked) order; 5 wrong tries lock that
-- step for 15 minutes. Reset on success, when the lock is applied, and (PIN) on reassignment.
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS pickup_pin_failed_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS pickup_pin_locked_until TIMESTAMPTZ;
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS delivery_otp_failed_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS delivery_otp_locked_until TIMESTAMPTZ;
