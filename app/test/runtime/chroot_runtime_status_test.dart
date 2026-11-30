import 'package:dsh_app/diagnostics/diagnostics_bundle.dart';
import 'package:dsh_app/diagnostics/diagnostics_markdown.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/state/settings_state.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  group('chroot launch status parsing', () {
    test('an old native omits the fields: hidden and default off', () {
      final s = RuntimeStatus.fromMap({'phase': 'installed'});
      expect(s.chrootEngineSupported, isFalse);
      expect(s.chrootEngineEnabled, isFalse);
      expect(s.chrootEngineAvailable, isFalse);
      expect(s.chrootEngineUnavailableReason, isNull);
    });

    test('available is supported and off by default', () {
      final s = RuntimeStatus.fromMap({'phase': 'installed', 'chrootEngineAvailable': true});
      expect(s.chrootEngineSupported, isTrue);
      expect(s.chrootEngineAvailable, isTrue);
      expect(s.chrootEngineEnabled, isFalse);
      expect(s.chrootEngineUnavailableReason, isNull);
    });

    test('chosen but unavailable keeps the choice and the reason so it can be turned off', () {
      final s = RuntimeStatus.fromMap({
        'phase': 'installed',
        'chrootEngineEnabled': true,
        'chrootEngineAvailable': false,
        'chrootEngineUnavailableReason': 'chrootRootRequired',
      });
      expect(s.chrootEngineSupported, isTrue);
      expect(s.chrootEngineEnabled, isTrue);
      expect(s.chrootEngineAvailable, isFalse);
      expect(s.chrootEngineUnavailableReason, 'chrootRootRequired');
    });

    test('launch diagnostics carry the chroot fields for the bundle', () {
      final s = RuntimeStatus.fromMap({
        'phase': 'running',
        'chrootEngineEnabled': true,
        'chrootEngineAvailable': true,
      });
      expect(s.launchDiagnostics['chrootEngineEnabled'], isTrue);
      expect(s.launchDiagnostics['chrootEngineAvailable'], isTrue);
      expect(s.launchDiagnostics.containsKey('chrootEngineUnavailableReason'), isTrue);
    });
  });

  group('diagnostics markdown names chroot, never compatible launch', () {
    DiagnosticsSnapshot snap(RuntimeStatus status) =>
        DiagnosticsSnapshot(at: DateTime(2026, 11, 30, 17, 30), status: status, settings: const AppSettings());

    test('an observed chroot run', () {
      final text = diagnosticsMarkdown(
        snap(const RuntimeStatus(phase: RuntimePhase.running, currentExecutionMode: 'chroot')),
      );
      expect(text, contains('- 启动方式：chroot'));
      expect(text, isNot(contains('启动方式：proot')));
    });

    test('chosen but not yet observed is not reported as proot', () {
      final text = diagnosticsMarkdown(
        snap(const RuntimeStatus(phase: RuntimePhase.installed, chrootEngineEnabled: true)),
      );
      expect(text, contains('- 启动方式：chroot（未观测）'));
      expect(text, isNot(contains('启动方式：proot')));
    });

    test('a compatible run still reads proot', () {
      final text = diagnosticsMarkdown(
        snap(const RuntimeStatus(phase: RuntimePhase.running, currentExecutionMode: 'proot')),
      );
      expect(text, contains('- 启动方式：proot'));
    });
  });
}
