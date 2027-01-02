# The handlers TrulyNotificationListener makes from the names in manifests
# (meta-data org.unifiedhub.truly_notification_access.handler.*).
-keep interface org.unifiedhub.truly_notification_access.NotificationHandler { *; }
-keep class * implements org.unifiedhub.truly_notification_access.NotificationHandler { *; }
