package com.iooi.agent.llm;

import java.util.Locale;

/**
 * 本地零成本确定性模拟网关（无 DeepSeek API Key 或单测环境下自动启用）。
 *
 * <p>让你在开发调试树莓派联调、跑 CI 自动化测试时，完全不消耗真实 Token 费用也能走通完整对话与硬件动画链路。
 */
public class StubLlmGateway implements LlmGateway {

    @Override
    public LlmStructuredReply generateCompanionReply(LlmTurnRequest request) {
        String emotion = request.emotionLabel() == null
                ? "neutral"
                : request.emotionLabel().trim().toLowerCase(Locale.ROOT);
        String safeAsset = HardwareAssetWhitelist.safeAssetForEmotion(emotion);

        return switch (emotion) {
            case "happy" -> new LlmStructuredReply(
                    "太棒啦！听起来今天发生了很开心的事，快跟我多讲讲细节吧～",
                    "cheerful_egg", "warm", safeAsset);
            case "sad" -> new LlmStructuredReply(
                    "抱抱你，难过的时候不用硬撑着，我一直在这里安静陪着你。",
                    "gentle_egg", "empathetic", safeAsset);
            case "angry" -> new LlmStructuredReply(
                    "听得出来这件事真的让你很气愤，先深呼吸一下，想吐槽的话尽管跟我说。",
                    "calm_egg", "soothing", safeAsset);
            case "fear" -> new LlmStructuredReply(
                    "别怕，有我在你身边呢。我们慢慢把让你担心的事情拆成小步来看，好不好？",
                    "gentle_egg", "reassuring", safeAsset);
            case "disgust" -> new LlmStructuredReply(
                    "确实让人不太舒服呢，咱们先换个轻松点的话题透透气吧～",
                    "calm_egg", "light", safeAsset);
            case "surprise" -> new LlmStructuredReply(
                    "哇！这听起来真让人意外，后来怎么样啦？",
                    "curious_egg", "playful", safeAsset);
            default -> new LlmStructuredReply(
                    "嗯嗯，我听到啦！今天整体感觉怎么样，有想聊的小事吗？",
                    "cheerful_egg", "warm", safeAsset);
        };
    }

    @Override
    public String providerName() {
        return "stub";
    }
}
