// SPDX-FileCopyrightText: 2026 CikeSeven
// SPDX-License-Identifier: MIT
// See THIRD_PARTY_NOTICES.md.

import 'dart:async';

import 'package:flutter/material.dart';

import '../theme/motion.dart';

/// 流式输出末尾的呼吸竖线光标。
///
/// 作为 `WidgetSpan`(`PlaceholderAlignment.middle`)嵌进正文末尾:跟着换行走,
/// 不破坏 `SelectableText` 的可选中性;固定宽度不随字体度量抖动;
/// 透明度 1.0 ↔ 0.25 每 500ms 换一次:一秒两帧,不逐 vsync 出帧,刷新率能降下来。
class StreamingCursor extends StatefulWidget {
  const StreamingCursor({super.key, this.color, this.width = 2.5, this.height = 18});

  /// 默认 `colorScheme.primary`。
  final Color? color;
  final double width;

  /// 建议取正文行高的 ~72%。
  final double height;

  @override
  State<StreamingCursor> createState() => _StreamingCursorState();
}

class _StreamingCursorState extends State<StreamingCursor> with SingleTickerProviderStateMixin {
  /// 只当透明度的值用,从不 forward/repeat:没有 ticker 在跑。
  late final AnimationController _opacity = AnimationController(vsync: this, value: 1);
  Timer? _blink;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (AppMotion.reduced(context)) {
      _blink?.cancel();
      _blink = null;
      _opacity.value = 1;
    } else {
      _blink ??= Timer.periodic(const Duration(milliseconds: 500), (_) {
        _opacity.value = _opacity.value == 1 ? 0.25 : 1;
      });
    }
  }

  @override
  void dispose() {
    _blink?.cancel();
    _opacity.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final color = widget.color ?? Theme.of(context).colorScheme.primary;
    return FadeTransition(
      opacity: _opacity,
      child: Container(
        width: widget.width,
        height: widget.height,
        decoration: BoxDecoration(color: color, borderRadius: const BorderRadius.all(Radius.circular(1.5))),
      ),
    );
  }
}
