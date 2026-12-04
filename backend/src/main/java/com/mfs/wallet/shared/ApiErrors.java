package com.mfs.wallet.shared;

import com.mfs.wallet.identity.IdentityService;
import com.mfs.wallet.wallet.WalletTransfers;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(IdentityService.Rejected.class)
    ProblemDetail identity(IdentityService.Rejected error) {
        return problem(error.status(), error.getMessage());
    }

    @ExceptionHandler(WalletTransfers.Rejected.class)
    ProblemDetail wallet(WalletTransfers.Rejected error) {
        int status = switch (error.getMessage()) {
            case "IDEMPOTENCY_KEY_REUSED", "INSUFFICIENT_FUNDS", "BALANCE_OVERFLOW", "DAILY_LIMIT",
                    "FAUCET_LIMIT", "LOAN_PORTFOLIO_LIMIT" -> 422;
            case "IDEMPOTENCY_RESULT_EXPIRED" -> 409;
            case "TRANSFER_BUSY" -> 503;
            case "WALLET_UNAVAILABLE" -> 404;
            default -> 400;
        };
        return problem(status, error.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ProblemDetail invalidBody() {
        return problem(400, "INVALID_BODY");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ProblemDetail invalidParameter() {
        return problem(400, "INVALID_PARAMETER");
    }

    private static ProblemDetail problem(int status, String code) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatusCode.valueOf(status));
        problem.setProperty("code", code);
        return problem;
    }
}
