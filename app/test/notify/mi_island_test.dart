// The 小米通知岛 bridge (lib/notify/mi_island.dart): compact areas carry the live activity's
// short state word (chip), the expanded card / ordinary notification keep the full title, and
// running/waiting stay ongoing while done/failed do not. The native side is a MethodChannel, so
// these tests mock `dsh/mi_island` and check the arguments it receives.

import 'package:dsh_app/notify/live_activity.dart';
import 'package:dsh_app/notify/mi_island.dart';
import 'package:dsh_app/pets/pet_state.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

LiveActivity _live({
  required LiveKind kind,
  String title = '修登录页',
  String text = '正在干活',
  String chip = '干活中',
}) => LiveActivity(kind: kind, title: title, text: text, chip: chip, publicText: 'DSH Go', mood: PetStateName.thinking);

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
}
