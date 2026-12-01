// 设置 › 界面 › 模式 › 伙伴小屋入口: off takes her fixed row out of the
// conversations drawer; on puts it back. Nothing else about her changes.
//
//   flutter test test/drawer/drawer_companion_entry_test.dart

import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/state/connection_state.dart';
import 'package:dsh_app/state/session_attention_state.dart';
import 'package:dsh_app/state/sessions_state.dart';
import 'package:dsh_app/state/settings_state.dart';
import 'package:dsh_app/state/workspaces_state.dart';
import 'package:dsh_app/ui/companion/companion_drawer_row.dart';
import 'package:dsh_app/ui/shell/home_shell.dart';
import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../shell/golden_harness.dart';
import '../workspace/support.dart';
import 'support.dart';

Future<void> _settle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 450));
  await tester.pump(const Duration(milliseconds: 450));
}

Future<void> _openDrawer(WidgetTester tester, {required bool showCompanion}) async {
  SharedPreferences.setMockInitialValues({});
  final host = DrawerHost();
  host.seedSession('s1', '修复登录按钮', DateTime.now());
  usePhoneSurface(tester);
  await tester.pumpWidget(
    goldenApp(
      brightness: Brightness.light,
      home: HomeShell(chatBuilder: (_) => const SizedBox.expand(), initiallyOpen: true),
      overrides: [
        activeConnectionProvider.overrideWithValue(AsyncData(workspaceHost(host))),
        localRuntimeProvider.overrideWith(() => FakeRuntime(const LocalRuntimeState(loaded: true, status: runningStatus))),
        settingsProvider.overrideWith(() => FakeSettings(AppSettings(loaded: true, showCompanion: showCompanion))),
        workspacePrefsProvider.overrideWith(() => FixedWorkspacePrefs(const WorkspacePrefs(loaded: true))),
        currentSessionProvider.overrideWith(() => FakeCurrentSession('s1')),
        pendingInteractionsProvider.overrideWith(() => FixedPending(const {})),
      ],
    ),
  );
  await _settle(tester);
}

void main() {
  testWidgets('her row sits in the drawer by default', (tester) async {
    await _openDrawer(tester, showCompanion: true);
    expect(find.byType(CompanionDrawerRow), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('switching her entry off takes the row out of the drawer', (tester) async {
    await _openDrawer(tester, showCompanion: false);
    expect(find.byType(CompanionDrawerRow), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });
}
