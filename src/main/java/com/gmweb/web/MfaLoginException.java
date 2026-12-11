package com.gmweb.web;

import com.gmweb.service.MfaService.LoginFailure;
import org.springframework.security.core.AuthenticationException;

final class MfaLoginException extends AuthenticationException {
  private final LoginFailure failure;

  MfaLoginException(LoginFailure failure) {
    super(switch (failure) {
      case MFA_REQUIRED -> "请输入动态验证码或恢复码";
      case MFA_INVALID -> "验证码或恢复码无效或已使用";
      case MFA_UNAVAILABLE -> "账号的多因素认证不可用";
    });
    this.failure = failure;
  }

  LoginFailure failure() { return failure; }
}
