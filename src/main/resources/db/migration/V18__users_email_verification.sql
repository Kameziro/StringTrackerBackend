-- Confirmação do e-mail. Nas contas que já existem ela não é exigida: a coluna nasce FALSE para elas e só depois
-- o padrão passa a TRUE, que vale para as contas novas.
ALTER TABLE users
    ADD COLUMN email_verified_at           TIMESTAMP WITH TIME ZONE,
    ADD COLUMN email_verification_required BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE users ALTER COLUMN email_verification_required SET DEFAULT TRUE;
