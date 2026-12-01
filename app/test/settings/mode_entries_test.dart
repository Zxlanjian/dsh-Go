// 设置 › 界面 › 模式: 伙伴小屋 and 酒馆's two switches. Off takes their ways in
// away (the 模式 sheet, the launch) and nothing else: her room and the tavern's
// cards stay on disk.
//
//   flutter test test/settings/mode_entries_test.dart

import 'package:dsh_app/state/app_mode_state.dart';
import 'package:dsh_app/state/engine_settings_state.dart';
import 'package:dsh_app/state/settings_state.dart';
import 'package:dsh_app/ui/modes/mode_switch.dart';
import 'package:dsh_app/ui/settings/interface_page.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../support/test_fonts.dart';

class _NoEngineSettings extends EngineSettingsController {
  @override
  Future<EngineSettings?> build() async => null;
}

Widget _app(Widget home) => ProviderScope(
  overrides: [engineSettingsProvider.overrideWith(_NoEngineSettings.new)],
  child: MaterialApp(
    debugShowCheckedModeBanner: false,
    theme: withTestFonts(buildLightTheme()),
    locale: const Locale('zh', 'CN'),
    supportedLocales: const [Locale('zh', 'CN'), Locale('en')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  ),
);

/// The preferences are read back after the first frame; the row is drawn with
/// the default (on) until they are.
Future<ProviderContainer> _loaded(WidgetTester tester, Finder anchor) async {
  await tester.pump();
  final container = ProviderScope.containerOf(tester.element(anchor));
  for (var i = 0; i < 20 && !container.read(settingsProvider).loaded; i++) {
    await tester.pump();
  }
  expect(container.read(settingsProvider).loaded, isTrue);
  await tester.pumpAndSettle();
  return container;
}

Finder _modeRow(AppMode mode) => find.byKey(ValueKey('mode-row-${mode.name}'));

Finder _startupSegment(String label) =>
    find.descendant(of: find.byKey(const ValueKey('mode-startup')), matching: find.text(label));

Finder _entrySwitch(String key) => find.descendant(of: find.byKey(ValueKey(key)), matching: find.byType(Switch));

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
    FlutterSecureStorage.setMockInitialValues({});
  });

  testWidgets('both modes are listed and both switches start on', (tester) async {
    await tester.pumpWidget(_app(const Scaffold(body: ModeSheet(current: AppMode.work, onOpen: _noop))));
    await _loaded(tester, find.byType(ModeSheet));

    expect(_modeRow(AppMode.work), findsOneWidget);
    expect(_modeRow(AppMode.companion), findsOneWidget);
    expect(_modeRow(AppMode.tavern), findsOneWidget);
    expect(_startupSegment('酒馆'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('a mode switched off leaves the 模式 sheet and the launch choice', (tester) async {
    SharedPreferences.setMockInitialValues({'show_companion': true, 'show_tavern': false});
    await tester.pumpWidget(_app(const Scaffold(body: ModeSheet(current: AppMode.work, onOpen: _noop))));
    await _loaded(tester, find.byType(ModeSheet));

    expect(_modeRow(AppMode.companion), findsOneWidget);
    expect(_modeRow(AppMode.tavern), findsNothing);
    expect(find.text('酒馆'), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('both switched off leave 工作 alone in the sheet', (tester) async {
    SharedPreferences.setMockInitialValues({'show_companion': false, 'show_tavern': false});
    await tester.pumpWidget(_app(const Scaffold(body: ModeSheet(current: AppMode.work, onOpen: _noop))));
    await _loaded(tester, find.byType(ModeSheet));

    expect(_modeRow(AppMode.work), findsOneWidget);
    expect(_modeRow(AppMode.companion), findsNothing);
    expect(_modeRow(AppMode.tavern), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('the interface switches persist, hide the row, and put it back', (tester) async {
    await tester.pumpWidget(_app(const InterfacePage()));
    final container = await _loaded(tester, find.byType(InterfacePage));

    await tester.ensureVisible(_entrySwitch('show-companion-entry'));
    expect(tester.widget<Switch>(_entrySwitch('show-companion-entry')).value, isTrue);
    await tester.tap(_entrySwitch('show-companion-entry'));
    await tester.pumpAndSettle();
    expect(container.read(settingsProvider).showCompanion, isFalse);
    expect((await SharedPreferences.getInstance()).getBool('show_companion'), isFalse);
    expect(tester.widget<Switch>(_entrySwitch('show-companion-entry')).value, isFalse);

    await tester.tap(_entrySwitch('show-companion-entry'));
    await tester.pumpAndSettle();
    expect(container.read(settingsProvider).showCompanion, isTrue);
    expect((await SharedPreferences.getInstance()).getBool('show_companion'), isTrue);

    await tester.ensureVisible(_entrySwitch('show-tavern-entry'));
    await tester.tap(_entrySwitch('show-tavern-entry'));
    await tester.pumpAndSettle();
    expect(container.read(settingsProvider).showTavern, isFalse);
    expect((await SharedPreferences.getInstance()).getBool('show_tavern'), isFalse);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('taking 酒馆 away also moves a launch out of it to 工作', (tester) async {
    SharedPreferences.setMockInitialValues({AppModeController.key: 'tavern'});
    await tester.pumpWidget(_app(const InterfacePage()));
    final container = await _loaded(tester, find.byType(InterfacePage));

    expect(container.read(appModeProvider).startup, AppMode.tavern);

    await tester.tap(_entrySwitch('show-tavern-entry'));
    await tester.pumpAndSettle();
    expect(container.read(appModeProvider).startup, AppMode.work);
    expect(find.text('酒馆'), findsNothing, reason: 'the launch switch does not offer a hidden mode');
    expect((await SharedPreferences.getInstance()).getString(AppModeController.key), 'work');
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('taking 伙伴小屋 away also moves a launch out of her room to 工作', (tester) async {
    SharedPreferences.setMockInitialValues({AppModeController.key: 'companion'});
    await tester.pumpWidget(_app(const InterfacePage()));
    final container = await _loaded(tester, find.byType(InterfacePage));

    await tester.tap(_entrySwitch('show-companion-entry'));
    await tester.pumpAndSettle();
    expect(container.read(appModeProvider).startup, AppMode.work);
    expect((await SharedPreferences.getInstance()).getString(AppModeController.key), 'work');
    await tester.pumpWidget(const SizedBox());
  });
}

void _noop(AppMode _) {}
