// Selecting an error's text (its details, a tool result) asks the list to
// reveal the caret. The centered viewport answered that with an offset short
// by its anchor, so the list jumped — and from near the end it landed at the
// bottom. Copied error information must leave the reading position alone.

import 'package:dsh_app/state/chat_state.dart';
import 'package:dsh_app/ui/chat/chat_list.dart';
import 'package:dsh_app/ui/chat/widgets/notice_row.dart';
import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'support/harness.dart';
import 'support/sample_chat.dart';

const _failure = LlmFailure(code: 'SERVER', message: 'upstream returned HTTP 500 after 3 retries');

/// Six exchanges, the turn's error, then eight more: the error sits in the
/// middle of a conversation long enough to scroll.
List<ChatItem> _conversation() {
  final items = <ChatItem>[];
  var seq = 1;
  for (var i = 1; i <= 6; i++) {
    items.add(user(seq++, '第 $i 个问题'));
    items.add(assistant(seq++, '第 $i 个回答。${'内容。' * 12}'));
  }
  items.add(NoticeChatItem(seq: seq++, kind: 'error', text: '上游返回 500', failure: _failure));
  for (var i = 7; i <= 14; i++) {
    items.add(user(seq++, '第 $i 个问题'));
    items.add(assistant(seq++, '第 $i 个回答。${'内容。' * 12}'));
  }
  return items;
}

ScrollPosition _position(WidgetTester tester) =>
    tester.widget<CustomScrollView>(find.byType(CustomScrollView)).controller!.position;

Future<ScrollPosition> _open(WidgetTester tester, {List<ChatItem>? items}) async {
  usePhoneView(tester);
  final copied = <String>[];
  tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
    if (call.method == 'Clipboard.setData') copied.add('${(call.arguments as Map)['text']}');
    return null;
  });
  addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
  _copied = copied;
  final harness = ChatHarness(
    session: 's1',
    states: {'s1': ChatState(loading: false, items: items ?? _conversation())},
  );
  await tester.pumpWidget(
    testApp(
      const Scaffold(body: ChatList(sessionId: 's1', topInset: 24, bottomInset: 0)),
      overrides: harness.overrides,
    ),
  );
  await pumpFrames(tester, 6);
  _controller = harness.controllers['s1']!;
  return _position(tester);
}

List<String> _copied = const [];
FakeChatController? _controller;

void main() {
  setUpAll(loadTestFonts);

  testWidgets('copying an error keeps the reading position', (tester) async {
    final position = await _open(tester);
    final notice = find.byType(NoticeRow);
    // Up to the turn that failed: the list leaves the bottom, as a reader
    // copying an error does.
    for (var i = 0; i < 10 && notice.evaluate().isEmpty; i++) {
      await tester.drag(find.byType(CustomScrollView), const Offset(0, 220));
      await pumpFrames(tester, 3);
    }
    expect(notice, findsOneWidget, reason: 'the error row is on screen');
    await tester.tap(notice, warnIfMissed: false);
    await pumpFrames(tester, 8);
    final details = find.byWidgetPredicate(
      (widget) => widget is SelectableText && (widget.data ?? '').contains(_failure.message),
    );
    expect(details, findsOneWidget, reason: 'the error details expand under the row');

    final before = position.pixels;
    expect(position.maxScrollExtent - before, greaterThan(100), reason: 'not near the bottom');

    // Long-pressing selects the text (the caret reveal that used to jump).
    await tester.longPress(details);
    await pumpFrames(tester, 8);
    expect(position.pixels, closeTo(before, .5), reason: 'selecting the error does not move the list');

    await tester.tap(find.text('复制'));
    await pumpFrames(tester, 8);
    expect(position.pixels, closeTo(before, .5), reason: 'copying it does not move the list either');
    // The press selected the word under it; the copy took that selection.
    expect(_copied, hasLength(1));
    expect(_copied.single, isNotEmpty);
    expect(_failure.message, contains(_copied.single));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('a new reply still follows the bottom', (tester) async {
    final position = await _open(tester);
    final items = _conversation();
    _controller!.emit(
      ChatState(
        loading: false,
        items: [
          ...items,
          user(items.length + 1, '还有一个问题'),
          assistant(items.length + 2, '回答。${'内容。' * 20}'),
        ],
      ),
    );
    await pumpFrames(tester, 8);
    expect(position.maxScrollExtent - position.pixels, lessThan(1), reason: 'a pinned list follows new rows');
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
