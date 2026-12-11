package com.gmweb.questions;

final class QuestionVersionConflictException extends IllegalStateException {
  QuestionVersionConflictException() {
    super("保存的查询已被修改，请刷新后重试");
  }
}
