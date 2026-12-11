package com.gmweb.datasource;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

public record ConnectionForm(
    @NotBlank @Size(max = 100) String name,
    @Size(max = 500) String description,
    @NotNull @Valid ConnectionSettings settings,
    @Size(max = 1024) String password,
    boolean enabled,
    @Min(0) long version) {
  @Override public String toString() { return "ConnectionForm[name=" + name + ", password=REDACTED]"; }
}
