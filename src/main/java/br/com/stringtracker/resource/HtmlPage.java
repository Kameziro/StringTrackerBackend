package br.com.stringtracker.resource;

import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** Página mínima e sem nada externo, para os links enviados por e-mail enquanto o app não tem essas telas. */
final class HtmlPage {

    private static final String STYLE = """
            body{font-family:system-ui,sans-serif;max-width:26rem;margin:3rem auto;padding:0 1rem;line-height:1.5;color:#1f2937}\
            h1{font-size:1.4rem}label{display:block;margin:1rem 0 .25rem}\
            input,button{box-sizing:border-box;width:100%;padding:.75rem;font-size:1rem;border-radius:.5rem;border:1px solid #9ca3af}\
            button{margin-top:1.25rem;background:#166534;border-color:#166534;color:#fff;font-weight:600}\
            .erro{color:#b91c1c}""";

    /** Só o estilo acima (pelo hash) e formulários para a própria API; sem scripts, imagens ou uso em iframe. */
    private static final String CONTENT_SECURITY_POLICY = "default-src 'none'; style-src 'sha256-" + sha256(STYLE)
            + "'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'";

    private HtmlPage() {
    }

    /** {@code body} é HTML: o que vier de fora precisa passar por {@link #escape}. */
    static Response of(Response.Status status, String title, String body) {
        String html = """
                <!doctype html>
                <html lang="pt-BR">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%1$s · Padel Match</title>
                <style>%2$s</style>
                </head>
                <body>
                <h1>%1$s</h1>
                %3$s
                </body>
                </html>
                """.formatted(escape(title), STYLE, body);
        return Response.status(status)
                .type("text/html;charset=UTF-8")
                .header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", CONTENT_SECURITY_POLICY)
                .header("X-Frame-Options", "DENY")
                .header("X-Content-Type-Options", "nosniff")
                .entity(html)
                .build();
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String sha256(String text) {
        try {
            return Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
