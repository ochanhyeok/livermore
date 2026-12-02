package io.livermore.web;

import io.livermore.hsp.HspException;
import io.livermore.payment.InvalidPaymentRequestException;
import io.livermore.payment.PaymentConflictException;
import io.livermore.payment.PaymentNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

/** Maps domain exceptions to HTTP problem responses; the domain itself knows nothing about HTTP. */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(PaymentNotFoundException.class)
    ProblemDetail notFound(PaymentNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(PaymentConflictException.class)
    ProblemDetail conflict(PaymentConflictException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(InvalidPaymentRequestException.class)
    ProblemDetail invalid(InvalidPaymentRequestException e) {
        return ProblemDetail.forStatusAndDetail(e.upstream() ? HttpStatus.BAD_GATEWAY : HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(RestClientException.class)
    ProblemDetail receiverUnreachable(RestClientException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "receiver agent call failed: " + e.getMessage());
    }

    @ExceptionHandler(HspException.class)
    ProblemDetail hsp(HspException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, "HSP " + e.code() + ": " + e.getMessage());
    }
}
