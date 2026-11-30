// The `dsh/mi_island` method channel: the 「小米通知岛」 (HyperOS focus notification /
// 超级岛) built natively by hand (android/.../notify/MiIslandNotifier.kt + MiIslandTemplate.kt),
// ported from InstallerX-Revived's MiIslandNotificationBuilder.
//
// The compact areas (ticker / AOD / the big island's with/without-progress state) show the live
// activity's short state word ([LiveActivity.chip]), never the full conversation title; the
// expanded card (baseInfo) and the ordinary notification keep the full title and body.
//
// It is a sibling of the real-time activity (`dsh/notify` live + XiaomiFocus), on its own
// notification/channel, so the two never collide. Off unless [enabled] is set: on Xiaomi
// HyperOS SystemUI draws this notification as the focus-notification island; elsewhere the
// focus extras are inert and it stays an ordinary progress notification.
//
// Mirrors the native calls: every method tolerates the native side being absent (widget
// tests, desktop).

import 'dart:async';

import 'package:flutter/services.dart';

import 'live_activity.dart';

/// The 小米通知岛 bridge. A thin, optional path on top of the native, hand-written notifier.
abstract final class MiIsland {
  static const _methods = MethodChannel('dsh/mi_island');

  /// Whether [forwardActivity] gets called from the live-activity push. Default off: the
  /// real-time activity ([LiveActivity] + XiaomiFocus) already shows the island, so turning
  /// this on would post a second notification for the same run.
  static bool enabled = false;

  /// Posts (or updates) the island notification [id]. [chip] is the short state word shown in
  /// the compact areas (ticker / AOD / big island); [title] / [content] go to the expanded card
  /// and the ordinary notification.
  static Future<void> show({
    required String id,
    required String title,
    String content = '',
    String chip = '',
    int? progress,
    bool ongoing = true,
  }) => _invoke('show', {
        'id': id,
        'title': title,
        'content': content,
        'chip': chip,
        if (progress != null) 'progress': progress,
        'ongoing': ongoing,
      });

  /// Same as [show] (a notification with the same [id] is replaced in place).
  static Future<void> update({
    required String id,
    required String title,
    String content = '',
    String chip = '',
    int? progress,
    bool ongoing = true,
  }) => _invoke('update', {
        'id': id,
        'title': title,
        'content': content,
        'chip': chip,
        if (progress != null) 'progress': progress,
        'ongoing': ongoing,
      });

  /// Removes the island notification [id].
  static Future<void> hide(String id) => _invoke('hide', {'id': id});

  /// Turns a live-activity state into the island: running / waiting stay ongoing, done / failed
  /// show briefly, nothing hides. No progress ring — the live activity has none. The compact
  /// areas use [LiveActivity.chip] (the short state word), the expanded card the full title.
  static Future<void> forwardActivity({required LiveActivity? activity}) async {
    const id = 'dsh-run';
    if (activity == null) return hide(id);
    final ongoing = activity.kind == LiveKind.running || activity.kind == LiveKind.waiting;
    await show(id: id, title: activity.title, content: activity.text, chip: activity.chip, ongoing: ongoing);
  }

  static Future<void> _invoke(String method, Map<String, Object?> args) async {
    try {
      await _methods.invokeMethod<void>(method, args);
    } on MissingPluginException {
      // No native side (desktop, widget tests): nothing to post.
    } on PlatformException {
      // A system refusal just means no island; the call is best-effort.
    }
  }
}
