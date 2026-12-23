package com.iooi.emotion.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/**
 * 情绪历史明细分页响应体（对应 {@code GET /api/emotion/all}）。
 */
public record EmotionPageResponse(
        List<EmotionItemResponse> items,
        int page,

        @JsonProperty("page_size")
        int pageSize,

        long total
) {}
