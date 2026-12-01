// Which vendor mark a model row draws: its model id first, then its provider id,
// through gateways' prefixes, else the generic glyph.

import 'package:dsh_app/ui/chat/model_icons.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('model ids name their vendor, case-insensitively', () {
    const cases = <String, ModelBrand>{
      'deepseek-v4-pro': ModelBrand.deepseek,
      'DeepSeek-R1': ModelBrand.deepseek,
      'gpt-5': ModelBrand.openai,
      'GPT-4o-mini': ModelBrand.openai,
      'o3-mini': ModelBrand.openai,
      'o1': ModelBrand.openai,
      'chatgpt-4o-latest': ModelBrand.openai,
      'claude-sonnet-4-5': ModelBrand.claude,
      'gemini-2.5-pro': ModelBrand.gemini,
      'gemma-3-27b-it': ModelBrand.gemini,
      'qwen3-coder-480b': ModelBrand.qwen,
      'QwQ-32B': ModelBrand.qwen,
      'glm-4.6': ModelBrand.zhipu,
      'chatglm3-6b': ModelBrand.zhipu,
      'kimi-k2': ModelBrand.kimi,
      'moonshot-v1-8k': ModelBrand.kimi,
      'doubao-seed-1.6': ModelBrand.doubao,
      'MiniMax-M2': ModelBrand.minimax,
      'abab6.5s-chat': ModelBrand.minimax,
      'grok-4': ModelBrand.grok,
      'llama-3.3-70b-instruct': ModelBrand.meta,
      'mistral-large-latest': ModelBrand.mistral,
      'codestral-latest': ModelBrand.mistral,
    };
    for (final MapEntry(key: id, value: brand) in cases.entries) {
      expect(modelBrandOf(id, 'custom-x'), brand, reason: id);
    }
  });

  test('gateway prefixes: the last segment speaks first, then the whole id', () {
    expect(modelBrandOf('group/gpt-5', 'custom-magpie'), ModelBrand.openai);
    expect(modelBrandOf('Group/Claude-Opus-4', 'custom-magpie'), ModelBrand.claude);
    expect(modelBrandOf('moonshotai/kimi-k2', 'openrouter'), ModelBrand.kimi);
    expect(modelBrandOf('z-ai/glm-4.6', 'openrouter'), ModelBrand.zhipu);
    expect(modelBrandOf('openai/deepseek-v3', 'custom-magpie'), ModelBrand.deepseek);
    expect(modelBrandOf('x-ai/grok-code-fast', 'openrouter'), ModelBrand.grok);
    expect(modelBrandOf('meta-llama/llama-4-maverick', 'openrouter'), ModelBrand.meta);
    expect(modelBrandOf('anthropic/my-finetune', 'openrouter'), ModelBrand.claude, reason: 'the vendor path');
  });

  test('within an id the leftmost vendor word wins', () {
    expect(modelBrandOf('deepseek-r1-distill-qwen-32b', 'p'), ModelBrand.deepseek);
    expect(modelBrandOf('deepseek-r1-distill-llama-70b', 'p'), ModelBrand.deepseek);
  });

  test('vendor words start a word: no match inside another word', () {
    expect(modelBrandOf('proto1', 'custom-mygw'), isNull, reason: 'o1 inside a word');
    expect(modelBrandOf('foo-o12', 'custom-mygw'), isNull, reason: 'o12 is not an OpenAI model');
    expect(modelBrandOf('wxai-1', 'custom-mygw'), isNull, reason: 'xai inside a word');
    expect(modelBrandOf('metallic', 'custom-mygw'), isNull, reason: 'meta is a whole word');
  });

  test('the provider id answers when the model id says nothing', () {
    expect(modelBrandOf('v4-flash', 'deepseek-official'), ModelBrand.deepseek);
    expect(modelBrandOf('my-model', 'anthropic'), ModelBrand.claude);
    expect(modelBrandOf('ep-20250101-abc', 'volcengine'), ModelBrand.doubao);
    expect(modelBrandOf('turbo', 'dashscope'), ModelBrand.qwen);
  });

  test('nothing named: the generic glyph', () {
    expect(modelBrandOf('my-local-model', 'custom-magpie'), isNull);
    expect(modelBrandOf('group/house-model', 'custom-mygw'), isNull);
    expect(modelBrandOf('', ''), isNull);
  });

  test('every brand has a mark', () {
    for (final brand in ModelBrand.values) {
      expect(brand.layers, isNotEmpty, reason: brand.name);
    }
  });
}
