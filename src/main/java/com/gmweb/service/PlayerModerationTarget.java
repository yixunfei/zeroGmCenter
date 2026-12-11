package com.gmweb.service;

import com.gmweb.model.GameEnvironment;
import java.util.List;

enum PlayerModerationTarget {
  ACCOUNT(PlayerStatusCommand.KIND, "accountState", "账号状态", "playerStatusCommandKey",
      "playerStatusReceiptBindingId", "characterRevision", List.of("ACTIVE", "BANNED")),
  CHAT(PlayerChatCommand.KIND, "chatState", "聊天状态", "playerChatCommandKey",
      "playerChatReceiptBindingId", "characterRevision", List.of("UNMUTED", "MUTED")),
  KICK(PlayerKickCommand.KIND, "onlineState", "在线状态", "playerKickCommandKey",
      "playerKickReceiptBindingId", "sessionRevision", List.of("ONLINE", "OFFLINE"));

  final String kind;
  final String stateField;
  final String label;
  final String commandField;
  final String receiptField;
  final String revisionField;
  final List<String> states;

  PlayerModerationTarget(String kind, String stateField, String label, String commandField, String receiptField,
      String revisionField, List<String> states) {
    this.kind = kind;
    this.stateField = stateField;
    this.label = label;
    this.commandField = commandField;
    this.receiptField = receiptField;
    this.revisionField = revisionField;
    this.states = states;
  }

  static PlayerModerationTarget forKind(String kind) {
    if (PlayerStatusCommand.KIND.equals(kind)) return ACCOUNT;
    if (PlayerChatCommand.KIND.equals(kind)) return CHAT;
    if (PlayerKickCommand.KIND.equals(kind)) return KICK;
    return null;
  }

  List<String> expectedStates() { return this == KICK ? List.of("ONLINE") : states; }
  List<String> requestedStates() { return this == KICK ? List.of("OFFLINE") : states; }

  String commandKey(GameEnvironment environment) {
    return switch (this) {
      case ACCOUNT -> environment.getPlayerStatusCommandKey();
      case CHAT -> environment.getPlayerChatCommandKey();
      case KICK -> environment.getPlayerKickCommandKey();
    };
  }

  void setCommandKey(GameEnvironment environment, String value) {
    switch (this) {
      case ACCOUNT -> environment.setPlayerStatusCommandKey(value);
      case CHAT -> environment.setPlayerChatCommandKey(value);
      case KICK -> environment.setPlayerKickCommandKey(value);
    }
  }

  Long receiptBinding(GameEnvironment environment) {
    return switch (this) {
      case ACCOUNT -> environment.getPlayerStatusReceiptBindingId();
      case CHAT -> environment.getPlayerChatReceiptBindingId();
      case KICK -> environment.getPlayerKickReceiptBindingId();
    };
  }

  void setReceiptBinding(GameEnvironment environment, Long value) {
    switch (this) {
      case ACCOUNT -> environment.setPlayerStatusReceiptBindingId(value);
      case CHAT -> environment.setPlayerChatReceiptBindingId(value);
      case KICK -> environment.setPlayerKickReceiptBindingId(value);
    }
  }
}
