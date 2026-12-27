package br.com.stringtracker.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** Link de uso único enviado ao e-mail da conta. O token nunca é guardado, só o hash SHA-256 em hexadecimal. */
@Entity
@Table(name = "account_tokens", uniqueConstraints = {
        @UniqueConstraint(name = "uk_account_tokens_token_hash", columnNames = "token_hash")
})
@Getter
@Setter
@NoArgsConstructor
public class AccountToken extends BaseEntity {

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private AccountTokenPurpose purpose;

    /** Endereço que recebeu o link: se o e-mail da conta mudar, o link deixa de valer. */
    @Column(nullable = false)
    private String email;

    @Column(name = "token_hash", nullable = false, length = 64)
    private String tokenHash;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** Quando o servidor de e-mail aceitou a mensagem. Nulo se o envio falhou. */
    @Column(name = "sent_at")
    private Instant sentAt;

    @Column(name = "used_at")
    private Instant usedAt;

    public static AccountToken create(User user, AccountTokenPurpose purpose, String tokenHash, Instant expiresAt) {
        AccountToken token = new AccountToken();
        token.user = user;
        token.purpose = purpose;
        token.email = user.getEmail();
        token.tokenHash = tokenHash;
        token.expiresAt = expiresAt;
        return token;
    }
}
