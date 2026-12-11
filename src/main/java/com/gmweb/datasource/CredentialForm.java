package com.gmweb.datasource;

import jakarta.validation.constraints.*;

/** Credential rotation payload: new password only; the old secret is never echoed or re-sent. */
public record CredentialForm(
    @NotBlank @Size(max = 1024) String password,
    @Min(0) long version) {
  @Override public String toString() { return "CredentialForm[password=REDACTED]"; }
}
