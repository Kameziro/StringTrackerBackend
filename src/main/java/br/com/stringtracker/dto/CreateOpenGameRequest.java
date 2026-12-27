package br.com.stringtracker.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class CreateOpenGameRequest {

    @NotBlank
    @Size(max = 120)
    @SingleLine
    private String place;

    @NotNull
    private Instant startsAt;

    @NotNull
    private Instant endsAt;

    @NotNull
    @Min(1)
    @Max(8)
    private Integer category;

    @Min(2)
    @Max(8)
    private Integer capacity;

    /** Null = notifica toda a categoria; preenchido = só membros do grupo. */
    private Long groupId;
}
