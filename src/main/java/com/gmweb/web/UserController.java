package com.gmweb.web;

import com.gmweb.model.User;
import com.gmweb.service.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;

@RestController
@RequestMapping("/api/users")
@PreAuthorize("hasRole('ADMIN')")
public class UserController {
  private final UserService service;
  public UserController(UserService service) { this.service = service; }

  public record UserView(Long id, String username, String role, boolean enabled) {
    static UserView of(User u) { return new UserView(u.getId(), u.getUsername(), u.getRole(), u.isEnabled()); }
  }
  public record PageView(java.util.List<UserView> content, int page, int size, long totalElements, int totalPages) {}
  public record CreateRequest(@NotBlank @Size(max=100) String username, @ValidPassword String password, String role) {}
  public record PasswordRequest(@ValidPassword String password) {}
  public record RoleRequest(@NotBlank String role) {}
  public record EnabledRequest(boolean enabled) {}

  @GetMapping
  public ApiResponse<PageView> list(@RequestParam(required=false) String username, @RequestParam(defaultValue="0") int page,
      @RequestParam(defaultValue="20") int size) {
    Page<User> result = service.list(username, PageRequest.of(Math.max(0,page), Math.min(Math.max(1,size),100), Sort.by("id").ascending()));
    return ApiResponse.ok(new PageView(result.getContent().stream().map(UserView::of).toList(), result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()));
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public ApiResponse<UserView> create(@Valid @RequestBody CreateRequest request, Principal principal) {
    return ApiResponse.ok(UserView.of(service.create(principal.getName(), request.username(), request.password(), request.role())));
  }
  @PatchMapping("/{id}/enabled")
  public ApiResponse<UserView> enabled(@PathVariable long id, @RequestBody EnabledRequest request, Principal principal) { return ApiResponse.ok(UserView.of(service.setEnabled(principal.getName(), id, request.enabled()))); }
  @PatchMapping("/{id}/role")
  public ApiResponse<UserView> role(@PathVariable long id, @Valid @RequestBody RoleRequest request, Principal principal) { return ApiResponse.ok(UserView.of(service.setRole(principal.getName(), id, request.role()))); }
  @PatchMapping("/{id}/password")
  public ApiResponse<Void> password(@PathVariable long id, @Valid @RequestBody PasswordRequest request, Principal principal) { service.changePassword(principal.getName(), id, request.password(), false); return ApiResponse.ok(null); }
  @PostMapping("/{id}/reset-password")
  public ApiResponse<Void> resetPassword(@PathVariable long id, @Valid @RequestBody PasswordRequest request, Principal principal) { service.changePassword(principal.getName(), id, request.password(), true); return ApiResponse.ok(null); }

  @jakarta.validation.Constraint(validatedBy = PasswordValidator.class)
  @java.lang.annotation.Target({java.lang.annotation.ElementType.FIELD, java.lang.annotation.ElementType.PARAMETER, java.lang.annotation.ElementType.RECORD_COMPONENT})
  @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
  public @interface ValidPassword { String message() default "Password must be at least 8 characters and include upper, lower, digit and special character"; Class<?>[] groups() default {}; Class<? extends jakarta.validation.Payload>[] payload() default {}; }
  public static class PasswordValidator implements jakarta.validation.ConstraintValidator<ValidPassword, String> {
    public boolean isValid(String value, jakarta.validation.ConstraintValidatorContext context) { return value != null && value.length() >= 8 && value.matches(".*[A-Z].*") && value.matches(".*[a-z].*") && value.matches(".*\\d.*") && value.matches(".*[^A-Za-z0-9].*"); }
  }
}
