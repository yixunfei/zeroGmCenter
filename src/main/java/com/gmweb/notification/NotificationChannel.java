package com.gmweb.notification;

/** A destination capable of receiving operational notifications. */
public interface NotificationChannel {
  NotificationChannelType type();
  void send(NotificationMessage message);
}
