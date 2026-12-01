// The usage sheet's added figures (token split, session statistics, compaction
// button) and the balance surfaces staying hidden while signed out.

import 'package:dsh_app/state/balance_state.dart';
import 'package:dsh_app/state/notify_state.dart' show FlagController, appForegroundProvider;
import 'package:dsh_app/state/usage_state.dart';
import 'package:dsh_app/ui/chat/balance_widgets.dart';
import 'package:dsh_app/ui/chat/usage_sheet.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'support/harness.dart';

void main() {
  setUpAll(loadTestFonts);

  group('SessionUsage statistics', () {
    test('TTFT average and decode speed come from sessionStats', () {
      const usage = SessionUsage(
        ttftMs: 52200,
        ttftSteps: 2,
        decodeMs: 8000,
        decodeTokens: 96000,
        turns: 3,
        steps: 76,
      );
      expect(usage.firstToken, const Duration(milliseconds: 26100));
      expect(usage.tokensPerSecond, closeTo(12000, 1e-6));
    });

    test('no figures before any step reports them', () {
      const usage = SessionUsage(ttftMs: 0, ttftSteps: 0, decodeMs: 0, decodeTokens: 0);
      expect(usage.firstToken, isNull);
      expect(usage.tokensPerSecond, isNull);
    });
  });

  group('SubagentUsage', () {
    test('totals and cache hit over the children buckets', () {
      const usage = SubagentUsage(sessions: 4, uncachedInput: 1000, cacheRead: 9000, output: 500);
      expect(usage.input, 10000);
      expect(usage.total, 10500);
      expect(usage.cacheHitRate, closeTo(0.9, 1e-9));
      expect(usage.isEmpty, isFalse);
      expect(SubagentUsage.none.isEmpty, isTrue);
      expect(SubagentUsage.none.cacheHitRate, isNull);
    });
  });

  group('usage sheet sections', () {
    const usage = SessionUsage(
      uncachedInput: 50296,
      cacheRead: 15687261,
      cacheWrite: 797658,
      output: 95851,
      pressureTokens: 330900,
      contextWindow: 922000,
      turns: 3,
      steps: 76,
      llmMs: 1992000,
      toolMs: 2101000,
      ttftMs: 26100,
      ttftSteps: 1,
      decodeMs: 8000,
      decodeTokens: 96000,
    );

    Widget host(SessionUsage usage, {bool detail = false}) => testApp(
      Scaffold(
        body: SingleChildScrollView(
          child: SessionUsageSections(usage: usage, sessionId: 's1', sheet: true, detail: detail),
        ),
      ),
      overrides: [appForegroundProvider.overrideWith(() => FlagController(false))],
    );

    testWidgets('sheet: token split and session statistics', (tester) async {
      await tester.pumpWidget(host(usage));
      await tester.pumpAndSettle();
      expect(find.text('会话统计'), findsOneWidget);
      expect(find.text('共 3 轮 76 步'), findsOneWidget);
      expect(find.text('模型用时'), findsOneWidget);
      expect(find.text('工具调用用时'), findsOneWidget);
      expect(find.text('首 token 平均（TTFT）'), findsOneWidget);
      expect(find.text('输出速度（TPS）'), findsOneWidget);
      expect(find.textContaining('未命中'), findsOneWidget);
      expect(find.textContaining('读取缓存'), findsOneWidget);
      expect(find.text('压缩上下文'), findsOneWidget);
    });

    testWidgets('detail: context only, no duplicated token or statistics blocks', (tester) async {
      await tester.pumpWidget(host(usage, detail: true));
      await tester.pumpAndSettle();
      expect(find.text('累计输入'), findsNothing);
      expect(find.text('会话统计'), findsNothing);
      expect(find.text('压缩上下文'), findsOneWidget);
    });
  });

  group('balance surface when signed out', () {
    testWidgets('BalanceCard draws no value, hint, or top-up without a key or account', (tester) async {
      await tester.pumpWidget(
        testApp(
          const Scaffold(body: BalanceCard(title: 'DeepSeek 余额')),
          overrides: [balanceProvider.overrideWith(_NoKey.new)],
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('DeepSeek 余额'), findsNothing);
      expect(find.text('填写 API Key 后可查询余额'), findsNothing);
      expect(find.text('去充值'), findsNothing);
    });
  });
}

class _NoKey extends BalanceController {
  @override
  BalanceState build() => const BalanceState(status: BalanceStatus.noKey);

  @override
  Future<void> refresh() async {}
}
