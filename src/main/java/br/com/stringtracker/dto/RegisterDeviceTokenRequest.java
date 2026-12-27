package br.com.stringtracker.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class RegisterDeviceTokenRequest {

    /** Formato dos tokens que o app recebe do Expo. */
    public static final String EXPO_TOKEN = "Expo(nent)?PushToken\\[[A-Za-z0-9_-]{1,200}]";

    @NotBlank
    @Pattern(regexp = EXPO_TOKEN, message = "deve ser um token do Expo")
    private String expoPushToken;

    @NotBlank
    @Pattern(regexp = "ios|android|web", message = "deve ser ios, android ou web")
    private String platform;
}
