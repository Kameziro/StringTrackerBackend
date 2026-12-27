package br.com.stringtracker.resource;

import br.com.stringtracker.service.ObjectStorage;
import jakarta.annotation.security.PermitAll;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.InputStream;

/**
 * Proxy público de mídia (RN Image não envia Authorization).
 * Paths: users/{id}/avatar/{uuid}.*, groups/{id}/avatar/{uuid}.*, groups/{id}/banner/{uuid}.*,
 * clubs/{id}/logo/{uuid}.*, clubs/{id}/gallery/{uuid}.* e os do formato anterior, até serem convertidos.
 */
@Path("/api/media")
@PermitAll
public class MediaResource {

    @Inject
    ObjectStorage objectStorage;

    @GET
    @Path("/{objectKey:.+}")
    public Response getObject(@PathParam("objectKey") String objectKey) {
        ObjectStorage.StoredImage image = objectStorage.open(withoutLegacyPrefix(objectKey));
        StreamingOutput body = output -> {
            try (InputStream in = image.data()) {
                in.transferTo(output);
            }
        };
        return Response.ok(body)
                .type(image.contentType())
                .header("Cache-Control", "public, max-age=3600")
                .build();
    }

    /** URLs antigas: /api/media/avatars/users/... */
    private static String withoutLegacyPrefix(String objectKey) {
        return objectKey.startsWith("avatars/") ? objectKey.substring("avatars/".length()) : objectKey;
    }
}
