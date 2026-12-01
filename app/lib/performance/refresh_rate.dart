import 'dart:async';
import 'dart:io' show Platform;

import 'package:clock/clock.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import 'performance_policy.dart';

/// Tells the platform when the app wants the screen's fastest refresh rate.
///
/// [RefreshRateMode.auto]: while the app is moving — scrolling, gestures, page transitions —
/// the window asks for the fastest mode at its resolution; after [idleAfter] without a frame
/// it drops the preference and the system decides again. [RefreshRateMode.max] keeps it
/// pinned; [RefreshRateMode.system] never declares one.
///
/// Some ROMs (HyperOS, OriginOS, ColorOS) cap third-party apps at 60 Hz unless the app
/// asks, and once it does they show the per-app refresh-rate switch as an in-app setting
/// — so the app has to offer the choice itself, including handing the decision back.
///
/// Both platforms follow motion and not any frame: several frames in a row at animation
/// cadence ([motionFrames] gaps of at most the OS's own threshold). A frame here or there —
/// streamed output, a rebuild, a blinking cursor — doesn't start it or hold it up; a run of
/// them does, so a motion that no finger began costs about [motionFrames] frames at the old
/// rate at its start. Android on a 120 Hz phone used to ask on the first frame, and streaming
/// output produces one every 32 ms, so a running turn held the panel at 120 Hz for as long as
/// it streamed. There the threshold is [androidMotionGap], above that publish cadence and
/// under every animation cadence a 60 Hz or faster panel produces.
///
/// On HarmonyOS asking is a real cost rather than a preference: its Flutter engine votes its
/// own rate (120 under a finger, 60 from 3 s after), and a vote that isn't renewed lapses, so
/// there it is renewed about once a second. Android keeps the mode until it is released.
class RefreshRateService {
  RefreshRateService._();

  static final RefreshRateService instance = RefreshRateService._();

  /// The channel MainActivity already serves for the app.
  @visibleForTesting
  static MethodChannel channel = const MethodChannel('dsh/app');

  /// The OS by Dart's name for it, so a test can be on another one.
  @visibleForTesting
  static String operatingSystem = Platform.operatingSystem;

  /// How long after the last frame the preference is released.
  static const idleAfter = Duration(milliseconds: 700);

  /// HarmonyOS: frames this close together are animating. 20 fps, so a panel the system
  /// has lowered to 30 Hz still counts, and a cursor's half-second blink never does.
  static const motionGap = Duration(milliseconds: 50);

  /// Android: the same test at 40 fps. A turn's output publishes every 32 ms, so every
  /// animation cadence a 60/90/120 Hz panel produces is under it and streaming stays above.
  /// A panel the system has already lowered to 30 Hz has nothing faster to give.
  static const androidMotionGap = Duration(milliseconds: 25);

  /// This many such gaps in a row are motion.
  static const motionFrames = 3;

  /// HarmonyOS: how often motion says so again. The native side stops by itself without it,
  /// so a UI thread that stops answering can't leave 120 running.
  static const renewEvery = Duration(seconds: 1);

  RefreshRateMode _mode = RefreshRateMode.auto;
  bool _active = false;
  bool _started = false;
  Timer? _idle;

  /// One timer per idle stretch, not one per frame: a held frame's time stamp, the
  /// clock's time for it, and the latest frame held since. On firing the timer
  /// waits out whatever is left after that latest frame.
  Duration _anchor = Duration.zero;
  DateTime _anchorAt = DateTime(0);
  Duration _heldAt = Duration.zero;
  Duration _lastFrame = Duration.zero;
  Duration _renewedAt = Duration.zero;
  int _motionRun = 0;

  RefreshRateMode get mode => _mode;

  /// Registers the frame listener and sends the initial mode. Safe to call twice.
  void start() {
    if (_started || _systemDecides) return;
    _started = true;
    // Widget tests have no platform side and must not leave timers behind; the mode is
    // still sent so a test can assert the channel traffic.
    if (!_testing) WidgetsBinding.instance.addPersistentFrameCallback(_onFrame);
    _sendMode();
  }

  static bool get _testing => Platform.environment.containsKey('FLUTTER_TEST');

  /// HarmonyOS renews its vote; Android keeps the mode until it is released.
  static bool get _harmony => operatingSystem == 'ohos';

  /// Frames this close together are animating, at this OS's threshold.
  static Duration get _gap => _harmony ? motionGap : androidMotionGap;

  /// iOS paces frames itself (ProMotion); nothing to ask for.
  static bool get _systemDecides => operatingSystem == 'ios';

  /// Called by the settings row and by the stored preference after launch.
  Future<void> setMode(RefreshRateMode mode) async {
    if (_mode == mode || _systemDecides) return;
    _mode = mode;
    _idle?.cancel();
    _idle = null;
    if (mode != RefreshRateMode.auto) _active = false;
    _sendMode();
  }

  void _onFrame(Duration timeStamp) {
    if (_mode != RefreshRateMode.auto) return;
    _motionRun = timeStamp - _lastFrame <= _gap ? _motionRun + 1 : 0;
    _lastFrame = timeStamp;
    if (_motionRun < motionFrames) return;
    _hold(timeStamp);
    // HarmonyOS drops the vote unless it is renewed; Android keeps the mode until it is
    // released, so there one ask is the whole story and a second would be traffic for nothing.
    if (_active && (!_harmony || timeStamp - _renewedAt < renewEvery)) return;
    _active = true;
    _renewedAt = timeStamp;
    _sendActive(true);
  }

  /// Releases [idleAfter] after the frame at [timeStamp], unless a later one is held.
  void _hold(Duration timeStamp) {
    _heldAt = timeStamp;
    if (_idle != null) return;
    _anchor = timeStamp;
    _anchorAt = clock.now();
    _idle = Timer(idleAfter, _idleCheck);
  }

  /// Measured from now, so a timer that ran late doesn't add its delay.
  void _idleCheck() {
    final lastAt = _anchorAt.add(_heldAt - _anchor);
    final left = idleAfter - clock.now().difference(lastAt);
    if (left > Duration.zero) {
      _anchor = _heldAt;
      _anchorAt = lastAt;
      _idle = Timer(left, _idleCheck);
      return;
    }
    _idle = null;
    _release();
  }

  void _release() {
    if (!_active) return;
    _active = false;
    _sendActive(false);
  }

  void _sendMode() => _send('setRefreshRateMode', {'mode': _mode.name});

  void _sendActive(bool active) => _send('setFrameActive', {'active': active});

  void _send(String method, Map<String, Object?> arguments) {
    unawaited(channel.invokeMethod<void>(method, arguments).catchError((Object _) {}));
  }

  /// Test seam: a frame, since tests don't register the listener.
  @visibleForTesting
  void frameForTest(Duration timeStamp) => _onFrame(timeStamp);

  /// Test seam: forget the listener, the timer and the current mode.
  @visibleForTesting
  void resetForTest() {
    _idle?.cancel();
    _idle = null;
    _mode = RefreshRateMode.auto;
    _active = false;
    _started = false;
    _lastFrame = Duration.zero;
    _renewedAt = Duration.zero;
    _motionRun = 0;
  }
}
