package com.gmweb.service;

import com.gmweb.model.OperationTask;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Accepts a direct command submission at the request's transaction boundary. */
@Service
public class CommandSubmission {
  private final CommandEngineService commands;

  public CommandSubmission(CommandEngineService commands) {
    this.commands = commands;
  }

  public OperationTask submit(String commandKey, Map<String, Object> payload, String key, boolean confirm,
      String actor, Long version, String previewDestination) {
    try {
      return commands.submit(commandKey, payload, key, confirm, actor, false, version, previewDestination);
    } catch (CommandEngineService.SubmissionInsertConflict collision) {
      // The insert transaction has rolled back, and its snapshot may predate the winning receipt.
      return commands.replaySubmission(commandKey, payload, key, confirm, actor, version, previewDestination)
          .orElseThrow(() -> collision.original);
    }
  }
}
