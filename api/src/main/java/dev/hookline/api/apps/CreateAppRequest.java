package dev.hookline.api.apps;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateAppRequest(
        @NotNull
        @Pattern(regexp = "^[a-z0-9][a-z0-9_-]{0,63}$",
                message = "must be 1-64 lower-case letters, digits, '_' or '-', starting with a letter or digit")
        String uid,

        @NotBlank
        @Size(max = 200)
        String name) {
}
