-- Links de uso único enviados por e-mail: confirmar o endereço ou criar uma nova senha. Só o hash do token é guardado.
CREATE TABLE account_tokens (
    id                 BIGSERIAL PRIMARY KEY,
    user_id            BIGINT NOT NULL,
    purpose            VARCHAR(24) NOT NULL,
    email              VARCHAR(255) NOT NULL,
    token_hash         VARCHAR(64) NOT NULL,
    expires_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    sent_at            TIMESTAMP WITH TIME ZONE,
    used_at            TIMESTAMP WITH TIME ZONE,
    active             BOOLEAN NOT NULL DEFAULT TRUE,
    registration_date  TIMESTAMP WITH TIME ZONE NOT NULL,
    update_date        TIMESTAMP WITH TIME ZONE NOT NULL,
    exclusion_date     TIMESTAMP WITH TIME ZONE,
    CONSTRAINT fk_account_tokens_user FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT uk_account_tokens_token_hash UNIQUE (token_hash),
    CONSTRAINT ck_account_tokens_purpose CHECK (purpose IN ('EMAIL_CONFIRMATION', 'PASSWORD_RESET'))
);

CREATE INDEX idx_account_tokens_user_purpose ON account_tokens (user_id, purpose, registration_date);
