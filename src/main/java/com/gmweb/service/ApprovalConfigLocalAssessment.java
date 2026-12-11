package com.gmweb.service;

import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Network;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Ownership;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.Secret;
import com.gmweb.approvaltarget.owner.ApprovalTargetDecisionReducer.TargetAssessment;
import java.util.ArrayList;

/**
 * Reduces completed local reads as values only. Neither the input nor ALL_VALID establishes a
 * trusted event, an eligible same-route result, a user incarnation, or permission to send.
 */
final class ApprovalConfigLocalAssessment {
  private ApprovalConfigLocalAssessment() {}

  enum Result {
    READ_DISABLED, ALL_VALID, ROUTE_INVALID, PREPARE_FAILED;

    private Result() {}
    @Override public String toString() { return "Result"; }
  }

  static Result assess(ApprovalConfigLocalReader.Result input) {
    try {
      if (input instanceof ApprovalConfigLocalReader.ReadDisabled) return Result.READ_DISABLED;
      if (!(input instanceof ApprovalConfigLocalReader.Completed completed)) return Result.PREPARE_FAILED;

      var targets = completed.targets();
      var owners = completed.owners();
      if (targets == null || owners == null) return Result.PREPARE_FAILED;
      var copies = owners.targets();
      int count = targets.size();
      if (copies == null || count < 1 || count > 100 || copies.size() != count) return Result.PREPARE_FAILED;

      var assessments = new ArrayList<TargetAssessment>(count);
      for (int i = 0; i < count; i++) {
        var target = targets.get(i);
        var copy = copies.get(i);
        if (target == null || copy == null) return Result.PREPARE_FAILED;
        var configuration = target.configuration();
        var requests = target.requests();
        var ownership = copy.ownership();
        var network = copy.network();
        var secret = copy.secret();
        if (configuration == null || requests == null || requests.ownership() == null
            || requests.network() == null || requests.secret() == null
            || ownership == null || network == null || secret == null) return Result.PREPARE_FAILED;
        if (requests.ownership().isEmpty() != (ownership == Ownership.NOT_EVALUATED)
            || requests.network().isEmpty() != (network == Network.NOT_EVALUATED)) return Result.PREPARE_FAILED;

        var binding = copy.secretBinding();
        if (binding == null) return Result.PREPARE_FAILED;
        if (secret == Secret.CURRENT) {
          if (requests.secret().isEmpty() || binding.isEmpty()) return Result.PREPARE_FAILED;
          var expected = requests.secret().get();
          var actual = binding.get();
          // A different identity is an inconsistent copy, not a version mismatch.
          if (expected.tenantId() != actual.tenantId() || !expected.secretRef().equals(actual.secretRef()))
            return Result.PREPARE_FAILED;
          if (!actual.matchesExpectedVersion(expected)) secret = Secret.INVALID;
        } else if (secret == Secret.MISSING) {
          if (requests.secret().isEmpty() || binding.isPresent()) return Result.PREPARE_FAILED;
        } else if (secret == Secret.NOT_EVALUATED) {
          if (requests.secret().isPresent() || binding.isPresent()) return Result.PREPARE_FAILED;
        } else {
          // The closed bridge never puts other secret states in a Completed copy.
          return Result.PREPARE_FAILED;
        }
        assessments.add(new TargetAssessment(configuration, ownership, network, secret));
      }

      return switch (ApprovalTargetDecisionReducer.reduce(assessments)) {
        case ALL_VALID -> Result.ALL_VALID;
        case ROUTE_INVALID -> Result.ROUTE_INVALID;
        case PREPARE_FAILED -> Result.PREPARE_FAILED;
      };
    } catch (Throwable ignored) {
      return Result.PREPARE_FAILED;
    }
  }
}
