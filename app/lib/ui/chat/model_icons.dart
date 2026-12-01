import 'package:flutter/widgets.dart';

import '../theme/app_icons.dart';
import 'model_icons.g.dart';

/// The vendors whose marks the model sheet draws (lobe-icons, see `model_icons.g.dart`).
enum ModelBrand {
  deepseek,
  openai,
  claude,
  gemini,
  qwen,
  zhipu,
  kimi,
  doubao,
  minimax,
  grok,
  meta,
  mistral;

  List<ModelIconLayer> get layers => switch (this) {
    deepseek => ModelIconPaths.deepseek,
    openai => ModelIconPaths.openai,
    claude => ModelIconPaths.claude,
    gemini => ModelIconPaths.gemini,
    qwen => ModelIconPaths.qwen,
    zhipu => ModelIconPaths.zhipu,
    kimi => ModelIconPaths.kimi,
    doubao => ModelIconPaths.doubao,
    minimax => ModelIconPaths.minimax,
    grok => ModelIconPaths.grok,
    meta => ModelIconPaths.meta,
    mistral => ModelIconPaths.mistral,
  };
}

/// Words that name a vendor, each at the start of a word (`chatglm` but not `xglm`), so a
/// gateway's `group/gpt-5` or `openrouter/z-ai/glm-4.6` still finds it. The short ones that
/// open common words (`o1`, `meta`, `xai`) must also end one.
const _keywords = <ModelBrand, List<String>>{
  ModelBrand.deepseek: ['deepseek'],
  ModelBrand.openai: ['openai', 'chatgpt', 'gpt', r'o[1-9](?![0-9a-z])'],
  ModelBrand.claude: ['claude', 'anthropic'],
  ModelBrand.gemini: ['gemini', 'gemma', 'google'],
  ModelBrand.qwen: ['qwen', 'qwq', 'qvq', 'tongyi', 'dashscope'],
  ModelBrand.zhipu: ['glm', 'chatglm', 'zhipu', 'bigmodel', 'z-ai'],
  ModelBrand.kimi: ['kimi', 'moonshot'],
  ModelBrand.doubao: ['doubao', 'bytedance', 'volcengine'],
  ModelBrand.minimax: ['minimax', 'abab'],
  ModelBrand.grok: ['grok', r'xai(?![a-z])', 'x-ai'],
  ModelBrand.meta: ['llama', r'meta(?![a-z])'],
  ModelBrand.mistral: ['mistral', 'mixtral', 'codestral', 'devstral', 'magistral', 'ministral', 'pixtral'],
};

final _brands = _keywords.keys.toList();

/// One capturing group per brand, in [_brands]' order.
final _brandWords = RegExp(
  '(?<![a-z0-9])(?:${[for (final words in _keywords.values) '(${words.join('|')})'].join('|')})',
  caseSensitive: false,
);

/// The vendor of [model] (its id), else of [provider] (its id); null when neither names one.
/// The model's last path segment is read first, so a gateway's `openai/deepseek-v3` is
/// DeepSeek's; within it the leftmost vendor word wins (`deepseek-r1-distill-qwen-32b`).
ModelBrand? modelBrandOf(String model, String provider) =>
    _brandIn(model.substring(model.lastIndexOf('/') + 1)) ?? _brandIn(model) ?? _brandIn(provider);

ModelBrand? _brandIn(String id) {
  final match = _brandWords.firstMatch(id);
  if (match == null) return null;
  for (var i = 0; i < _brands.length; i++) {
    if (match.group(i + 1) != null) return _brands[i];
  }
  return null;
}

/// A model's mark, [size] square in [color]; the generic model glyph for a model no vendor
/// claims.
class ModelBrandIcon extends StatelessWidget {
  const ModelBrandIcon({super.key, required this.brand, required this.size, required this.color});

  final ModelBrand? brand;
  final double size;
  final Color color;

  @override
  Widget build(BuildContext context) {
    final brand = this.brand;
    if (brand == null) return Icon(AppIcons.modelItem, size: size, color: color);
    return CustomPaint(size: Size.square(size), painter: _MarkPainter(brand, color));
  }
}

class _MarkPainter extends CustomPainter {
  _MarkPainter(this.brand, this.color);

  final ModelBrand brand;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    canvas.scale(size.width / 24);
    final paint = Paint();
    for (final layer in brand.layers) {
      paint.color = color.withValues(alpha: color.a * layer.opacity);
      canvas.drawPath(layer.path, paint);
    }
  }

  @override
  bool shouldRepaint(_MarkPainter old) => old.brand != brand || old.color != color;
}
