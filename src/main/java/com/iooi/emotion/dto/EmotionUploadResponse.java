package com.iooi.emotion.dto;

/**
 * 情绪事件幂等上报响应体（对应 {@code POST /api/emotion/upload}）。
 *
 * @param id        情绪交互记录主键
 * @param duplicate {@code false} 表示首次落库成功；{@code true} 表示命中同内容断网重传幂等返回
 */
public record EmotionUploadResponse(
        Long id,
        boolean duplicate
) {}
