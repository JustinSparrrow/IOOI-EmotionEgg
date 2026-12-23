package com.iooi.emotion.controller;

import com.iooi.common.security.DevicePrincipal;
import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import com.iooi.emotion.dto.DominantEmotionResponse;
import com.iooi.emotion.dto.EmotionItemResponse;
import com.iooi.emotion.dto.EmotionPageResponse;
import com.iooi.emotion.dto.EmotionUploadRequest;
import com.iooi.emotion.dto.EmotionUploadResponse;
import com.iooi.emotion.service.EmotionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 情绪交互上报与用户端趋势查询接口（对应 docs/API.md §2.4 & §2.5）。
 *
 * <p>双认证隔离说明：
 * <ul>
 *   <li>{@code POST /api/emotion/upload} 仅允许硬件设备 {@code ROLE_DEVICE} 调用，归属用户自动取自设备主体；</li>
 *   <li>其余 4 个历史/趋势查询接口仅允许用户 JWT {@code ROLE_USER} 调用，所有查询强绑定 {@code userId}。</li>
 * </ul>
 */
@RestController
public class EmotionController {

    /**
     * 按 docs/API.md §2.4 约定，单次情绪上报请求体不得超过 128 KB。
     */
    private static final long MAX_UPLOAD_BODY_BYTES = 128L * 1024L;

    private final EmotionService emotionService;

    public EmotionController(EmotionService emotionService) {
        this.emotionService = emotionService;
    }

    /**
     * 硬件设备上报情绪事件（支持断网重传幂等与篡改 409 冲突检测）。
     */
    @PostMapping("/api/emotion/upload")
    public EmotionUploadResponse upload(
            @AuthenticationPrincipal DevicePrincipal principal,
            HttpServletRequest servletRequest,
            @Valid @RequestBody EmotionUploadRequest req
    ) {
        if (servletRequest.getContentLengthLong() > MAX_UPLOAD_BODY_BYTES) {
            throw ApiException.payloadTooLarge("请求体大小不能超过 128 KB");
        }
        DevicePrincipal device = requireDevice(principal);
        return emotionService.upload(device.userId(), device.deviceId(), req);
    }

    /**
     * 分页查询当前用户的历史情绪明细（可选按东八区日期 {@code YYYY-MM-DD} 过滤）。
     */
    @GetMapping("/api/emotion/all")
    public EmotionPageResponse listEmotions(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam(name = "date", required = false) String date,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "page_size", defaultValue = "50") int pageSize
    ) {
        return emotionService.listEmotions(requireUserId(principal), date, page, pageSize);
    }

    /**
     * 获取当前用户最近一条情绪交互记录（无记录返回 404）。
     */
    @GetMapping("/log/user/lastInteraction")
    public EmotionItemResponse lastInteraction(@AuthenticationPrincipal UserPrincipal principal) {
        return emotionService.getLastInteraction(requireUserId(principal));
    }

    /**
     * 获取当前用户有情绪记录的年份列表（按东八区倒序，如 {@code [2026, 2025]}）。
     */
    @GetMapping("/api/emotion-years")
    public List<Integer> emotionYears(@AuthenticationPrincipal UserPrincipal principal) {
        return emotionService.getEmotionYears(requireUserId(principal));
    }

    /**
     * 获取情绪众数趋势统计（支持 {@code filter=year / month / week / day}）。
     */
    @GetMapping("/api/emotions/dominant")
    public DominantEmotionResponse dominantEmotions(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestParam(name = "filter") String filter,
            @RequestParam(name = "year") Integer year,
            @RequestParam(name = "month", required = false) Integer month,
            @RequestParam(name = "week", required = false) Integer week,
            @RequestParam(name = "day", required = false) Integer day
    ) {
        return emotionService.getDominantEmotions(requireUserId(principal), filter, year, month, week, day);
    }

    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }

    private DevicePrincipal requireDevice(DevicePrincipal principal) {
        if (principal == null || principal.deviceId() == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或设备凭证无效");
        }
        return principal;
    }
}
