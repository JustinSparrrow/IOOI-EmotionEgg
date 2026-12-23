package com.iooi.report.controller;

import com.iooi.common.security.UserPrincipal;
import com.iooi.common.web.ApiException;
import com.iooi.common.web.MessageResponse;
import com.iooi.report.dto.DailyReportResponse;
import com.iooi.report.service.DailyReportService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 异步情绪日报查询与故障重放接口（对应 docs/API.md §3.3，由用户 JWT {@code ROLE_USER} 保护）。
 */
@RestController
@RequestMapping("/api/reports")
public class DailyReportController {

    private final DailyReportService reportService;

    public DailyReportController(DailyReportService reportService) {
        this.reportService = reportService;
    }

    /**
     * 查询指定日期（{@code YYYY-MM-DD}）的情绪日报状态（{@code pending / ready / failed}）与 7 类计数。
     */
    @GetMapping("/{date}")
    public DailyReportResponse getReport(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("date") String date
    ) {
        return reportService.getReport(requireUserId(principal), date);
    }

    /**
     * 手动重放失败或待刷新的日报任务，立即置回 {@code pending} 并返回 {@code 202 Accepted}。
     */
    @PostMapping("/{date}/retry")
    public ResponseEntity<MessageResponse> retryReport(
            @AuthenticationPrincipal UserPrincipal principal,
            @PathVariable("date") String date
    ) {
        reportService.scheduleRetry(requireUserId(principal), date);
        return ResponseEntity.accepted().body(new MessageResponse("Report retry scheduled"));
    }

    private Long requireUserId(UserPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            throw ApiException.unauthorized("未认证或令牌无效");
        }
        return principal.userId();
    }
}
