import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/ui/settings/direct_engine_settings.dart';
import 'package:dsh_app/ui/settings/settings_widgets.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/test_fonts.dart';

class _Runtime extends LocalRuntimeController {
  _Runtime(this.initial, {this.loaded = true});
  final RuntimeStatus initial;
  final bool loaded;
  @override
  LocalRuntimeState build() => LocalRuntimeState(status: initial, loaded: loaded);
}

class _Bridge extends RuntimeBridge {
  final chrootChanges = <bool>[];
  bool fail = false;
  @override
  Future<void> setChrootEngine(bool enabled) async {
    chrootChanges.add(enabled);
    if (fail) throw StateError('native rejected transition');
  }
}

void main() {
  final l10n = lookupL10n(AppLocale.zhCN);
  const key = ValueKey('phone-chroot-engine');

  Future<void> show(WidgetTester tester, RuntimeStatus status, _Bridge bridge) async {
    tester.view.physicalSize = const Size(320, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [
          localRuntimeProvider.overrideWith(() => _Runtime(status)),
          runtimeBridgeProvider.overrideWithValue(bridge),
        ],
        child: MaterialApp(
          theme: withTestFonts(buildLightTheme()),
          locale: AppLocale.zhCN,
          supportedLocales: AppLocale.supported,
          localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
          home: const Scaffold(body: SingleChildScrollView(child: DirectEngineSettings())),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  SettingsSwitchTile chrootTile(WidgetTester tester) => tester.widget<SettingsSwitchTile>(find.byKey(key));

  testWidgets('available and off by default switches on through the bridge', (tester) async {
    final bridge = _Bridge();
    await show(tester, const RuntimeStatus(phase: RuntimePhase.installed, chrootEngineSupported: true, chrootEngineAvailable: true), bridge);
    final tile = chrootTile(tester);
    expect(find.byKey(key), findsOneWidget);
    expect(tile.value, isFalse);
    expect(tile.subtitle, l10n.phoneChrootHint);
    expect(tile.onChanged, isNotNull);
    await tester.tap(find.byKey(key));
    await tester.pumpAndSettle();
    expect(bridge.chrootChanges, [true]);
  });

  for (final (reason, expected) in [
    ('chrootNotBundled', l10n.phoneChrootReasonNotBundled),
    ('chrootServiceUnavailable', l10n.phoneChrootReasonServiceUnavailable),
    ('chrootPermissionRequired', l10n.phoneChrootReasonPermissionRequired),
    ('chrootRootRequired', l10n.phoneChrootReasonRootRequired),
  ]) {
    testWidgets('unavailable ($reason) explains it and cannot be switched on', (tester) async {
      await show(
        tester,
        RuntimeStatus(phase: RuntimePhase.installed, chrootEngineSupported: true, chrootEngineUnavailableReason: reason),
        _Bridge(),
      );
      final tile = chrootTile(tester);
      expect(tile.value, isFalse);
      expect(tile.subtitle, expected);
      expect(tile.onChanged, isNull);
    });
  }

  testWidgets('unavailable but already chosen can still be turned off', (tester) async {
    final bridge = _Bridge();
    await show(
      tester,
      const RuntimeStatus(
        phase: RuntimePhase.installed,
        chrootEngineSupported: true,
        chrootEngineEnabled: true,
        chrootEngineUnavailableReason: 'chrootRootRequired',
      ),
      bridge,
    );
    final tile = chrootTile(tester);
    expect(tile.value, isTrue);
    expect(tile.subtitle, l10n.phoneChrootReasonRootRequired);
    expect(tile.onChanged, isNotNull);
    await tester.tap(find.byKey(key));
    await tester.pumpAndSettle();
    expect(bridge.chrootChanges, [false]);
  });

  testWidgets('a running or busy engine prevents changes', (tester) async {
    for (final phase in [RuntimePhase.running, RuntimePhase.starting, RuntimePhase.stopping]) {
      await show(
        tester,
        RuntimeStatus(
          phase: phase,
          chrootEngineSupported: true,
          chrootEngineAvailable: true,
          chrootEngineEnabled: true,
        ),
        _Bridge(),
      );
      final tile = chrootTile(tester);
      expect(tile.onChanged, isNull, reason: '$phase');
      expect(tile.subtitle, l10n.phoneDirectStopFirst, reason: '$phase');
      await tester.pumpWidget(const SizedBox.shrink());
    }
  });

  testWidgets('an old native without the fields never shows the setting', (tester) async {
    await show(tester, const RuntimeStatus(phase: RuntimePhase.installed), _Bridge());
    expect(find.byKey(key), findsNothing);
  });

  testWidgets('a rejected change leaves the switch unchanged and tells the person', (tester) async {
    final bridge = _Bridge()..fail = true;
    await show(tester, const RuntimeStatus(phase: RuntimePhase.installed, chrootEngineSupported: true, chrootEngineAvailable: true), bridge);
    await tester.tap(find.byKey(key));
    await tester.pumpAndSettle();
    expect(chrootTile(tester).value, isFalse);
    expect(find.text(l10n.phoneDirectChangeFailed), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
