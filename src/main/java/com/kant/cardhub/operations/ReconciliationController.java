package com.kant.cardhub.operations;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.security.CurrentUserId;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/reconciliation")
@RequiredArgsConstructor
public class ReconciliationController {
    private final ReconciliationService service;

    @GetMapping
    public ApiResponse<ReconciliationService.Report> report(@RequestParam LocalDate day) {
        return ApiResponse.success(service.report(day));
    }

    @PostMapping("/sync")
    public ApiResponse<ReconciliationService.Report> sync(@CurrentUserId UUID actor, @RequestParam LocalDate day) {
        return ApiResponse.success(service.sync(day,actor));
    }
}
