// Rendering regression for the dock above the composer (task-5).
//
// The whole chat dock — folded, mid-transition, fully spread, a single bar, a
// bar's list opened, and a card inserted while spread — is laid as solid,
// opaque, unblurred, shadow-free rounded cards (GlassFlatScope). As glass any
// of these states gets clipped/faded/overlapped and bakes a dark, near-square
// block: a BackdropFilter inside an opacity layer samples nothing and the card
// rectangle goes dark, and the even-odd shadow is cut by the clip into dark
// square corners. Glass OUTSIDE the dock (composer, header, sheets) is
// unaffected — the last test is a control proving that.
//
// Tests assert the rendering contract (not just heights):
//  - no BackdropFilter anywhere under the dock, in every state above;
//  - along one inner line across each card (both ends + middle) the pixels stay
//    light with no cliff — a dark block (grey ~190-210) is caught as both a low
//    value and an end-vs-centre drop, avoiding outline/text pixels.
//
// CI exports comparable screenshots (synthetic, no private images):
//   DSH_DOCK_CAPTURE_DIR=$RUNNER_TEMP/dock-views \
//     flutter test test/chat/dock/dock_shadow_regression_test.dart
// writes {folded,mid-transition,expanded,todo-open,insert-3}.png there.

import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;

import 'package:dsh_app/state/goal_dock_state.dart';
import 'package:dsh_app/ui/chat/dock/dock_pill.dart';
import 'package:dsh_app/ui/chat/dock/dock_stack.dart';
import 'package:dsh_app/ui/chat/dock/goal_bar.dart';
import 'package:dsh_app/ui/chat/dock/todo_bar.dart';
import 'package:dsh_app/ui/chat/widgets/activity_strip.dart';
import 'package:dsh_app/ui/chat/widgets/live_clock.dart';
import 'package:dsh_app/ui/chat/widgets/whale_tail.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:dsh_client/dsh_client.dart' show GoalActivation;
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/harness.dart';
import 'support/dock_harness.dart' show dockNow, dockStrip, todosRunning;
import 'support/goal_fakes.dart' show goalOf;

// A non-empty, contrasting page behind the dock (a mid-tone lavender, not
// transparent and not white) so a baked dark block reads clearly in the PNG.
// Luminance ~229, above the 216 probe threshold, so a stray sample that lands
// on the page (e.g. a scaled peek card's untransformed rect) can't read as a
// dark block; the cards stay near-white (~252) and a baked grey block (~190-210)
// is clearly darker than both.
const _pageColor = Color(0xFFDCE2F2);

const _deckWidth = 360.0;
const _boxHeight = 320.0;

typedef _Shot = ({Uint8List rgba, int width, int height});

/// The chrome circle button beside the front card (「自动允许中」 / 「完全权限」).
Widget _sideChip() => GlassSurface(
  tier: GlassTier.chrome,
  circle: true,
  child: SizedBox.square(
    dimension: DockMetrics.height,
    child: const Icon(Icons.warning_amber_rounded, size: DockGlyph.iconSize),
  ),
);

List<Widget> _bars() => [
  TodoBar(summary: TodoDockSummary.of(todosRunning, running: true)!),
  GoalBar(goal: DockGoal(projection: goalOf(), activation: GoalActivation.armed), onTap: () {}),
  ActivityStrip(activity: dockStrip()),
];

Widget _deckOf({required GlobalKey capture, required int count}) => RepaintBoundary(
  key: capture,
  child: Container(
    width: _deckWidth,
    height: _boxHeight,
    color: _pageColor,
    alignment: Alignment.bottomCenter,
    child: DockStack(cards: _bars().take(count).toList(), accessory: _sideChip()),
  ),
);

Future<void> _pump(
  WidgetTester tester,
  Widget child, {
  double dpr = 2,
}) async {
  tester.view.devicePixelRatio = dpr;
  tester.view.physicalSize = Size(440 * dpr, 440 * dpr);
  addTearDown(tester.view.reset);
  await tester.pumpWidget(testApp(Scaffold(body: Center(child: child))));
  await pumpFrames(tester, 6);
}

/// Captures [capture] at 1:1 in a single real-async turn, writing a PNG when
/// `DSH_DOCK_CAPTURE_DIR` is set; returns raw RGBA + size.
Future<_Shot> _capture(WidgetTester tester, GlobalKey capture, {String? pngName}) async {
  final dpr = tester.view.devicePixelRatio;
  final result = await tester.runAsync(() async {
    final boundary = capture.currentContext!.findRenderObject()! as RenderRepaintBoundary;
    final image = await boundary.toImage(pixelRatio: dpr).timeout(const Duration(seconds: 20));
    try {
      final dir = Platform.environment['DSH_DOCK_CAPTURE_DIR'];
      if (pngName != null && dir != null) {
        final png = await image.toByteData(format: ui.ImageByteFormat.png);
        if (png != null) {
          Directory(dir).createSync(recursive: true);
          File('$dir/$pngName.png').writeAsBytesSync(png.buffer.asUint8List());
        }
      }
      final rgba = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
      return (rgba: rgba!.buffer.asUint8List(), width: image.width, height: image.height);
    } finally {
      image.dispose();
    }
  });
  return result!;
}

/// Luminance at the sample points along one inner line near [card]'s top
/// (inside the fill, above any text, off the hairline/outline): both ends and
/// the middle. Returns (min, max).
({double min, double max}) _lineLums(_Shot shot, Offset origin, Rect card, double dpr) {
  final py = ((card.top - origin.dy) * dpr + 3 * dpr).round();
  var lo = 255.0, hi = 0.0;
  for (final f in const [0.12, 0.30, 0.50, 0.70, 0.88]) {
    final px = ((card.left - origin.dx) * dpr + card.width * f * dpr).round();
    if (px < 0 || px >= shot.width || py < 0 || py >= shot.height) continue;
    final i = (py * shot.width + px) * 4;
    final lum = (shot.rgba[i] + shot.rgba[i + 1] + shot.rgba[i + 2]) / 3;
    lo = math.min(lo, lum);
    hi = math.max(hi, lum);
  }
  return (min: lo, max: hi);
}

/// The folded deck's peek band over the colour page: sample the lower peek
/// card's body (never its hairline, never text) at both ends and the middle.
/// Geometry-based (the peek card is scaled, so its widget rect would be off).
void _expectFoldedPeekClean(_Shot shot, double dpr) {
  final peekBand = 2 * DockStackMetrics.peek; // 12
  final dockTop = shot.height - ((peekBand + DockMetrics.height) * dpr).round();
  final y = (dockTop + peekBand * dpr * 0.75).round(); // middle of the lower peek
  var lo = 255.0, hi = 0.0;
  for (final f in const [0.13, 0.17, 0.30, 0.50, 0.70, 0.83, 0.87]) {
    final x = (shot.width * f).round();
    final i = (y * shot.width + x) * 4;
    final lum = (shot.rgba[i] + shot.rgba[i + 1] + shot.rgba[i + 2]) / 3;
    lo = math.min(lo, lum);
    hi = math.max(hi, lum);
  }
  expect(lo, greaterThanOrEqualTo(216),
      reason: 'folded peek band should stay light; darkest=${lo.toStringAsFixed(0)} (a baked grey ~190-210 block fails)');
  expect(hi - lo, lessThanOrEqualTo(16),
      reason: 'folded peek ends vs centre cliff=${(hi - lo).toStringAsFixed(0)}');
}

void _expectCleanTop(
  WidgetTester tester,
  GlobalKey capture,
  _Shot shot,
  Type cardType, {
  required String reason,
}) {
  final origin = tester.getRect(find.byKey(capture)).topLeft;
  final card = tester.getRect(find.byType(cardType));
  final l = _lineLums(shot, origin, card, tester.view.devicePixelRatio);
  expect(l.min, greaterThanOrEqualTo(216), reason: '$reason (darkest=${l.min.toStringAsFixed(0)}; a grey ~190-210 block reads as a baked shadow)');
  expect(l.max - l.min, lessThanOrEqualTo(16), reason: '$reason (ends vs centre cliff=${(l.max - l.min).toStringAsFixed(0)})');
}

Finder _backdropIn([Type? type]) => type == null
    ? find.byType(BackdropFilter)
    : find.descendant(of: find.byType(type), matching: find.byType(BackdropFilter));

/// A host whose visible card count can be bumped at runtime, to insert a card
/// while the deck is spread.
class _DeckHost extends StatefulWidget {
  const _DeckHost({super.key, required this.capture});
  final GlobalKey capture;
  @override
  State<_DeckHost> createState() => _DeckHostState();
}

class _DeckHostState extends State<_DeckHost> {
  int count = 2;
  void insertOne() => setState(() => count = math.min(3, count + 1));
  @override
  Widget build(BuildContext context) => _deckOf(capture: widget.capture, count: count);
}

void main() {
  setUpAll(() async {
    await loadTestFonts();
    await WhaleSprites.load();
  });
  setUp(() {
    SharedPreferences.setMockInitialValues({});
    runClock = () => dockNow;
  });
  tearDown(() => runClock = DateTime.now);

  testWidgets('folded deck: flat, no backdrop, clean peek line', (tester) async {
    final capture = GlobalKey();
    await _pump(tester, _deckOf(capture: capture, count: 3));
    expect(_backdropIn(DockStack), findsNothing);
    expect(_backdropIn(TodoBar), findsNothing);
    expect(_backdropIn(GoalBar), findsNothing);
    expect(find.byType(ActivityStrip), findsOneWidget);

    final shot = await _capture(tester, capture, pngName: 'folded');
    _expectFoldedPeekClean(shot, tester.view.devicePixelRatio);
  });

  testWidgets('a single bar is flat too (no glass anywhere in the dock)', (tester) async {
    final capture = GlobalKey();
    await _pump(tester, _deckOf(capture: capture, count: 1));
    expect(find.byType(TodoBar), findsOneWidget);
    expect(_backdropIn(DockStack), findsNothing);
    expect(_backdropIn(TodoBar), findsNothing);
  });

  testWidgets('mid-transition, fully spread, and the todo list opened: all flat', (tester) async {
    final capture = GlobalKey();
    await _pump(tester, _deckOf(capture: capture, count: 3));

    await tester.tap(find.byType(ActivityStrip)); // tap the visible front card to spread the deck
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 150)); // ~44% of 340ms
    expect(_backdropIn(TodoBar), findsNothing, reason: 'mid-transition must stay flat');
    await _capture(tester, capture, pngName: 'mid-transition');

    await pumpFrames(tester, 20); // finish spreading
    expect(_backdropIn(DockStack), findsNothing, reason: 'a spread column is still flat');
    final spreadShot = await _capture(tester, capture, pngName: 'expanded');
    _expectCleanTop(tester, capture, spreadShot, TodoBar, reason: 'spread top card');

    // Open the real TodoBar's checklist in place (tap): the taller card must
    // stay flat too, with a clean top line.
    final closedHeight = tester.getSize(find.byType(TodoBar)).height;
    await tester.tap(find.byType(TodoBar));
    await pumpFrames(tester, 8);
    expect(tester.getSize(find.byType(TodoBar)).height, greaterThan(closedHeight));
    expect(_backdropIn(TodoBar), findsNothing, reason: 'an opened todo card must stay flat');
    final openShot = await _capture(tester, capture, pngName: 'todo-open');
    _expectCleanTop(tester, capture, openShot, TodoBar, reason: 'opened todo card');
  });

  testWidgets('a card inserted while spread stays flat and clean', (tester) async {
    final capture = GlobalKey();
    final host = GlobalKey<_DeckHostState>();
    await _pump(tester, _DeckHost(key: host, capture: capture));

    await tester.tap(find.byType(GoalBar)); // the front card in this two-card deck
    await pumpFrames(tester, 20); // spread with 2 cards
    host.currentState!.insertOne(); // insert the 3rd card while spread
    await pumpFrames(tester, 8);

    expect(find.byType(ActivityStrip), findsOneWidget);
    expect(_backdropIn(DockStack), findsNothing, reason: 'the inserted card must not be glass');
    final shot = await _capture(tester, capture, pngName: 'insert-3');
    _expectCleanTop(tester, capture, shot, ActivityStrip, reason: 'inserted card while spread');
  });

  testWidgets('control: a glass surface outside the dock still blurs', (tester) async {
    final key = GlobalKey();
    await _pump(
      tester,
      GlassSurface(
        key: key,
        tier: GlassTier.chrome,
        stadium: true,
        child: const Padding(padding: EdgeInsets.all(12), child: Text('glass outside the dock')),
      ),
    );
    // GlassFlatScope is scoped to the dock: an independent glass keeps its blur.
    expect(find.descendant(of: find.byKey(key), matching: find.byType(BackdropFilter)), findsWidgets);
  });
}
