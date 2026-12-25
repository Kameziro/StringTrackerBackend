-- Conciliação com o provedor: quando consultar de novo o estado do Pix. Nulo = estado final já conhecido.
ALTER TABLE payments ADD COLUMN next_check_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX idx_payments_next_check_at ON payments (next_check_at) WHERE next_check_at IS NOT NULL;

-- Cobranças anteriores que nunca tiveram o estado final confirmado: um Pix pago sem webhook aparece aqui.
UPDATE payments SET next_check_at = CURRENT_TIMESTAMP
WHERE active AND status IN ('PENDING', 'EXPIRED') AND provider_payment_id IS NOT NULL;
