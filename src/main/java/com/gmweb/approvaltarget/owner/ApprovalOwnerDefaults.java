package com.gmweb.approvaltarget.owner;

import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.NetworkRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.OwnershipRequest;
import com.gmweb.approvaltarget.owner.ApprovalOwnerValues.SecretRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Default production wiring is closed and has no I/O or resolver dependencies. */
@Configuration(proxyBeanMethods = false)
public class ApprovalOwnerDefaults {
  @Bean public ApprovalOwnershipMetadataOwner approvalOwnershipMetadataOwner() {
    return new UnavailableOwnership();
  }
  @Bean public ApprovalNetworkMetadataOwner approvalNetworkMetadataOwner() {
    return new UnavailableNetwork();
  }
  @Bean public ApprovalSecretMetadataOwner approvalSecretMetadataOwner() {
    return new UnavailableSecret();
  }
  @Bean public ApprovalExactSecretReader approvalExactSecretReader() {
    return new UnavailableExact();
  }

  private static final class UnavailableOwnership implements ApprovalOwnershipMetadataOwner {
    @Override public Result check(ApprovalOwnerRead read, OwnershipRequest request) {
      return ApprovalOwnershipMetadataOwner.unavailable();
    }
    @Override public String toString() { return "UnavailableOwnership"; }
  }
  private static final class UnavailableNetwork implements ApprovalNetworkMetadataOwner {
    @Override public Result check(ApprovalOwnerRead read, NetworkRequest request) {
      return ApprovalNetworkMetadataOwner.unavailable();
    }
    @Override public String toString() { return "UnavailableNetwork"; }
  }
  private static final class UnavailableSecret implements ApprovalSecretMetadataOwner {
    @Override public Result metadata(ApprovalOwnerRead read, SecretRequest request) {
      return ApprovalSecretMetadataOwner.unavailable();
    }
    @Override public String toString() { return "UnavailableSecret"; }
  }
  private static final class UnavailableExact implements ApprovalExactSecretReader {
    @Override public Result readExact(Request request) { return ApprovalExactSecretReader.unavailable(); }
    @Override public String toString() { return "UnavailableExact"; }
  }
}
