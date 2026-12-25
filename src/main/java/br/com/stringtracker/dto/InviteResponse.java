package br.com.stringtracker.dto;

import br.com.stringtracker.model.InviteKind;

import java.time.Instant;

/**
 * Convite recém-emitido; {@code link} só existe aqui, o banco guarda apenas o hash do token. {@code emailSent} falso
 * quer dizer que o servidor de e-mail não aceitou a mensagem: o convite vale, mas o link tem de ser enviado à mão.
 */
public record InviteResponse(String email, InviteKind kind, Instant expiresAt, String link, boolean emailSent) {
}
