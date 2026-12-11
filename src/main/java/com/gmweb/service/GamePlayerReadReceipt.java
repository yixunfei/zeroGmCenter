package com.gmweb.service;

import java.time.Instant;

/** Platform receipt for one authorized read of a game endpoint. */
public record GamePlayerReadReceipt(Source source, Instant receivedAt, String gameId, String environmentId) {
  public enum Source { GAME_PROFILE, GAME_ASSETS }
}
