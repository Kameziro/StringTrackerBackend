package br.com.stringtracker.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CreateClubRequest(
        @NotBlank @Size(min = 2, max = 120) @SingleLine String name,
        @NotNull Long cityId
) {
}
