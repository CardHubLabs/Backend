package com.kant.cardhub.operations;

import com.kant.cardhub.catalog.domain.GameCode;
import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.common.error.BusinessException;
import com.kant.cardhub.common.error.ErrorCode;
import com.kant.cardhub.common.security.CurrentUserId;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CollectionController {
    private final CollectionService collections;

    public record Correction(@NotNull UUID requestId,@NotNull UUID itemId,@NotBlank String action,
                             String company,String grade,@Size(max=50) String label) {}

    @PostMapping("/holdings/adjustments")
    public ApiResponse<Void> correct(@CurrentUserId UUID user,@Valid @RequestBody Correction input) {
        collections.correct(user,input);
        return ApiResponse.empty();
    }

    @GetMapping("/holdings")
    public ApiResponse<List<CollectionService.Holding>> holdings(@CurrentUserId UUID user,
            @RequestParam(required=false) GameCode game) {
        return ApiResponse.success(collections.portfolio(user,game).holdings());
    }

    @GetMapping("/users/me/portfolio")
    public ApiResponse<CollectionService.Portfolio> portfolio(@CurrentUserId UUID user,
            @RequestParam(required=false) GameCode game) {
        return ApiResponse.success(collections.portfolio(user,game));
    }

    public record History(List<CollectionService.Point> points) {}
    @GetMapping("/users/me/collection/value-history")
    public ApiResponse<History> history(@CurrentUserId UUID user, @RequestParam(defaultValue="30d") String range,
            @RequestParam(required=false) GameCode game) {
        int days=switch(range) {
            case "7d" -> 7;
            case "30d" -> 30;
            case "90d" -> 90;
            case "1y" -> 365;
            default -> throw new BusinessException(ErrorCode.VALIDATION_ERROR);
        };
        return ApiResponse.success(new History(collections.history(user,game,days)));
    }

    @GetMapping("/users/me/dex")
    public ApiResponse<CollectionService.Dex> dex(@CurrentUserId UUID user, @RequestParam(required=false) GameCode game,
            @RequestParam(required=false) UUID setId, @RequestParam(required=false) Boolean owned,
            @RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="48") int size) {
        return ApiResponse.success(collections.dex(user,game,setId,owned,page,size));
    }
}
