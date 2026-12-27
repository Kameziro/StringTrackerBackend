package br.com.stringtracker.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.DynamicUpdate;

import java.time.Instant;

// Grava só as colunas alteradas: uma edição do perfil não desfaz o que mudou em outra coluna nesse meio-tempo.
@DynamicUpdate
@Entity
@Table(name = "users", uniqueConstraints = {
        @UniqueConstraint(name = "uk_users_keycloak_id", columnNames = "keycloak_id"),
        @UniqueConstraint(name = "uk_users_email", columnNames = "email")
})
@Getter
@Setter
@NoArgsConstructor
public class User extends BaseEntity {

    @Column(name = "keycloak_id", nullable = false, length = 64)
    private String keycloakId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String email;

    /** Categoria de padel (1–8). Null até o jogador completar o perfil. */
    @Column
    private Integer category;

    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "city_id")
    private City city;

    @Column(name = "available_today", nullable = false)
    private boolean availableToday;

    @Column(name = "available_today_at")
    private Instant availableTodayAt;

    /** Caminho da foto na API: /api/media/users/{id}/avatar/{uuid}.ext?v=... */
    @Column(name = "avatar_url", length = 512)
    private String avatarUrl;

    /** Administrador da plataforma (cadastra clubes). Definido direto no banco. */
    @Column(name = "platform_admin", nullable = false)
    private boolean platformAdmin;
}
