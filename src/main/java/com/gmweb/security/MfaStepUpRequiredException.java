package com.gmweb.security;

import org.springframework.security.access.AccessDeniedException;

public final class MfaStepUpRequiredException extends AccessDeniedException {
  public MfaStepUpRequiredException() {
    super("请在安全治理重新验证多因素认证，再重试此操作");
  }
}
