package com.gmweb.service;

/** Adapter for a game's independently recorded, idempotent reward operations. */
public interface RedeemRewardGateway {
  record Delivery(long tenantId, long gameId, long environmentId, long claimId, String operationId,
      String playerRef, String rewardKey, String rewardVersion) {}

  enum Outcome { APPLIED, REJECTED }

  record Receipt(Delivery delivery, Outcome outcome, String reference) {}

  /** Resolves an immutable, authorized destination and revision for this environment. */
  Binding resolve(long tenantId, long gameId, long environmentId);

  interface Binding {
    String stamp();

    /** An absent receipt, timeout or transport failure leaves the result unsettled. */
    Receipt grant(Delivery delivery);

    /** Reads the authoritative game ledger by the original operation identity. */
    Receipt inspect(Delivery delivery);
  }
}
