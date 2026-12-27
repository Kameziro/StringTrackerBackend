package br.com.stringtracker.dto;

import br.com.stringtracker.model.User;

/** Aluno encontrado na busca da reserva manual. O e-mail sai mascarado: serve para distinguir homônimos, não para listar contatos. */
public record StudentSummaryResponse(long id, String name, String emailHint, boolean emailVerified) {

    public static StudentSummaryResponse from(User user) {
        return new StudentSummaryResponse(
                user.getId(), user.getName(), maskEmail(user.getEmail()), user.isEmailVerified());
    }

    static String maskEmail(String email) {
        int at = email.indexOf('@');
        if (at < 0) {
            return "***";
        }
        // Com uma letra só antes do @, mostrá-la entregaria o endereço inteiro.
        return (at > 1 ? email.substring(0, 1) : "") + "***" + email.substring(at);
    }
}
