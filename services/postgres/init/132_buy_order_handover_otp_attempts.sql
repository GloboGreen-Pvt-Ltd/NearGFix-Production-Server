-- Fixed-price visit-shop handover: server-side customer OTP attempt limit.
-- Wrong OTPs are counted on the (row-locked) order; 5 wrong tries lock the
-- handover for 15 minutes. Reset on success and when the lock is applied.
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS handover_otp_failed_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS handover_otp_locked_until TIMESTAMPTZ;
