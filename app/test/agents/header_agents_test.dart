// The header capsule next to a Lead with a team: its number is everyone the
// team page lists — the roster's teammates and the children the subagent tool
// dispatched, which the roster never names.

import 'package:dsh_app/state/agents_state.dart';
import 'package:dsh_app/ui/agents/header_agents.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import '../chat/support/harness.dart';
import 'support.dart';

Future<void> _pump(WidgetTester tester, HeaderAgents agents) async {
  usePhoneView(tester);
  await tester.pumpWidget(
    testApp(
      Scaffold(
        body: Align(
          alignment: Alignment.topLeft,
          child: HeaderAgentsKey(sessionId: parentId, agents: agents),
        ),
      ),
    ),
  );
  await pumpFrames(tester, 4);
}

void main() {
  setUpAll(loadTestFonts);

  testWidgets('the count includes the subagent tool\'s children', (tester) async {
    await _pump(
      tester,
      HeaderAgents(children: 3, otherChildren: 1, running: 1, team: sampleTeam(), leadId: parentId),
    );
    // Two teammates plus 查 CI 日志, which the roster doesn't name.
    expect(find.text('3'), findsOneWidget);
    expect(find.byTooltip('智能体团队，3 位成员'), findsOneWidget);
  });

  testWidgets('a team with only teammates keeps the roster count', (tester) async {
    await _pump(tester, HeaderAgents(children: 2, running: 0, team: sampleTeam(), leadId: parentId));
    expect(find.text('2'), findsOneWidget);
  });
}
