package br.com.stringtracker.resource;

import br.com.stringtracker.dto.ClubResponse;
import br.com.stringtracker.repository.ClubRepository;
import br.com.stringtracker.service.CurrentUserService;
import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;

import java.util.List;

@Path("/api/clubs")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
public class ClubResource {

    @Inject
    ClubRepository clubRepository;

    @Inject
    CurrentUserService currentUserService;

    @GET
    public List<ClubResponse> list(
            @QueryParam("page") @DefaultValue("0") @Min(0) @Max(100_000) int page,
            @QueryParam("size") @DefaultValue("200") @Min(1) @Max(200) int size
    ) {
        currentUserService.requireCurrentUser();
        return clubRepository.listActive(page, size).stream()
                .map(ClubResponse::from)
                .toList();
    }
}
