// The 小米通知岛 bridge (lib/notify/mi_island.dart): compact areas carry the live activity's
// short state word (chip), the expanded card / ordinary notification keep the full title, and
// running/waiting stay ongoing while done/failed do not. The native side is a MethodChannel, so
// these tests mock `dsh/mi_island` and check the arguments it receives.
//
// The rest checks the single-publish path: [LivePush] carries the island style and the
// new-notification auto-expand setting (off by default, persisted under
// `notify_mi_island_auto_expand`), and [livePushProvider] hands it over only on Android while
// the 小米岛 style is on — old / non-Android maps stay exactly as they were.

import 'package:dsh_app/notify/live_activity.dart';
import 'package:dsh_app/notify/mi_island.dart';
import 'package:dsh_app/notify/notify_channel.dart';
import 'package:dsh_app/pets/pet_signals.dart';
import 'package:dsh_app/pets/pet_state.dart';
import 'package:dsh_app/state/android_features.dart';
import 'package:dsh_app/state/live_activity_state.dart';
import 'package:dsh_app/state/notify_state.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

LiveActivity _live({
  required LiveKind kind,
  String title = '修登录页',
  String text = '正在干活',
  String chip = '干活中',
}) => LiveActivity(kind: kind, title: title, text: text, chip: chip, publicText: 'DSH Go', mood: PetStateName.thinking);

class _FixedPrefs extends NotifyPrefsController {
  _FixedPrefs(this.value);
  final NotifyPrefs value;
  @override
  NotifyPrefs build() => value;
}

ProviderContainer _pushContainer({
  required NotifyPrefs prefs,
  String os = 'android',
  LiveActivity? activity,
}) {
  final container = ProviderContainer(
    overrides: [
      notifyPrefsProvider.overrideWith(() => _FixedPrefs(prefs)),
      operatingSystemProvider.overrideWithValue(os),
      petStateProvider.overrideWithValue(const PetState()),
      liveActivityProvider.overrideWithValue(activity),
    ],
  );
  addTearDown(container.dispose);
  return container;
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const methods = MethodChannel('dsh/mi_island');
  late List<MethodCall> calls;

  setUp(() {
    calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      return null;
    });
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(methods, null);
  });

  test('running shows the short state word as the compact chip, full title kept', () async {
    const longTitle = '把这套登录流程从开始到部署全都检查一遍';
    await MiIsland.forwardActivity(activity: _live(kind: LiveKind.running, title: longTitle, chip: '干活中'));
    expect(calls, hasLength(1));
    expect(calls.single.method, 'show');
    final args = calls.single.arguments as Map;
    expect(args['chip'], '干活中');
    expect(args['title'], longTitle);
    expect(args['ongoing'], true);
  });

  test('done and failed are not ongoing', () async {
    await MiIsland.forwardActivity(activity: _live(kind: LiveKind.done, chip: '完成'));
    expect((calls.single.arguments as Map)['ongoing'], false);
  });

  test('waiting stays ongoing', () async {
    await MiIsland.forwardActivity(activity: _live(kind: LiveKind.waiting, chip: '待确认'));
    expect((calls.single.arguments as Map)['ongoing'], true);
  });

  test('nothing hides the island', () async {
    await MiIsland.forwardActivity(activity: null);
    expect(calls.single.method, 'hide');
    expect((calls.single.arguments as Map)['id'], 'dsh-run');
  });

  test('show carries a supplied chip apart from the full title', () async {
    await MiIsland.show(id: 'x', title: '很长的完整会话标题', content: '正文', chip: '待确认');
    final args = calls.single.arguments as Map;
    expect(args['chip'], '待确认');
    expect(args['title'], '很长的完整会话标题');
  });

  group('LivePush wire keeps old maps and adds the island fields only when chosen', () {
    test('a plain push is unchanged', () {
      expect(const LivePush(enabled: false).toMap(), {'enabled': false});
      final plain = LivePush(enabled: true, packId: 'p', activity: _live(kind: LiveKind.running)).toMap();
      expect(plain.containsKey('miIsland'), isFalse);
      expect(plain.containsKey('miIslandAutoExpand'), isFalse);
    });

    test('the island style carries both fields; auto-expand keeps its value', () {
      final expanded = const LivePush(enabled: true, miIsland: true, miIslandAutoExpand: true).toMap();
      expect(expanded['miIsland'], true);
      expect(expanded['miIslandAutoExpand'], true);
      final collapsed = const LivePush(enabled: true, miIsland: true).toMap();
      expect(collapsed['miIsland'], true);
      expect(collapsed['miIslandAutoExpand'], false, reason: 'auto-expand default off still rides along');
    });

    test('equality and hash include the style and the setting', () {
      expect(const LivePush(enabled: true), const LivePush(enabled: true));
      expect(const LivePush(enabled: true) == const LivePush(enabled: true, miIsland: true), isFalse);
      expect(
        const LivePush(enabled: true, miIsland: true, miIslandAutoExpand: true) ==
            const LivePush(enabled: true, miIsland: true, miIslandAutoExpand: false),
        isFalse,
      );
      expect(
        const LivePush(enabled: true, miIsland: true, miIslandAutoExpand: true).hashCode,
        const LivePush(enabled: true, miIsland: true, miIslandAutoExpand: true).hashCode,
      );
    });
  });

  group('auto-expand preference', () {
    test('defaults off and persists under notify_mi_island_auto_expand', () async {
      SharedPreferences.setMockInitialValues({});
      final c = ProviderContainer();
      addTearDown(c.dispose);
      await c.read(notifyPrefsProvider.notifier).setMiIslandAutoExpand(true);
      expect(c.read(notifyPrefsProvider).miIslandAutoExpand, isTrue);
      expect((await SharedPreferences.getInstance()).getBool('notify_mi_island_auto_expand'), isTrue);
    });

    test('a record that never set it stays off; a stored on is read back', () async {
      SharedPreferences.setMockInitialValues({});
      final fresh = ProviderContainer();
      addTearDown(fresh.dispose);
      await fresh.read(notifyPrefsProvider.notifier).setEnabled(true);
      expect(fresh.read(notifyPrefsProvider).miIslandAutoExpand, isFalse);

      SharedPreferences.setMockInitialValues({'notify_mi_island_auto_expand': true});
      final upgraded = ProviderContainer();
      addTearDown(upgraded.dispose);
      await upgraded.read(notifyPrefsProvider.notifier).setEnabled(true);
      expect(upgraded.read(notifyPrefsProvider).miIslandAutoExpand, isTrue);
    });
  });

  group('livePushProvider', () {
    test('carries the island style and auto-expand on Android while it is on', () {
      final c = _pushContainer(
        prefs: const NotifyPrefs(loaded: true, enabled: true, live: false, miIsland: true, miIslandAutoExpand: true),
        activity: _live(kind: LiveKind.running),
      );
      final push = c.read(livePushProvider);
      expect(push.enabled, isFalse, reason: 'master && live keeps the old meaning');
      expect(push.miIsland, isTrue);
      expect(push.miIslandAutoExpand, isTrue);
      expect(push.activity, isNotNull, reason: 'the island alone still feeds the activity');
      final map = push.toMap();
      expect(map['miIsland'], true);
      expect(map['miIslandAutoExpand'], true);
    });

    test('turning auto-expand on changes the push and the wire', () {
      final activity = _live(kind: LiveKind.running);
      final collapsed = _pushContainer(
        prefs: const NotifyPrefs(loaded: true, miIsland: true),
        activity: activity,
      ).read(livePushProvider);
      final expanded = _pushContainer(
        prefs: const NotifyPrefs(loaded: true, miIsland: true, miIslandAutoExpand: true),
        activity: activity,
      ).read(livePushProvider);
      expect(collapsed == expanded, isFalse);
      expect(collapsed.toMap()['miIslandAutoExpand'], false);
      expect(expanded.toMap()['miIslandAutoExpand'], true);
    });

    test('default, master off, island off and non-Android all hide the fields', () {
      final hidden = <(String, ProviderContainer)>[
        ('default off', _pushContainer(prefs: const NotifyPrefs(loaded: true), activity: _live(kind: LiveKind.running))),
        (
          'master off',
          _pushContainer(
            prefs: const NotifyPrefs(loaded: true, enabled: false, miIsland: true, miIslandAutoExpand: true),
            activity: _live(kind: LiveKind.running),
          ),
        ),
        (
          'island off',
          _pushContainer(
            prefs: const NotifyPrefs(loaded: true, miIsland: false, miIslandAutoExpand: true),
            activity: _live(kind: LiveKind.running),
          ),
        ),
        (
          'not android',
          _pushContainer(
            prefs: const NotifyPrefs(loaded: true, miIsland: true, miIslandAutoExpand: true),
            os: 'ios',
            activity: _live(kind: LiveKind.running),
          ),
        ),
      ];
      for (final (name, c) in hidden) {
        final push = c.read(livePushProvider);
        expect(push.miIsland, isFalse, reason: name);
        expect(push.miIslandAutoExpand, isFalse, reason: name);
        final map = push.toMap();
        expect(map.containsKey('miIsland'), isFalse, reason: name);
        expect(map.containsKey('miIslandAutoExpand'), isFalse, reason: name);
      }
    });
  });
}
